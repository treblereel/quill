package org.treblereel.mcp.daemon;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * What {@code quill --mcp} is when a daemon serves its root: it finds or starts the daemon and
 * copies bytes between the client's stdio and the daemon connection. It opens no index and holds no
 * lock.
 */
public final class DaemonProxy {

    public enum Outcome {
        /** The session ran through a daemon. */
        SERVED,
        /** No daemon answered in time; nothing was read from the client. */
        UNAVAILABLE
    }

    /** Starts a daemon for the key; may fail, in which case the proxy keeps waiting or gives up. */
    public interface Starter {
        void start() throws IOException;
    }

    private DaemonProxy() {}

    /**
     * Why this server must run on its own, or empty when it may share a daemon. Reads no network.
     */
    public static Optional<String> standaloneReason(
            boolean standaloneFlag,
            Function<String, String> environment,
            String osName,
            Path workspace,
            List<Path> projects) {
        if (standaloneFlag) return Optional.of("--standalone");
        String configured = environment.apply("QUILL_DAEMON");
        if (configured != null
                && (configured.equals("0")
                        || configured.equalsIgnoreCase("false")
                        || configured.equalsIgnoreCase("no"))) return Optional.of("QUILL_DAEMON=0");
        if (osName != null && osName.toLowerCase(java.util.Locale.ROOT).contains("win"))
            return Optional.of("not supported on Windows yet");
        if (workspace == null && projects != null && projects.size() > 1)
            return Optional.of("several --project roots");
        Path root =
                workspace != null
                        ? workspace
                        : projects == null || projects.isEmpty()
                                ? Path.of("")
                                : projects.getFirst();
        Path quill = root.toAbsolutePath().normalize().resolve(".quill");
        if (workspace == null) {
            // Serving a directory must not leave a .quill in it: only an initialized project has
            // one.
            if (!Files.isDirectory(quill)) return Optional.of("project has no .quill");
        } else {
            try {
                Files.createDirectories(quill);
            } catch (IOException | RuntimeException denied) {
                return Optional.of(".quill cannot be created");
            }
        }
        if (!Files.isWritable(quill)) return Optional.of(".quill is not writable");
        return Optional.empty();
    }

    /** An in-process server to finish a session with, when no daemon can be reached again. */
    public interface StandaloneSession {
        OutputStream toServer();

        InputStream fromServer();
    }

    /**
     * As {@link #run(DaemonKey, DaemonHello, InputStream, OutputStream, Duration, Starter,
     * Supplier)}, without a last resort.
     */
    public static Outcome run(
            DaemonKey key,
            DaemonHello hello,
            InputStream in,
            OutputStream out,
            Duration startTimeout,
            Starter starter) {
        return run(key, hello, in, out, startTimeout, starter, null);
    }

    /**
     * Serves one client session through the daemon of {@code key}, starting it once if no daemon
     * answers. {@code hello} carries everything but the token, which comes from the announcement.
     * If the daemon is lost mid-session the proxy reconnects once, replaying the client's
     * handshake; after that, or if no daemon comes back, {@code standalone} finishes the session.
     */
    public static Outcome run(
            DaemonKey key,
            DaemonHello hello,
            InputStream in,
            OutputStream out,
            Duration startTimeout,
            Starter starter,
            Supplier<StandaloneSession> standalone) {
        return run(key, hello, in, out, startTimeout, starter, standalone, null);
    }

    /**
     * As {@link #run(DaemonKey, DaemonHello, InputStream, OutputStream, Duration, Starter,
     * Supplier)}, and before looking for the next daemon after a loss, asks {@code successor} for
     * a newer Quill build to finish the session in: it answers null while this build is still the
     * installed one.
     */
    public static Outcome run(
            DaemonKey key,
            DaemonHello hello,
            InputStream in,
            OutputStream out,
            Duration startTimeout,
            Starter starter,
            Supplier<StandaloneSession> standalone,
            Supplier<StandaloneSession> successor) {
        Socket socket = reach(key, hello, startTimeout, starter);
        if (socket == null) return Outcome.UNAVAILABLE;
        new Session(key, hello, in, out, startTimeout, starter, standalone, successor)
                .serve(socket);
        return Outcome.SERVED;
    }

    /** A daemon connection that accepted the hello, starting a daemon once if none answers. */
    private static Socket reach(
            DaemonKey key, DaemonHello hello, Duration startTimeout, Starter starter) {
        long deadline = System.nanoTime() + startTimeout.toNanos();
        boolean started = false;
        while (true) {
            long left = deadline - System.nanoTime();
            if (left <= 0) return null;
            Optional<DaemonAnnouncement> announcement = DaemonAnnouncement.read(key.announcement());
            if (announcement.isPresent()) {
                Socket socket =
                        connect(
                                announcement.get(),
                                hello,
                                Duration.ofNanos(Math.min(left, 2_000_000_000L)));
                if (socket != null) return socket;
            }
            if (!started) {
                started = true;
                try {
                    starter.start();
                } catch (IOException | RuntimeException failed) {
                    return null;
                }
            }
            try {
                Thread.sleep(100);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return null;
            }
        }
    }

    /** A connection whose hello the daemon accepted, or null. */
    private static Socket connect(
            DaemonAnnouncement announcement, DaemonHello hello, Duration timeout) {
        Socket socket = new Socket();
        try {
            int millis = (int) Math.max(1, timeout.toMillis());
            socket.connect(
                    new InetSocketAddress(InetAddress.getLoopbackAddress(), announcement.port()),
                    millis);
            socket.setSoTimeout(millis);
            socket.setTcpNoDelay(true);
            OutputStream out = socket.getOutputStream();
            out.write(
                    (hello.withToken(announcement.token()).toLine() + "\n")
                            .getBytes(StandardCharsets.UTF_8));
            out.flush();
            if (DaemonHello.OK.equals(readLine(socket.getInputStream()))) {
                socket.setSoTimeout(0);
                return socket;
            }
        } catch (IOException | RuntimeException unreachable) {
            // Not a daemon, a hung one, or one that refused: the caller starts or waits for
            // another.
        }
        try {
            socket.close();
        } catch (IOException ignored) {
            // Nothing was established.
        }
        return null;
    }

    /**
     * One client session and the server currently behind it. Lines are forwarded byte for byte;
     * they are parsed only for what recovery needs: the handshake to replay and which requests
     * still await an answer.
     */
    private static final class Session {
        private static final ObjectMapper JSON = new ObjectMapper();

        private final DaemonKey key;
        private final DaemonHello hello;
        private final InputStream in;
        private final OutputStream out;
        private final Duration startTimeout;
        private final Starter starter;
        private final Supplier<StandaloneSession> standalone;
        private final Supplier<StandaloneSession> successor;

        /** Guards the server streams, the pending requests and writes to either side. */
        private final Object link = new Object();

        private OutputStream toServer;
        private long generation;
        private boolean clientClosed;
        private boolean over;
        private final Map<String, JsonNode> pending = new LinkedHashMap<>();
        private byte[] initialize;
        private JsonNode initializeId;
        private byte[] initialized;
        private JsonNode swallow;

        Session(
                DaemonKey key,
                DaemonHello hello,
                InputStream in,
                OutputStream out,
                Duration startTimeout,
                Starter starter,
                Supplier<StandaloneSession> standalone,
                Supplier<StandaloneSession> successor) {
            this.key = key;
            this.hello = hello;
            this.in = in;
            this.out = out;
            this.startTimeout = startTimeout;
            this.starter = starter;
            this.standalone = standalone;
            this.successor = successor;
        }

        void serve(Socket first) {
            Socket socket = first;
            InputStream fromServer;
            try {
                toServer = socket.getOutputStream();
                fromServer = new BufferedInputStream(socket.getInputStream());
            } catch (IOException gone) {
                return;
            }
            Thread upstream = new Thread(this::upstream, "quill-proxy-upstream");
            upstream.setDaemon(true);
            upstream.start();
            while (true) {
                downstream(fromServer);
                close(socket);
                socket = null;
                synchronized (link) {
                    if (clientClosed) break;
                    failPending();
                }
                // Whoever serves may be lost again; each time the session looks for, or becomes,
                // the next. After a rebuild it moves to the new build instead: this process would
                // otherwise become the next daemon with its old code.
                StandaloneSession newer =
                        standaloneOnly || successor == null ? null : successor.get();
                Socket next =
                        standaloneOnly || newer != null
                                ? null
                                : reach(key, hello, startTimeout, starter);
                try {
                    if (newer != null) {
                        fromServer = new BufferedInputStream(newer.fromServer());
                        switchTo(newer.toServer());
                        standaloneOnly = true;
                        continue;
                    }
                    if (next != null) {
                        fromServer = new BufferedInputStream(next.getInputStream());
                        switchTo(next.getOutputStream());
                        socket = next;
                        continue;
                    }
                    StandaloneSession last = standalone == null ? null : standalone.get();
                    if (last == null) break;
                    fromServer = last.fromServer();
                    switchTo(last.toServer());
                    standaloneOnly = true;
                } catch (IOException | RuntimeException failed) {
                    break;
                }
            }
            synchronized (link) {
                over = true;
                link.notifyAll();
            }
        }

        private boolean standaloneOnly;

        /** Client to server: remembers the handshake and what is unanswered, then forwards. */
        private void upstream() {
            try {
                InputStream lines = new BufferedInputStream(in);
                for (byte[] line; (line = readRawLine(lines)) != null; ) {
                    JsonNode message = parse(line);
                    synchronized (link) {
                        while (true) {
                            if (over) return;
                            long seen = generation;
                            try {
                                toServer.write(line);
                                toServer.flush();
                                remember(message, line);
                                break;
                            } catch (IOException lost) {
                                // Held until the proxy is behind a server again.
                                while (generation == seen && !over) link.wait();
                            }
                        }
                    }
                }
                synchronized (link) {
                    clientClosed = true;
                    try {
                        // The client closed its side: the session ends in the server.
                        toServer.close();
                    } catch (IOException ignored) {
                        // Already gone.
                    }
                }
            } catch (IOException | InterruptedException ended) {
                synchronized (link) {
                    clientClosed = true;
                }
            }
        }

        private void remember(JsonNode message, byte[] line) {
            if (message == null) return;
            String method = message.path("method").asText(null);
            JsonNode id = message.get("id");
            if ("initialize".equals(method) && id != null) {
                initialize = line;
                initializeId = id;
            } else if ("notifications/initialized".equals(method)) {
                initialized = line;
            }
            if (method != null && id != null && !id.isNull()) pending.put(id.toString(), id);
        }

        /** Server to client, until the server's side ends. */
        private void downstream(InputStream fromServer) {
            try {
                for (byte[] line; (line = readRawLine(fromServer)) != null; ) {
                    JsonNode message = parse(line);
                    synchronized (link) {
                        JsonNode id = message == null ? null : message.get("id");
                        if (id != null && !message.has("method")) {
                            pending.remove(id.toString());
                            if (id.equals(swallow)) {
                                // The answer to the replayed initialize: the client has its own.
                                swallow = null;
                                continue;
                            }
                        }
                        out.write(line);
                        out.flush();
                    }
                }
            } catch (IOException ended) {
                // The server's side is gone; the caller decides what follows.
            }
        }

        /** Every request the lost server never answered gets an error the client can act on. */
        private void failPending() {
            for (JsonNode id : pending.values()) {
                var error = JSON.createObjectNode();
                error.put("jsonrpc", "2.0");
                error.set("id", id);
                error.putObject("error")
                        .put("code", -32000)
                        .put(
                                "message",
                                "Quill daemon restarted before answering; retry the request");
                try {
                    out.write((error + "\n").getBytes(StandardCharsets.UTF_8));
                    out.flush();
                } catch (IOException clientGone) {
                    return;
                }
            }
            pending.clear();
        }

        /** Puts a fresh server behind the session and replays the client's handshake to it. */
        private void switchTo(OutputStream server) throws IOException {
            synchronized (link) {
                if (initialize != null) {
                    server.write(initialize);
                    swallow = initializeId;
                    if (initialized != null) server.write(initialized);
                    server.flush();
                }
                toServer = server;
                generation++;
                link.notifyAll();
            }
        }

        private static JsonNode parse(byte[] line) {
            try {
                JsonNode node = JSON.readTree(line);
                return node != null && node.isObject() ? node : null;
            } catch (IOException | RuntimeException notJson) {
                return null;
            }
        }

        /** One line including its terminator, or null at the end of the stream. */
        private static byte[] readRawLine(InputStream from) throws IOException {
            var bytes = new ByteArrayOutputStream();
            for (int value; (value = from.read()) >= 0; ) {
                bytes.write(value);
                if (value == '\n') return bytes.toByteArray();
            }
            return bytes.size() == 0 ? null : bytes.toByteArray();
        }

        private static void close(Socket socket) {
            if (socket == null) return;
            try {
                socket.close();
            } catch (IOException ignored) {
                // Nothing left to release.
            }
        }
    }

    private static String readLine(InputStream in) throws IOException {
        var bytes = new ByteArrayOutputStream();
        for (int value; (value = in.read()) >= 0; ) {
            if (value == '\n') return bytes.toString(StandardCharsets.UTF_8);
            if (bytes.size() >= 8192) return null;
            bytes.write(value);
        }
        return null;
    }
}

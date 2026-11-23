package org.treblereel.mcp.daemon;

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
import java.util.List;
import java.util.Optional;
import java.util.function.Function;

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
        try {
            Files.createDirectories(quill);
        } catch (IOException | RuntimeException denied) {
            return Optional.of(".quill cannot be created");
        }
        if (!Files.isWritable(quill)) return Optional.of(".quill is not writable");
        return Optional.empty();
    }

    /**
     * Serves one client session through the daemon of {@code key}, starting it once if no daemon
     * answers. {@code hello} carries everything but the token, which comes from the announcement.
     */
    public static Outcome run(
            DaemonKey key,
            DaemonHello hello,
            InputStream in,
            OutputStream out,
            Duration startTimeout,
            Starter starter) {
        long deadline = System.nanoTime() + startTimeout.toNanos();
        boolean started = false;
        while (true) {
            long left = deadline - System.nanoTime();
            if (left <= 0) return Outcome.UNAVAILABLE;
            Optional<DaemonAnnouncement> announcement = DaemonAnnouncement.read(key.announcement());
            if (announcement.isPresent()) {
                Socket socket =
                        connect(
                                announcement.get(),
                                hello,
                                Duration.ofNanos(Math.min(left, 2_000_000_000L)));
                if (socket != null) {
                    pump(socket, in, out);
                    return Outcome.SERVED;
                }
            }
            if (!started) {
                started = true;
                try {
                    starter.start();
                } catch (IOException | RuntimeException failed) {
                    return Outcome.UNAVAILABLE;
                }
            }
            try {
                Thread.sleep(100);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return Outcome.UNAVAILABLE;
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

    /** Copies both ways until the daemon closes the connection. */
    private static void pump(Socket socket, InputStream in, OutputStream out) {
        try (socket) {
            OutputStream toDaemon = socket.getOutputStream();
            Thread upstream =
                    new Thread(
                            () -> {
                                try {
                                    copy(in, toDaemon);
                                    // The client closed its side: the session ends in the daemon.
                                    socket.shutdownOutput();
                                } catch (IOException closed) {
                                    // The daemon side is gone; the other direction ends the run.
                                }
                            },
                            "quill-proxy-upstream");
            upstream.setDaemon(true);
            upstream.start();
            copy(new BufferedInputStream(socket.getInputStream()), out);
        } catch (IOException ended) {
            // The connection ended; so does the session.
        }
    }

    private static void copy(InputStream from, OutputStream to) throws IOException {
        byte[] buffer = new byte[65536];
        for (int read; (read = from.read(buffer)) >= 0; ) {
            to.write(buffer, 0, read);
            // MCP is line-delimited request and response: a held-back line is a stalled client.
            to.flush();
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

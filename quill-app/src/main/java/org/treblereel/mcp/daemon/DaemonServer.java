package org.treblereel.mcp.daemon;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.treblereel.mcp.diagnostics.SessionDiagnostics;
import org.treblereel.mcp.mcp.project.ProjectRegistry;
import org.treblereel.mcp.mcp.server.McpStdioServer;
import org.treblereel.mcp.mcp.server.McpToolProfile;

/**
 * The one working Quill process of a workspace or project: it listens on a loopback port, announces
 * it in the root's {@code .quill}, and runs one MCP session per connection over a single registry.
 * The port is open to every local process, so each connection must present the announced token.
 */
public final class DaemonServer implements AutoCloseable {

    static final Duration HELLO_TIMEOUT = Duration.ofSeconds(5);
    static final Duration PROBE_TIMEOUT = Duration.ofSeconds(2);
    private static final int MAX_HELLO_BYTES = 8192;

    private final DaemonKey key;
    private final ProjectRegistry registry;
    private final String version;
    private final Duration idle;
    private final java.util.Map<Socket, org.treblereel.mcp.diagnostics.SessionCapture.Session>
            captures = new java.util.concurrent.ConcurrentHashMap<>();
    private final ServerSocket listener;
    private final String token;
    private final Set<Socket> open = ConcurrentHashMap.newKeySet();
    private final AtomicLong activity = new AtomicLong();
    private final AtomicBoolean stopped = new AtomicBoolean();
    private final AtomicBoolean debugOn = new AtomicBoolean();
    private final AtomicBoolean telemetryOn = new AtomicBoolean();
    private final CountDownLatch exited = new CountDownLatch(1);
    private final ScheduledExecutorService timer =
            Executors.newSingleThreadScheduledExecutor(
                    task -> {
                        Thread thread = new Thread(task, "quill-daemon-idle");
                        thread.setDaemon(true);
                        return thread;
                    });

    private DaemonServer(
            DaemonKey key,
            ProjectRegistry registry,
            String version,
            Duration idle,
            ServerSocket listener,
            String token) {
        this.key = key;
        this.registry = registry;
        this.version = version;
        this.idle = idle;
        this.listener = listener;
        this.token = token;
    }

    /**
     * Starts listening and announces the daemon. Empty when a live daemon already announced this
     * key: this one stands down. An announcement nobody answers for is replaced.
     */
    public static Optional<DaemonServer> open(
            DaemonKey key, ProjectRegistry registry, String version, Duration idle)
            throws IOException {
        ServerSocket listener = new ServerSocket();
        listener.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
        byte[] secret = new byte[32];
        new SecureRandom().nextBytes(secret);
        String token = HexFormat.of().formatHex(secret);
        var announcement =
                new DaemonAnnouncement(
                        listener.getLocalPort(),
                        token,
                        ProcessHandle.current().pid(),
                        version,
                        key.mode(),
                        key.root().toString());
        Path file = key.announcement();
        boolean published = false;
        for (int attempt = 0; attempt < 5 && !published; attempt++) {
            published = announcement.publish(file);
            if (published) break;
            Optional<DaemonAnnouncement> existing = DaemonAnnouncement.read(file);
            if (existing.isPresent() && answers(existing.get(), PROBE_TIMEOUT)) {
                listener.close();
                return Optional.empty();
            }
            // Left by a daemon that is gone, or pointing at a port that is no daemon's.
            Files.deleteIfExists(file);
        }
        if (!published) {
            listener.close();
            return Optional.empty();
        }
        var server = new DaemonServer(key, registry, version, idle, listener, token);
        server.start();
        return Optional.of(server);
    }

    /** Whether a daemon answers at this announcement with the announced token. */
    public static boolean answers(DaemonAnnouncement announcement, Duration timeout) {
        try (Socket socket = new Socket()) {
            int millis = (int) Math.max(1, timeout.toMillis());
            socket.connect(
                    new InetSocketAddress(InetAddress.getLoopbackAddress(), announcement.port()),
                    millis);
            socket.setSoTimeout(millis);
            OutputStream out = socket.getOutputStream();
            out.write(
                    (DaemonHello.probe(announcement.token(), announcement.version()).toLine()
                                    + "\n")
                            .getBytes(StandardCharsets.UTF_8));
            out.flush();
            return DaemonHello.OK.equals(readLine(socket.getInputStream()));
        } catch (IOException | RuntimeException unreachable) {
            return false;
        }
    }

    int port() {
        return listener.getLocalPort();
    }

    InetAddress address() {
        return listener.getInetAddress();
    }

    private void start() {
        Thread accept = new Thread(this::accept, "quill-daemon-accept");
        accept.setDaemon(true);
        accept.start();
        scheduleIdleCheck();
    }

    private void accept() {
        while (!stopped.get()) {
            try {
                Socket socket = listener.accept();
                Thread.startVirtualThread(() -> connection(socket));
            } catch (IOException closed) {
                if (stopped.get()) return;
            }
        }
    }

    private void connection(Socket socket) {
        boolean session = false;
        try (socket) {
            socket.setSoTimeout((int) HELLO_TIMEOUT.toMillis());
            // One buffered stream for the hello and the session: nothing read ahead is lost.
            InputStream in = new BufferedInputStream(socket.getInputStream());
            OutputStream out = socket.getOutputStream();
            Optional<DaemonHello> hello = DaemonHello.parse(readLine(in));
            if (hello.isEmpty()
                    || !MessageDigest.isEqual(
                            hello.get().token().getBytes(StandardCharsets.UTF_8),
                            token.getBytes(StandardCharsets.UTF_8))) return; // closed unanswered
            if (hello.get().probe()) {
                reply(out, DaemonHello.OK);
                return;
            }
            if (stopped.get()) {
                reply(out, DaemonHello.refusal("daemon is stopping"));
                return;
            }
            open.add(socket);
            session = true;
            activity.incrementAndGet();
            reply(out, DaemonHello.OK);
            socket.setSoTimeout(0);
            McpStdioServer.serve(
                    registry,
                    in,
                    out,
                    McpToolProfile.parse(hello.get().tools()),
                    diagnostics(hello.get()),
                    capture -> captures.put(socket, capture));
        } catch (IOException | RuntimeException ended) {
            // The client went away, or its session failed: only this connection ends.
        } finally {
            if (session) {
                captures.remove(socket);
                open.remove(socket);
                activity.incrementAndGet();
                scheduleIdleCheck();
            }
        }
    }

    private SessionDiagnostics diagnostics(DaemonHello hello) {
        Map<String, String> details = new HashMap<>();
        details.put("version", version);
        details.put("mode", key.mode());
        details.put("tools", hello.tools() == null ? "default" : hello.tools());
        details.put("client_pid", String.valueOf(hello.clientPid()));
        details.put("daemon", key.key16());
        Path debugRoot =
                hello.debugRoot() == null || hello.debugRoot().isBlank()
                        ? key.root()
                        : Path.of(hello.debugRoot());
        if (hello.debug() && debugOn.compareAndSet(false, true)) {
            // Debug logging is daemon-wide once any session asks for it.
            org.treblereel.mcp.diagnostics.DebugTrace.configure(true, debugRoot);
        }
        if (hello.telemetry() && telemetryOn.compareAndSet(false, true)) {
            // Likewise for telemetry: only a standalone server configured it, so --telemetry
            // recorded nothing through the daemon (caseflows, 2026-11-27).
            org.treblereel.mcp.diagnostics.UxTelemetry.configure(true, debugRoot, hello.tools());
        }
        return new SessionDiagnostics(hello.debug(), debugRoot, details);
    }

    private static void reply(OutputStream out, String line) throws IOException {
        out.write((line + "\n").getBytes(StandardCharsets.UTF_8));
        out.flush();
    }

    /** One line of at most {@link #MAX_HELLO_BYTES}, or null at end of stream or when longer. */
    private static String readLine(InputStream in) throws IOException {
        var bytes = new ByteArrayOutputStream();
        for (int value; (value = in.read()) >= 0; ) {
            if (value == '\n') return bytes.toString(StandardCharsets.UTF_8);
            if (bytes.size() >= MAX_HELLO_BYTES) return null;
            bytes.write(value);
        }
        return null;
    }

    /** Exits once no connection has been open for the whole idle period. */
    private void scheduleIdleCheck() {
        long seen = activity.get();
        try {
            timer.schedule(
                    () -> {
                        if (open.isEmpty() && activity.get() == seen) close("idle");
                    },
                    idle.toMillis(),
                    TimeUnit.MILLISECONDS);
        } catch (java.util.concurrent.RejectedExecutionException stopping) {
            // Already closing.
        }
    }

    /** Blocks until the daemon stopped listening: idle, or closed. */
    public void awaitExit() throws InterruptedException {
        exited.await();
    }

    boolean awaitExit(Duration timeout) throws InterruptedException {
        return exited.await(timeout.toMillis(), TimeUnit.MILLISECONDS);
    }

    /** Stops listening, ends open sessions and withdraws the announcement. Not the registry. */
    @Override
    public void close() {
        close("closed");
    }

    /**
     * As {@link #close()}, ending each open session's capture with the reason first. casehub
     * (2026-11-21..26): 42 sessions of daemons that died had no end line, so nothing told why.
     */
    public void close(String reason) {
        if (!stopped.compareAndSet(false, true)) return;
        int held = captures.size();
        captures.values().forEach(capture -> capture.ended("daemon_stopped: " + reason));
        org.treblereel.mcp.diagnostics.QuillLog.info(
                "Daemon " + key.key16() + " stopped (" + reason + ") with " + held + " open sessions");
        DaemonAnnouncement.remove(key.announcement(), token);
        try {
            listener.close();
        } catch (IOException ignored) {
            // Nothing more to release.
        }
        for (Socket socket : open) {
            try {
                socket.close();
            } catch (IOException ignored) {
                // Its session ends with its input.
            }
        }
        timer.shutdownNow();
        exited.countDown();
    }
}

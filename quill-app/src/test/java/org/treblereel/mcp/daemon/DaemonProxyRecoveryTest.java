package org.treblereel.mcp.daemon;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.treblereel.mcp.diagnostics.SessionDiagnostics;
import org.treblereel.mcp.mcp.project.ProjectRegistry;
import org.treblereel.mcp.mcp.server.McpStdioServer;
import org.treblereel.mcp.mcp.server.McpToolProfile;

/** A daemon can go away under a session: killed, crashed, or replaced. The session goes on. */
class DaemonProxyRecoveryTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String INITIALIZE =
            "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{\"protocolVersion\":\"2025-06-18\",\"capabilities\":{},\"clientInfo\":{\"name\":\"recovery-test\",\"version\":\"1\"}}}";

    @TempDir Path root;
    private ProjectRegistry registry;
    private DaemonKey key;
    private final List<DaemonServer> daemons = new CopyOnWriteArrayList<>();
    private final List<AutoCloseable> closeables = new CopyOnWriteArrayList<>();

    @BeforeEach
    void setUp() throws Exception {
        Files.createDirectories(root.resolve(".quill"));
        Path binary = Files.writeString(root.resolve("quill-binary"), "binary");
        key = DaemonKey.of(null, List.of(root), binary, "test").orElseThrow();
        registry = new ProjectRegistry();
        registry.register(root);
    }

    @AfterEach
    void tearDown() throws Exception {
        daemons.forEach(DaemonServer::close);
        for (AutoCloseable closeable : closeables) closeable.close();
        registry.close();
    }

    /**
     * A daemon that accepts a session, answers its initialize and then nothing: the session's later
     * requests stay in flight until {@link #lose()} drops the connection.
     */
    private final class DoomedDaemon {
        final ServerSocket listener = new ServerSocket();
        final String token = "d".repeat(64);
        volatile Socket session;
        final List<String> received = new CopyOnWriteArrayList<>();

        DoomedDaemon() throws Exception {
            listener.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
            closeables.add(listener);
            assertTrue(
                    new DaemonAnnouncement(
                                    listener.getLocalPort(), token, 1, "test", "project", "/")
                            .publish(key.announcement()));
            Thread.startVirtualThread(
                    () -> {
                        try {
                            Socket socket = listener.accept();
                            var in =
                                    new BufferedReader(
                                            new InputStreamReader(
                                                    socket.getInputStream(),
                                                    StandardCharsets.UTF_8));
                            OutputStream out = socket.getOutputStream();
                            in.readLine(); // hello
                            out.write("{\"ok\":true}\n".getBytes(StandardCharsets.UTF_8));
                            session = socket;
                            for (String line; (line = in.readLine()) != null; ) {
                                received.add(line);
                                if (line.contains("\"initialize\""))
                                    out.write(
                                            "{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{\"protocolVersion\":\"2025-06-18\",\"capabilities\":{},\"serverInfo\":{\"name\":\"doomed\",\"version\":\"0\"}}}\n"
                                                    .getBytes(StandardCharsets.UTF_8));
                                out.flush();
                            }
                        } catch (IOException closed) {
                            // Dropped by the test.
                        }
                    });
        }

        void lose() throws Exception {
            listener.close();
            session.close();
        }
    }

    private final class Client {
        final PipedOutputStream toProxy = new PipedOutputStream();
        final BufferedReader in;
        final CompletableFuture<DaemonProxy.Outcome> outcome;

        Client(DaemonProxy.Starter starter, Supplier<DaemonProxy.StandaloneSession> standalone)
                throws Exception {
            this(starter, standalone, null);
        }

        Client(
                DaemonProxy.Starter starter,
                Supplier<DaemonProxy.StandaloneSession> standalone,
                Supplier<DaemonProxy.StandaloneSession> successor)
                throws Exception {
            var proxyIn = new PipedInputStream(toProxy, 65536);
            var fromProxy = new PipedInputStream(65536);
            var proxyOut = new PipedOutputStream(fromProxy);
            in = new BufferedReader(new InputStreamReader(fromProxy, StandardCharsets.UTF_8));
            outcome =
                    CompletableFuture.supplyAsync(
                            () ->
                                    DaemonProxy.run(
                                            key,
                                            new DaemonHello(
                                                    "", "router", false, null, false, 1, "test",
                                                    false),
                                            proxyIn,
                                            proxyOut,
                                            Duration.ofSeconds(2),
                                            starter,
                                            standalone,
                                            successor));
        }

        void send(String line) throws Exception {
            toProxy.write((line + "\n").getBytes(StandardCharsets.UTF_8));
            toProxy.flush();
        }

        JsonNode read() throws Exception {
            return JSON.readTree(
                    CompletableFuture.supplyAsync(
                                    () -> {
                                        try {
                                            return in.readLine();
                                        } catch (IOException closed) {
                                            return null;
                                        }
                                    })
                            .get(20, TimeUnit.SECONDS));
        }

        void finish() throws Exception {
            toProxy.close();
            assertEquals(DaemonProxy.Outcome.SERVED, outcome.get(20, TimeUnit.SECONDS));
        }
    }

    private static void eventually(java.util.function.BooleanSupplier condition) throws Exception {
        for (int i = 0; i < 100 && !condition.getAsBoolean(); i++) Thread.sleep(50);
        assertTrue(condition.getAsBoolean());
    }

    private static List<String> names(JsonNode response) {
        List<String> names = new ArrayList<>();
        response.at("/result/tools").forEach(tool -> names.add(tool.path("name").asText()));
        return names;
    }

    @Test
    void lostDaemonFailsInFlightRequestsAndTheNextIsServedByANewDaemon() throws Exception {
        var doomed = new DoomedDaemon();
        var starts = new AtomicInteger();
        var client =
                new Client(
                        () -> {
                            starts.incrementAndGet();
                            DaemonServer.open(key, registry, "test", Duration.ofSeconds(30))
                                    .ifPresent(daemons::add);
                        },
                        null);
        client.send(INITIALIZE);
        assertEquals("doomed", client.read().at("/result/serverInfo/name").asText());
        client.send("{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}");
        client.send(
                "{\"jsonrpc\":\"2.0\",\"id\":5,\"method\":\"tools/call\",\"params\":{\"name\":\"search_tools\",\"arguments\":{\"query\":\"x\"}}}");
        eventually(() -> doomed.received.size() == 3);

        doomed.lose();
        JsonNode failed = client.read();
        assertEquals(5, failed.path("id").asInt(), failed.toString());
        assertEquals(-32000, failed.at("/error/code").asInt(), failed.toString());
        assertTrue(failed.at("/error/message").asText().contains("daemon"), failed.toString());

        // No re-initialize from the client: the proxy replayed its handshake to the new daemon.
        client.send("{\"jsonrpc\":\"2.0\",\"id\":6,\"method\":\"tools/list\",\"params\":{}}");
        JsonNode listed = client.read();
        assertEquals(6, listed.path("id").asInt(), listed.toString());
        assertFalse(names(listed).isEmpty(), listed.toString());
        assertEquals(1, starts.get());
        assertEquals(1, daemons.size());
        client.finish();
    }

    /** Sessions come and go: whoever serves may be lost more than once in a long session. */
    @Test
    void everyLossIsFollowedByANewServer() throws Exception {
        var doomed = new DoomedDaemon();
        var starts = new AtomicInteger();
        var standalones = new AtomicInteger();
        var client =
                new Client(
                        () -> {
                            starts.incrementAndGet();
                            DaemonServer.open(key, registry, "test", Duration.ofSeconds(30))
                                    .ifPresent(daemons::add);
                        },
                        () -> {
                            standalones.incrementAndGet();
                            return null;
                        });
        client.send(INITIALIZE);
        client.read();
        client.send("{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}");
        eventually(() -> doomed.received.size() == 2);
        doomed.lose();
        // A request sent before the proxy sees the loss is in flight and gets the retry error.
        eventually(() -> starts.get() == 1);
        client.send("{\"jsonrpc\":\"2.0\",\"id\":6,\"method\":\"tools/list\",\"params\":{}}");
        assertFalse(names(client.read()).isEmpty());
        assertEquals(1, starts.get());

        daemons.getFirst().close(); // the second server goes away too
        eventually(() -> starts.get() == 2);
        client.send("{\"jsonrpc\":\"2.0\",\"id\":7,\"method\":\"tools/list\",\"params\":{}}");
        JsonNode listed = client.read();
        assertEquals(7, listed.path("id").asInt(), listed.toString());
        assertFalse(names(listed).isEmpty(), listed.toString());
        assertEquals(2, starts.get(), "A third server was started");
        assertEquals(0, standalones.get(), "The last resort was not needed");
        client.finish();
    }

    /**
     * A rebuilt Quill replaced this one's executable while the session ran: when its daemon goes,
     * the old process must not become the next daemon with its old code. The session moves to the
     * new build instead (casehub, 2026-11-30: a killed daemon was taken over by an older session).
     */
    @Test
    void afterARebuildALostDaemonHandsTheSessionToTheNewBuild() throws Exception {
        var doomed = new DoomedDaemon();
        var starts = new AtomicInteger();
        var successors = new AtomicInteger();
        var client =
                new Client(
                        () -> starts.incrementAndGet(),
                        null,
                        () -> {
                            successors.incrementAndGet();
                            return inProcessServer();
                        });
        client.send(INITIALIZE);
        client.read();
        client.send("{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}");
        eventually(() -> doomed.received.size() == 2);
        doomed.lose();
        eventually(() -> successors.get() == 1);

        client.send("{\"jsonrpc\":\"2.0\",\"id\":7,\"method\":\"tools/list\",\"params\":{}}");
        JsonNode listed = client.read();
        assertEquals(7, listed.path("id").asInt(), listed.toString());
        assertFalse(names(listed).isEmpty(), listed.toString());
        assertEquals(0, starts.get(), "The outdated process became the daemon");
        assertEquals(1, successors.get());
        client.finish();
    }

    /** While the build on disk is the one running, a lost daemon is replaced as before. */
    @Test
    void withoutARebuildALostDaemonIsReplacedAsBefore() throws Exception {
        var doomed = new DoomedDaemon();
        var starts = new AtomicInteger();
        var client =
                new Client(
                        () -> {
                            starts.incrementAndGet();
                            DaemonServer.open(key, registry, "test", Duration.ofSeconds(30))
                                    .ifPresent(daemons::add);
                        },
                        null,
                        () -> null);
        client.send(INITIALIZE);
        client.read();
        client.send("{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}");
        eventually(() -> doomed.received.size() == 2);
        doomed.lose();
        eventually(() -> starts.get() == 1);
        client.send("{\"jsonrpc\":\"2.0\",\"id\":6,\"method\":\"tools/list\",\"params\":{}}");
        assertFalse(names(client.read()).isEmpty());
        client.finish();
    }

    private DaemonProxy.StandaloneSession inProcessServer() {
        try {
            var toServer = new PipedOutputStream();
            var serverIn = new PipedInputStream(toServer, 65536);
            var fromServer = new PipedInputStream(65536);
            var serverOut = new PipedOutputStream(fromServer);
            Thread.startVirtualThread(
                    () ->
                            McpStdioServer.serve(
                                    registry,
                                    serverIn,
                                    serverOut,
                                    McpToolProfile.parse("router"),
                                    new SessionDiagnostics(false, null, Map.of())));
            return new DaemonProxy.StandaloneSession() {
                @Override
                public OutputStream toServer() {
                    return toServer;
                }

                @Override
                public InputStream fromServer() {
                    return fromServer;
                }
            };
        } catch (IOException failed) {
            throw new java.io.UncheckedIOException(failed);
        }
    }

    @Test
    void whenNoDaemonComesBackTheSessionFinishesStandalone() throws Exception {
        var doomed = new DoomedDaemon();
        var standalones = new AtomicInteger();
        Supplier<DaemonProxy.StandaloneSession> standalone =
                () -> {
                    standalones.incrementAndGet();
                    try {
                        var toServer = new PipedOutputStream();
                        var serverIn = new PipedInputStream(toServer, 65536);
                        var fromServer = new PipedInputStream(65536);
                        var serverOut = new PipedOutputStream(fromServer);
                        Thread.startVirtualThread(
                                () ->
                                        McpStdioServer.serve(
                                                registry,
                                                serverIn,
                                                serverOut,
                                                McpToolProfile.parse("router"),
                                                new SessionDiagnostics(false, null, Map.of())));
                        return new DaemonProxy.StandaloneSession() {
                            @Override
                            public OutputStream toServer() {
                                return toServer;
                            }

                            @Override
                            public InputStream fromServer() {
                                return fromServer;
                            }
                        };
                    } catch (IOException failed) {
                        throw new java.io.UncheckedIOException(failed);
                    }
                };
        var client = new Client(() -> {}, standalone); // no daemon can be started any more
        client.send(INITIALIZE);
        client.read();
        client.send("{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}");
        eventually(() -> doomed.received.size() == 2);
        doomed.lose();
        eventually(() -> standalones.get() == 1);

        client.send("{\"jsonrpc\":\"2.0\",\"id\":7,\"method\":\"tools/list\",\"params\":{}}");
        JsonNode listed = client.read();
        assertEquals(7, listed.path("id").asInt(), listed.toString());
        assertFalse(names(listed).isEmpty(), listed.toString());
        assertEquals(1, standalones.get());
        client.finish();
    }
}

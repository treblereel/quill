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
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.treblereel.mcp.mcp.project.ProjectRegistry;

class DaemonProxyTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String META =
            "\"_meta\":{\"io.modelcontextprotocol/protocolVersion\":\"2026-07-28\","
                    + "\"io.modelcontextprotocol/clientCapabilities\":{}}";

    @TempDir Path root;
    private ProjectRegistry registry;
    private DaemonKey key;
    private final List<DaemonServer> daemons = new CopyOnWriteArrayList<>();
    private final AtomicInteger starts = new AtomicInteger();

    @BeforeEach
    void setUp() throws Exception {
        Files.createDirectories(root.resolve(".quill"));
        Path binary = Files.writeString(root.resolve("quill-binary"), "binary");
        key = DaemonKey.of(null, List.of(root), binary, "test").orElseThrow();
        registry = new ProjectRegistry();
        registry.register(root);
    }

    @AfterEach
    void tearDown() {
        daemons.forEach(DaemonServer::close);
        registry.close();
    }

    private void startDaemon() throws IOException {
        starts.incrementAndGet();
        DaemonServer.open(key, registry, "test", Duration.ofSeconds(30)).ifPresent(daemons::add);
    }

    private static DaemonHello hello(String tools) {
        return new DaemonHello("", tools, false, null, false, 1, "test", false);
    }

    /** A client talking to {@code DaemonProxy.run} over pipes, as a host talks to quill --mcp. */
    private final class Client implements AutoCloseable {
        final PipedOutputStream toProxy = new PipedOutputStream();
        final BufferedReader in;
        final CompletableFuture<DaemonProxy.Outcome> outcome;

        Client(String tools, Duration timeout, DaemonProxy.Starter starter) throws Exception {
            var proxyIn = new PipedInputStream(toProxy, 65536);
            var fromProxy = new PipedInputStream(65536);
            var proxyOut = new PipedOutputStream(fromProxy);
            in = new BufferedReader(new InputStreamReader(fromProxy, StandardCharsets.UTF_8));
            outcome =
                    CompletableFuture.supplyAsync(
                            () -> {
                                try (proxyOut) {
                                    return DaemonProxy.run(
                                            key, hello(tools), proxyIn, proxyOut, timeout, starter);
                                } catch (IOException closed) {
                                    throw new java.io.UncheckedIOException(closed);
                                }
                            });
        }

        JsonNode call(String line) throws Exception {
            toProxy.write((line + "\n").getBytes(StandardCharsets.UTF_8));
            toProxy.flush();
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

        List<String> legacyTools() throws Exception {
            call(
                    "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{\"protocolVersion\":\"2025-06-18\",\"capabilities\":{},\"clientInfo\":{\"name\":\"proxy-test\",\"version\":\"1\"}}}");
            toProxy.write(
                    "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}\n"
                            .getBytes(StandardCharsets.UTF_8));
            return names(
                    call("{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/list\",\"params\":{}}"));
        }

        @Override
        public void close() throws Exception {
            toProxy.close();
            assertEquals(DaemonProxy.Outcome.SERVED, outcome.get(20, TimeUnit.SECONDS));
        }
    }

    private static List<String> names(JsonNode response) {
        List<String> names = new ArrayList<>();
        response.at("/result/tools").forEach(tool -> names.add(tool.path("name").asText()));
        return names;
    }

    @Test
    void forwardsBothWaysUnchanged() throws Exception {
        List<String> legacy;
        try (var client = new Client("claude", Duration.ofSeconds(10), this::startDaemon)) {
            legacy = client.legacyTools();
            assertTrue(legacy.contains("get_context"), legacy.toString());
        }
        try (var modern = new Client("claude", Duration.ofSeconds(10), this::startDaemon)) {
            JsonNode discovered =
                    modern.call(
                            "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"server/discover\",\"params\":{"
                                    + META
                                    + "}}");
            assertTrue(discovered.has("result"), discovered.toString());
            assertEquals(
                    legacy,
                    names(
                            modern.call(
                                    "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/list\",\"params\":{"
                                            + META
                                            + "}}")),
                    "Both protocol generations pass through the proxy");
        }
    }

    @Test
    void startsADaemonWhenNoneIsAnnounced() throws Exception {
        try (var first = new Client("router", Duration.ofSeconds(10), this::startDaemon)) {
            assertFalse(first.legacyTools().isEmpty());
        }
        assertEquals(1, starts.get());
        try (var second = new Client("router", Duration.ofSeconds(10), this::startDaemon)) {
            assertFalse(second.legacyTools().isEmpty());
        }
        assertEquals(1, starts.get(), "An announced daemon is reused, not started again");
    }

    @Test
    void twoProxiesStartingTogetherShareOneDaemon() throws Exception {
        try (var a = new Client("router", Duration.ofSeconds(10), this::startDaemon);
                var b = new Client("claude", Duration.ofSeconds(10), this::startDaemon)) {
            var tools = CompletableFuture.supplyAsync(() -> quietly(a));
            assertFalse(b.legacyTools().isEmpty());
            assertFalse(tools.get(20, TimeUnit.SECONDS).isEmpty());
            assertEquals(1, daemons.size(), "One daemon serves both sessions");
            assertEquals(
                    daemons.getFirst().port(),
                    DaemonAnnouncement.read(key.announcement()).orElseThrow().port());
        }
    }

    private static List<String> quietly(Client client) {
        try {
            return client.legacyTools();
        } catch (Exception failure) {
            throw new IllegalStateException(failure);
        }
    }

    @Test
    void hungDaemonEndsInUnavailable() throws Exception {
        try (ServerSocket hung = new ServerSocket()) {
            hung.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
            new DaemonAnnouncement(hung.getLocalPort(), "f".repeat(64), 1, "test", "project", "/")
                    .publish(key.announcement());
            var read = new AtomicInteger();
            InputStream untouched =
                    new InputStream() {
                        @Override
                        public int read() {
                            read.incrementAndGet();
                            return -1;
                        }
                    };
            long started = System.nanoTime();
            var outcome =
                    DaemonProxy.run(
                            key,
                            hello("router"),
                            untouched,
                            OutputStream.nullOutputStream(),
                            Duration.ofSeconds(1),
                            starts::incrementAndGet);
            assertEquals(DaemonProxy.Outcome.UNAVAILABLE, outcome);
            assertTrue(Duration.ofNanos(System.nanoTime() - started).toMillis() < 3000);
            assertEquals(0, read.get(), "Nothing of the client's input was consumed");
            assertEquals(1, starts.get(), "It tried to start a daemon once");
        }
    }

    @Test
    void standaloneConditions() throws Exception {
        Map<String, String> none = Map.of();
        assertTrue(
                DaemonProxy.standaloneReason(false, none::get, "Mac OS X", null, List.of(root))
                        .isEmpty());
        assertTrue(DaemonProxy.standaloneReason(false, none::get, "Linux", root, null).isEmpty());
        assertEquals(
                "--standalone",
                DaemonProxy.standaloneReason(true, none::get, "Linux", null, List.of(root))
                        .orElseThrow());
        for (String off : List.of("0", "false", "no")) {
            assertTrue(
                    DaemonProxy.standaloneReason(
                                    false,
                                    Map.of("QUILL_DAEMON", off)::get,
                                    "Linux",
                                    null,
                                    List.of(root))
                            .isPresent(),
                    off);
        }
        assertTrue(
                DaemonProxy.standaloneReason(
                                false,
                                Map.of("QUILL_DAEMON", "1")::get,
                                "Linux",
                                null,
                                List.of(root))
                        .isEmpty());
        assertTrue(
                DaemonProxy.standaloneReason(false, none::get, "Windows 11", null, List.of(root))
                        .isPresent());
        Path other = Files.createDirectories(root.resolve("other"));
        assertTrue(
                DaemonProxy.standaloneReason(false, none::get, "Linux", null, List.of(root, other))
                        .isPresent());

        Path locked = Files.createDirectories(root.resolve("locked/.quill"));
        Files.setPosixFilePermissions(locked, PosixFilePermissions.fromString("r-xr-xr-x"));
        try {
            assertTrue(
                    DaemonProxy.standaloneReason(
                                    false, none::get, "Linux", null, List.of(locked.getParent()))
                            .isPresent());
        } finally {
            Files.setPosixFilePermissions(locked, PosixFilePermissions.fromString("rwxr-xr-x"));
        }
        // A project that was never initialized is not given a .quill by merely being served.
        Path fresh = Files.createDirectories(root.resolve("fresh"));
        assertTrue(
                DaemonProxy.standaloneReason(false, none::get, "Linux", null, List.of(fresh))
                        .isPresent());
        assertFalse(
                Files.exists(fresh.resolve(".quill")), "No .quill appears in a plain directory");
        // A workspace root is Quill's own: its .quill is created for the daemon.
        Path workspace = Files.createDirectories(root.resolve("workspace"));
        assertTrue(
                DaemonProxy.standaloneReason(false, none::get, "Linux", workspace, null).isEmpty());
        assertTrue(Files.isDirectory(workspace.resolve(".quill")));
    }
}

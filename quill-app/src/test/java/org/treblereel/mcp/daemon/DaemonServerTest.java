package org.treblereel.mcp.daemon;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.treblereel.mcp.mcp.project.ProjectRegistry;

class DaemonServerTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    @TempDir Path root;
    private ProjectRegistry registry;
    private DaemonKey key;
    private final List<DaemonServer> servers = new ArrayList<>();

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
        servers.forEach(DaemonServer::close);
        registry.close();
        org.treblereel.mcp.diagnostics.DebugTrace.configure(false, root);
        org.treblereel.mcp.diagnostics.UxTelemetry.configure(false, root, null);
    }

    private DaemonServer open(Duration idle) throws Exception {
        DaemonServer server = DaemonServer.open(key, registry, "test", idle).orElseThrow();
        servers.add(server);
        return server;
    }

    private DaemonAnnouncement announced() {
        return DaemonAnnouncement.read(key.announcement()).orElseThrow();
    }

    /** A connection that said hello; lines go both ways after it. */
    private static final class Connection implements AutoCloseable {
        final Socket socket = new Socket();
        final BufferedReader in;

        Connection(int port, String firstLine) throws Exception {
            socket.connect(new InetSocketAddress(InetAddress.getLoopbackAddress(), port), 2000);
            socket.setSoTimeout(15000);
            in =
                    new BufferedReader(
                            new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
            send(firstLine);
        }

        void send(String line) throws Exception {
            socket.getOutputStream().write((line + "\n").getBytes(StandardCharsets.UTF_8));
            socket.getOutputStream().flush();
        }

        JsonNode call(String line) throws Exception {
            send(line);
            return JSON.readTree(in.readLine());
        }

        List<String> tools() throws Exception {
            call(
                    "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{\"protocolVersion\":\"2025-06-18\",\"capabilities\":{},\"clientInfo\":{\"name\":\"daemon-test\",\"version\":\"1\"}}}");
            send("{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}");
            List<String> names = new ArrayList<>();
            call("{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/list\",\"params\":{}}")
                    .at("/result/tools")
                    .forEach(tool -> names.add(tool.path("name").asText()));
            return names;
        }

        @Override
        public void close() throws Exception {
            socket.close();
        }
    }

    private Connection session(String tools, boolean debug) throws Exception {
        return session(tools, debug, false);
    }

    private Connection session(String tools, boolean debug, boolean telemetry) throws Exception {
        var a = announced();
        var connection =
                new Connection(
                        a.port(),
                        new DaemonHello(
                                        a.token(),
                                        tools,
                                        debug,
                                        root.toString(),
                                        telemetry,
                                        1,
                                        "test",
                                        false)
                                .toLine());
        assertEquals("{\"ok\":true}", connection.in.readLine());
        return connection;
    }

    @Test
    void listensOnLoopbackOnlyAndAnnouncesItself() throws Exception {
        DaemonServer server = open(Duration.ofSeconds(30));
        assertTrue(server.address().isLoopbackAddress(), server.address().toString());
        var a = announced();
        assertEquals(server.port(), a.port());
        assertTrue(a.token().matches("[0-9a-f]{64}"), "256 random bits in hex");
        assertEquals(ProcessHandle.current().pid(), a.pid());
        assertEquals(root.toRealPath().toString(), a.root());
        assertEquals(
                "rw-------",
                PosixFilePermissions.toString(Files.getPosixFilePermissions(key.announcement())));
        assertTrue(DaemonServer.answers(a, Duration.ofSeconds(2)));
    }

    @Test
    void wrongOrMissingTokenIsClosedWithoutAnAnswer() throws Exception {
        DaemonServer server = open(Duration.ofSeconds(30));
        String wrong =
                new DaemonHello("0".repeat(64), "claude", false, null, false, 1, "test", false)
                        .toLine();
        for (String first :
                List.of(
                        wrong,
                        "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\"}",
                        "hello")) {
            try (var connection = new Connection(server.port(), first)) {
                assertEquals(null, connection.in.readLine(), first);
            }
        }
        var forged =
                new DaemonAnnouncement(server.port(), "0".repeat(64), 1, "test", "project", "/");
        assertFalse(DaemonServer.answers(forged, Duration.ofSeconds(2)));
    }

    @Test
    void twoConnectionsGetTheirOwnProfiles() throws Exception {
        open(Duration.ofSeconds(30));
        try (var claude = session("claude", false);
                var router = session("router", false)) {
            List<String> claudeTools = claude.tools();
            List<String> routerTools = router.tools();
            assertTrue(claudeTools.contains("get_context"), claudeTools.toString());
            assertFalse(routerTools.contains("get_context"), routerTools.toString());
            assertNotEquals(claudeTools, routerTools);
        }
    }

    @Test
    void exitsAfterTheIdlePeriodAndRemovesItsAnnouncement() throws Exception {
        DaemonServer server = open(Duration.ofMillis(600));
        try (var first = session("router", false)) {
            first.tools();
        }
        Thread.sleep(300);
        try (var second = session("router", false)) {
            // Opened within the idle period: the pending exit is off while it stays open.
            Thread.sleep(1200);
            assertTrue(DaemonServer.answers(announced(), Duration.ofSeconds(2)));
        }
        assertTrue(server.awaitExit(Duration.ofSeconds(5)), "Exits once idle for the whole period");
        assertFalse(Files.exists(key.announcement()));
    }

    @Test
    void neverConnectedDaemonAlsoExits() throws Exception {
        DaemonServer server = open(Duration.ofMillis(300));
        assertTrue(server.awaitExit(Duration.ofSeconds(5)));
        assertFalse(Files.exists(key.announcement()));
    }

    @Test
    void secondDaemonForTheSameKeyStandsDown() throws Exception {
        DaemonServer first = open(Duration.ofSeconds(30));
        assertTrue(DaemonServer.open(key, registry, "test", Duration.ofSeconds(30)).isEmpty());
        assertEquals(first.port(), announced().port(), "The first announcement stays");
    }

    @Test
    void staleAnnouncementOfAForeignListenerIsReplaced() throws Exception {
        try (ServerSocket foreign = new ServerSocket()) {
            foreign.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
            new DaemonAnnouncement(
                            foreign.getLocalPort(), "f".repeat(64), 1, "test", "project", "/")
                    .publish(key.announcement());
            DaemonServer server = open(Duration.ofSeconds(30));
            assertEquals(server.port(), announced().port());
            assertNotEquals(foreign.getLocalPort(), announced().port());
        }
    }

    /**
     * caseflows (2026-11-27): --telemetry in .mcp.json recorded nothing, because only a standalone
     * server configured telemetry and on macOS every session goes through the shared daemon. Like
     * debug, it is daemon-wide once any session asks for it.
     */
    @Test
    void aSessionAskingForTelemetryTurnsItOnForTheDaemon() throws Exception {
        open(Duration.ofSeconds(30));
        try (var plain = session("claude", false, false)) {
            plain.tools();
        }
        assertFalse(org.treblereel.mcp.diagnostics.UxTelemetry.enabled());
        try (var measured = session("claude", false, true)) {
            measured.tools();
        }
        assertTrue(org.treblereel.mcp.diagnostics.UxTelemetry.enabled());
        assertEquals(
                root.toAbsolutePath().normalize().resolve(".quill/telemetry/mcp-tools.jsonl"),
                org.treblereel.mcp.diagnostics.UxTelemetry.logFile());
    }

    @Test
    void tokenIsNeverLogged() throws Exception {
        PrintStream original = System.err;
        var captured = new ByteArrayOutputStream();
        String token;
        try {
            System.setErr(new PrintStream(captured, true, StandardCharsets.UTF_8));
            DaemonServer server = open(Duration.ofSeconds(30));
            token = announced().token();
            try (var debug = session("router", true)) {
                debug.tools();
            }
            try (var wrong =
                    new Connection(
                            server.port(), "{\"quill_daemon_hello\":1,\"token\":\"nope\"}")) {
                wrong.in.readLine();
            }
            Thread.sleep(300);
        } finally {
            System.setErr(original);
        }
        assertFalse(captured.toString(StandardCharsets.UTF_8).contains(token), "stderr");
        try (var files = Files.walk(root.resolve(".quill"))) {
            for (Path file : files.filter(Files::isRegularFile).toList()) {
                // The announcement itself holds the token; compared by name, the temp dir is a
                // symlink.
                if (file.getFileName().equals(key.announcement().getFileName())) continue;
                assertFalse(Files.readString(file).contains(token), file.toString());
            }
        }
        try (var sessions = Files.list(root.resolve(".quill/debug/sessions"))) {
            assertEquals(1, sessions.count(), "The debug session was captured");
        }
    }

    /**
     * Real use (casehub, 2026-11-21..26): 42 captured sessions of dead daemons had no end line, so
     * nothing told why they ended. A daemon that stops ends the sessions it still holds with its
     * reason.
     */
    @Test
    void aStoppingDaemonEndsTheSessionsItHoldsWithItsReason() throws Exception {
        DaemonServer server = open(Duration.ofSeconds(30));
        try (var held = session("router", true)) {
            held.tools();

            server.close("shutdown_signal");

            Path file;
            try (var sessions = Files.list(root.resolve(".quill/debug/sessions"))) {
                file = sessions.findFirst().orElseThrow();
            }
            JsonNode end = null;
            for (String line : Files.readAllLines(file)) {
                JsonNode node = JSON.readTree(line);
                if (node.path("kind").asText().equals("session_end")) end = node;
            }
            assertTrue(end != null, Files.readString(file));
            assertEquals("daemon_stopped: shutdown_signal", end.path("reason").asText());
        }
    }
}

package org.treblereel.mcp.mcp.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.treblereel.mcp.diagnostics.SessionDiagnostics;
import org.treblereel.mcp.mcp.project.ProjectRegistry;

/** The shared daemon runs one MCP session per connection over a registry none of them owns. */
class SharedRegistrySessionsTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    @TempDir Path root;

    /** One client connection to a {@code serve} call running on its own thread. */
    private final class Client implements AutoCloseable {
        final PipedOutputStream toServer = new PipedOutputStream();
        final BufferedWriter out;
        final BufferedReader in;
        final Thread server;

        Client(ProjectRegistry registry, String profile) throws Exception {
            var serverInput = new PipedInputStream(toServer, 65536);
            var clientInput = new PipedInputStream(65536);
            var serverOutput = new PipedOutputStream(clientInput);
            out = new BufferedWriter(new OutputStreamWriter(toServer, StandardCharsets.UTF_8));
            in = new BufferedReader(new InputStreamReader(clientInput, StandardCharsets.UTF_8));
            server =
                    Thread.startVirtualThread(
                            () ->
                                    McpStdioServer.serve(
                                            registry,
                                            serverInput,
                                            serverOutput,
                                            McpToolProfile.parse(profile),
                                            new SessionDiagnostics(
                                                    true, root, Map.of("tools", profile))));
        }

        JsonNode call(String line) throws Exception {
            out.write(line + "\n");
            out.flush();
            // Not try-with-resources: closing the executor would wait for a read that never ends.
            var reads = Executors.newVirtualThreadPerTaskExecutor();
            try {
                return JSON.readTree(reads.submit(in::readLine).get(20, TimeUnit.SECONDS));
            } finally {
                reads.shutdownNow();
            }
        }

        List<String> toolNames(int id) throws Exception {
            List<String> names = new ArrayList<>();
            call("{\"jsonrpc\":\"2.0\",\"id\":" + id + ",\"method\":\"tools/list\",\"params\":{}}")
                    .at("/result/tools")
                    .forEach(tool -> names.add(tool.path("name").asText()));
            return names;
        }

        void initialize(int id) throws Exception {
            call(
                    "{\"jsonrpc\":\"2.0\",\"id\":"
                            + id
                            + ",\"method\":\"initialize\",\"params\":{\"protocolVersion\":\"2025-06-18\",\"capabilities\":{},\"clientInfo\":{\"name\":\"shared-test\",\"version\":\"1\"}}}");
            out.write("{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}\n");
            out.flush();
        }

        @Override
        public void close() throws Exception {
            out.close();
            assertTrue(server.join(Duration.ofSeconds(10)), "The session ends with its input");
        }
    }

    private static String searchTools(int id) {
        return "{\"jsonrpc\":\"2.0\",\"id\":"
                + id
                + ",\"method\":\"tools/call\",\"params\":{\"name\":\"search_tools\",\"arguments\":{\"query\":\"implementations\",\"limit\":1}}}";
    }

    @Test
    void twoSessionsShareARegistryAndKeepTheirOwnCaptures() throws Exception {
        // A registered root, not a scope that never resolves: the claude profile asks the registry
        // how many projects it serves while it builds its catalog.
        var registry = new ProjectRegistry();
        registry.register(root);
        try {
            var router = new Client(registry, "router");
            var claude = new Client(registry, "claude");
            router.initialize(11);
            claude.initialize(21);
            List<String> routerTools = router.toolNames(12);
            List<String> claudeTools = claude.toolNames(22);
            assertNotEquals(routerTools, claudeTools, "Each session lists its own profile");
            assertTrue(claudeTools.contains("get_context"), claudeTools.toString());
            assertFalse(routerTools.contains("get_context"), routerTools.toString());
            assertEquals(13, router.call(searchTools(13)).path("id").asInt());

            router.close();
            assertEquals(
                    23,
                    claude.call(searchTools(23)).path("id").asInt(),
                    "Closing one session leaves the other answering");
            claude.close();

            // Neither session owned the registry: a later one is still served from it.
            var later = new Client(registry, "router");
            later.initialize(31);
            assertEquals(32, later.call(searchTools(32)).path("id").asInt());
            later.close();
            registry.waitStatus(); // throws once the registry is closed
        } finally {
            registry.close();
        }

        List<Path> files;
        try (var listed = Files.list(root.resolve(".quill/debug/sessions"))) {
            files = listed.sorted().toList();
        }
        assertEquals(3, files.size(), files.toString());
        List<List<String>> ids = new ArrayList<>();
        for (Path file : files) {
            List<JsonNode> lines = new ArrayList<>();
            for (String line : Files.readAllLines(file)) lines.add(JSON.readTree(line));
            assertEquals("session_start", lines.getFirst().path("kind").asText(), file.toString());
            assertEquals("session_end", lines.getLast().path("kind").asText(), file.toString());
            assertEquals(
                    1,
                    lines.stream()
                            .filter(l -> "session_start".equals(l.path("kind").asText()))
                            .count());
            assertEquals(
                    1,
                    lines.stream()
                            .filter(l -> "session_end".equals(l.path("kind").asText()))
                            .count());
            ids.add(
                    lines.stream()
                            .map(l -> l.path("rpc_id").asText(""))
                            .filter(id -> !id.isEmpty())
                            .distinct()
                            .sorted()
                            .toList());
        }
        ids.sort(java.util.Comparator.comparing(List::toString));
        assertEquals(
                List.of(List.of("11", "12", "13"), List.of("21", "22", "23"), List.of("31", "32")),
                ids,
                "No line of one session appears in another's file");
    }
}

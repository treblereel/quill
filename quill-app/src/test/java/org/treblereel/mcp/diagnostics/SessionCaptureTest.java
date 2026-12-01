package org.treblereel.mcp.diagnostics;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.modelcontextprotocol.spec.McpSchema;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SessionCaptureTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    @TempDir Path tempDir;

    @AfterEach
    void disable() {
        SessionCapture.configure(false, tempDir);
    }

    @Test
    void requestAndResponseShareSessionAndRpcId() throws Exception {
        SessionCapture.configure(true, tempDir);
        Path file = SessionCapture.file();
        assertEquals(tempDir.resolve(".quill/debug/sessions"), file.getParent());

        SessionCapture.incoming(
                new McpSchema.JSONRPCRequest(
                        "2.0",
                        "tools/call",
                        7,
                        Map.of(
                                "name",
                                "execute_tool",
                                "arguments",
                                Map.of(
                                        "name",
                                        "search_classes",
                                        "arguments",
                                        Map.of("pattern", "*Service")))));
        SessionCapture.outgoing(
                new McpSchema.JSONRPCResponse(
                        "2.0",
                        7,
                        McpSchema.CallToolResult.builder()
                                .addTextContent("found")
                                .isError(false)
                                .build(),
                        null));

        List<JsonNode> lines = lines(file);
        assertEquals(2, lines.size());
        String stem = file.getFileName().toString().replace(".jsonl", "");
        JsonNode request = lines.get(0);
        JsonNode response = lines.get(1);
        for (JsonNode line : lines) {
            assertEquals(stem, line.path("session").asText());
            assertEquals("7", line.path("rpc_id").asText());
            assertEquals("tools/call", line.path("method").asText());
            assertEquals("execute_tool", line.path("tool").asText());
            assertEquals("search_classes", line.path("inner_tool").asText());
            assertTrue(line.path("chars").asInt() > 0);
        }
        assertEquals("in", request.path("direction").asText());
        assertEquals("request", request.path("kind").asText());
        assertEquals(
                "*Service", request.at("/message/params/arguments/arguments/pattern").asText());
        assertEquals(1, request.path("seq").asInt());
        assertEquals("out", response.path("direction").asText());
        assertEquals("response", response.path("kind").asText());
        assertEquals(2, response.path("seq").asInt());
        assertFalse(response.path("is_error").asBoolean(true));
        assertTrue(response.path("duration_ms").isNumber());
        assertEquals("found", response.at("/message/result/content/0/text").asText());
    }

    @Test
    void eachConfigureWritesANewFile() throws Exception {
        SessionCapture.configure(true, tempDir);
        Path first = SessionCapture.file();
        SessionCapture.incoming(
                new McpSchema.JSONRPCNotification("2.0", "notifications/initialized", null));
        SessionCapture.configure(true, tempDir);
        Path second = SessionCapture.file();
        SessionCapture.incoming(
                new McpSchema.JSONRPCNotification("2.0", "notifications/initialized", null));

        assertNotEquals(first, second);
        assertEquals(1, lines(first).size());
        assertEquals(1, lines(second).size());
        assertEquals("notification", lines(first).getFirst().path("kind").asText());
    }

    /**
     * Real use (2026-11-21): 7 session files across caseflows and casehub held no line at all, so
     * nothing said whether the client closed stdin, killed the server, or never sent a request.
     */
    @Test
    void aSessionRecordsHowItStartedAndEnded() throws Exception {
        SessionCapture.configure(true, tempDir);
        SessionCapture.started(Map.of("version", "test", "mode", "project"));
        SessionCapture.incoming(new McpSchema.JSONRPCRequest("2.0", "tools/list", 1, Map.of()));
        SessionCapture.outgoing(new McpSchema.JSONRPCResponse("2.0", 1, Map.of(), null));
        SessionCapture.incoming(
                new McpSchema.JSONRPCRequest(
                        "2.0",
                        "tools/call",
                        2,
                        Map.of("name", "get_overview", "arguments", Map.of())));
        SessionCapture.ended("stdin_eof");
        // A shutdown hook running after EOF must not record a second end.
        SessionCapture.ended("shutdown_signal");

        List<JsonNode> lines = lines(SessionCapture.file());
        JsonNode start = lines.getFirst();
        assertEquals("session_start", start.path("kind").asText(), start.toString());
        assertEquals(ProcessHandle.current().pid(), start.path("pid").asLong());
        assertEquals("test", start.path("version").asText());
        assertEquals("project", start.path("mode").asText());
        assertTrue(start.has("parent"), start.toString());
        JsonNode end = lines.getLast();
        assertEquals(
                1,
                lines.stream()
                        .filter(line -> line.path("kind").asText().equals("session_end"))
                        .count());
        assertEquals("session_end", end.path("kind").asText(), end.toString());
        assertEquals("stdin_eof", end.path("reason").asText());
        assertEquals(2, end.path("requests").asInt(), end.toString());
        assertEquals(1, end.path("responses").asInt(), end.toString());
        assertEquals(
                "[\"tools/call get_overview\"]", end.path("unanswered").toString(), end.toString());
        assertTrue(end.path("duration_ms").asLong() >= 0);
    }

    @Test
    void anEmptySessionStillSaysHowItEnded() throws Exception {
        SessionCapture.configure(true, tempDir);
        SessionCapture.started(Map.of("version", "test"));
        SessionCapture.ended("shutdown_signal");
        List<JsonNode> lines = lines(SessionCapture.file());
        assertEquals(2, lines.size(), lines.toString());
        assertEquals("shutdown_signal", lines.getLast().path("reason").asText());
        assertEquals(0, lines.getLast().path("requests").asInt());
    }

    @Test
    void cancelledRequestIsRecorded() throws Exception {
        SessionCapture.configure(true, tempDir);
        SessionCapture.incoming(
                new McpSchema.JSONRPCRequest(
                        "2.0",
                        "tools/call",
                        3,
                        Map.of("name", "get_overview", "arguments", Map.of())));
        SessionCapture.cancelled(3);

        JsonNode cancelled = lines(SessionCapture.file()).get(1);
        assertEquals("cancelled", cancelled.path("kind").asText());
        assertEquals("3", cancelled.path("rpc_id").asText());
        assertEquals("get_overview", cancelled.path("tool").asText());
        assertTrue(cancelled.path("duration_ms").isNumber());
    }

    @Test
    void responseWithoutRequestIsStillWritten() throws Exception {
        SessionCapture.configure(true, tempDir);
        SessionCapture.outgoing(
                new McpSchema.JSONRPCResponse(
                        "2.0",
                        99,
                        null,
                        new McpSchema.JSONRPCResponse.JSONRPCError(
                                -32601, "Method not found", null)));

        JsonNode response = lines(SessionCapture.file()).getFirst();
        assertEquals("99", response.path("rpc_id").asText());
        assertTrue(response.path("is_error").asBoolean());
        assertFalse(response.has("duration_ms"));
        assertFalse(response.has("method"));
    }

    @Test
    void stringIdsPair() throws Exception {
        SessionCapture.configure(true, tempDir);
        SessionCapture.incoming(new McpSchema.JSONRPCRequest("2.0", "tools/list", "abc", Map.of()));
        SessionCapture.outgoing(
                new McpSchema.JSONRPCResponse("2.0", "abc", Map.of("tools", List.of()), null));

        JsonNode response = lines(SessionCapture.file()).get(1);
        assertEquals("abc", response.path("rpc_id").asText());
        assertEquals("tools/list", response.path("method").asText());
        assertTrue(response.path("duration_ms").isNumber());
    }

    @Test
    void writeFailureDisablesCaptureOnce() throws Exception {
        Path blocked = Files.writeString(tempDir.resolve("not-a-directory"), "x");
        PrintStream original = System.err;
        var err = new ByteArrayOutputStream();
        System.setErr(new PrintStream(err, true, StandardCharsets.UTF_8));
        try {
            SessionCapture.configure(true, blocked);
            SessionCapture.incoming(
                    new McpSchema.JSONRPCNotification("2.0", "notifications/initialized", null));
            SessionCapture.incoming(
                    new McpSchema.JSONRPCNotification("2.0", "notifications/initialized", null));
        } finally {
            System.setErr(original);
        }
        assertFalse(SessionCapture.enabled());
        String warnings = err.toString(StandardCharsets.UTF_8);
        assertEquals(
                1,
                warnings.lines().filter(line -> line.startsWith("[quill-debug]")).count(),
                warnings);
    }

    /** A getter that fails the way a native image without reflection metadata does. */
    public static final class Unserializable {
        public String getValue() {
            throw new LinkageError("missing reflection registration");
        }
    }

    @Test
    void serializationErrorDisablesCaptureWithoutFailingTheRequest() {
        PrintStream original = System.err;
        var err = new ByteArrayOutputStream();
        System.setErr(new PrintStream(err, true, StandardCharsets.UTF_8));
        try {
            SessionCapture.configure(true, tempDir);
            assertDoesNotThrow(
                    () ->
                            SessionCapture.incoming(
                                    new McpSchema.JSONRPCRequest(
                                            "2.0", "tools/call", 1, new Unserializable())));
            assertDoesNotThrow(
                    () ->
                            SessionCapture.outgoing(
                                    new McpSchema.JSONRPCResponse(
                                            "2.0", 1, new Unserializable(), null)));
        } finally {
            System.setErr(original);
        }
        assertFalse(SessionCapture.enabled());
        assertTrue(
                err.toString(StandardCharsets.UTF_8).contains("missing reflection registration"));
    }

    @Test
    void envelopeMatchesTheWireShape() throws Exception {
        var request =
                new McpSchema.JSONRPCRequest(
                        "2.0", "tools/call", "a-1", Map.of("name", "get_overview"));
        assertEquals(
                JSON.readTree(
                        "{\"jsonrpc\":\"2.0\",\"method\":\"tools/call\",\"id\":\"a-1\","
                                + "\"params\":{\"name\":\"get_overview\"}}"),
                SessionCapture.envelope(request));
        var failed =
                new McpSchema.JSONRPCResponse(
                        "2.0",
                        3,
                        null,
                        new McpSchema.JSONRPCResponse.JSONRPCError(
                                -32602, "bad", Map.of("field", "x")));
        assertEquals(
                JSON.readTree(
                        "{\"jsonrpc\":\"2.0\",\"id\":3,"
                                + "\"error\":{\"code\":-32602,\"message\":\"bad\",\"data\":{\"field\":\"x\"}}}"),
                SessionCapture.envelope(failed));
        assertEquals(
                JSON.readTree("{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}"),
                SessionCapture.envelope(
                        new McpSchema.JSONRPCNotification(
                                "2.0", "notifications/initialized", null)));
    }

    private static List<JsonNode> lines(Path file) throws Exception {
        return Files.readAllLines(file).stream()
                .map(
                        line -> {
                            try {
                                return JSON.readTree(line);
                            } catch (Exception error) {
                                throw new AssertionError(line, error);
                            }
                        })
                .toList();
    }

    /**
     * Real use (caseflows and casehub, 2026-11-26): how many answers were stale, partial or errors
     * had to be dug out of each message. A tool response's line states its own status.
     */
    @Test
    void aToolResponseLineStatesTheAnswersStatus() throws Exception {
        SessionCapture.configure(true, tempDir);
        Path file = SessionCapture.file();
        SessionCapture.incoming(
                new McpSchema.JSONRPCRequest(
                        "2.0",
                        "tools/call",
                        1,
                        Map.of("name", "get_context", "arguments", Map.of())));
        SessionCapture.outgoing(
                new McpSchema.JSONRPCResponse(
                        "2.0",
                        1,
                        McpSchema.CallToolResult.builder()
                                .structuredContent(
                                        Map.of(
                                                "status",
                                                "stale",
                                                "answer_complete",
                                                false,
                                                "truncated",
                                                true))
                                .isError(false)
                                .build(),
                        null));
        SessionCapture.incoming(
                new McpSchema.JSONRPCRequest(
                        "2.0",
                        "tools/call",
                        2,
                        Map.of("name", "get_context", "arguments", Map.of())));
        SessionCapture.outgoing(
                new McpSchema.JSONRPCResponse(
                        "2.0",
                        2,
                        McpSchema.CallToolResult.builder()
                                .addTextContent("{\"error_code\":\"project_not_indexed\"}")
                                .isError(true)
                                .build(),
                        null));

        List<JsonNode> lines = lines(file);
        JsonNode stale = lines.get(1);
        assertEquals("stale", stale.path("answer_status").asText(), stale.toString());
        assertEquals(false, stale.path("answer_complete").asBoolean(true));
        assertEquals(true, stale.path("answer_truncated").asBoolean(false));
        JsonNode failed = lines.get(3);
        assertEquals("project_not_indexed", failed.path("error_code").asText(), failed.toString());
        // A response that states none of these adds no field.
        assertFalse(failed.has("answer_status"));
    }
}

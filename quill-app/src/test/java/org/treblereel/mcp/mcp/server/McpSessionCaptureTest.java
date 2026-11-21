package org.treblereel.mcp.mcp.server;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.*;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.treblereel.mcp.diagnostics.DebugTrace;
import org.treblereel.mcp.diagnostics.SessionCapture;
import org.treblereel.mcp.mcp.project.ProjectRegistry;

class McpSessionCaptureTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    @TempDir Path tempDir;

    @AfterEach
    void disable() {
        SessionCapture.configure(false, tempDir);
        DebugTrace.configure(false, tempDir);
    }

    @Test
    void wireTrafficIsCapturedAndLinkedToTrace() throws Exception {
        SessionCapture.configure(true, tempDir);
        DebugTrace.configure(true, tempDir);
        Path capture = SessionCapture.file();
        var registry =
                new ProjectRegistry(
                        () -> {
                            try {
                                new CountDownLatch(1).await();
                            } catch (InterruptedException stopped) {
                                Thread.currentThread().interrupt();
                            }
                            throw new IllegalStateException("Preparation cancelled");
                        });
        var serverInput = new PipedInputStream(65536);
        var clientOutput = new PipedOutputStream(serverInput);
        var clientInput = new PipedInputStream(65536);
        var serverOutput = new PipedOutputStream(clientInput);
        Thread server =
                Thread.startVirtualThread(
                        () ->
                                McpStdioServer.start(
                                        registry,
                                        serverInput,
                                        serverOutput,
                                        McpToolProfile.parse("router")));
        try (var client =
                        new BufferedWriter(
                                new OutputStreamWriter(clientOutput, StandardCharsets.UTF_8));
                var responses =
                        new BufferedReader(
                                new InputStreamReader(clientInput, StandardCharsets.UTF_8));
                var reads = Executors.newVirtualThreadPerTaskExecutor()) {
            client.write(
                    "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{\"protocolVersion\":\"2025-06-18\",\"capabilities\":{},\"clientInfo\":{\"name\":\"capture-test\",\"version\":\"1\"}}}\n");
            client.flush();
            read(responses, reads);
            client.write("{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}\n");
            client.write(
                    "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/list\",\"params\":{}}\n");
            client.flush();
            read(responses, reads);
            client.write(
                    "{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"tools/call\",\"params\":{\"name\":\"search_tools\",\"arguments\":{\"query\":\"implementations\",\"limit\":1}}}\n");
            client.flush();
            assertEquals(3, read(responses, reads).path("id").asInt());
            client.close();
            server.join(Duration.ofSeconds(5));
        } finally {
            clientOutput.close();
            registry.close();
            server.interrupt();
            server.join(Duration.ofSeconds(5));
        }

        List<JsonNode> lines =
                Files.readAllLines(capture).stream().map(McpSessionCaptureTest::tree).toList();
        for (String id : List.of("1", "2", "3")) {
            assertEquals(1, count(lines, "in", "request", id), id);
            assertEquals(1, count(lines, "out", "response", id), id);
        }
        JsonNode initialize = find(lines, "in", "request", "1");
        assertEquals("capture-test", initialize.at("/message/params/clientInfo/name").asText());
        JsonNode call = find(lines, "out", "response", "3");
        assertEquals("tools/call", call.path("method").asText());
        assertEquals("search_tools", call.path("tool").asText());
        assertFalse(call.path("is_error").asBoolean(true));
        assertTrue(call.path("duration_ms").isNumber());
        assertTrue(
                lines.stream()
                        .anyMatch(
                                line ->
                                        "notifications/initialized"
                                                .equals(line.path("method").asText())));

        JsonNode invoked =
                Files.readAllLines(tempDir.resolve(".quill/debug/quill-debug.jsonl")).stream()
                        .map(McpSessionCaptureTest::tree)
                        .filter(line -> "tool_invoked".equals(line.path("event").asText()))
                        .findFirst()
                        .orElseThrow();
        assertEquals("3", invoked.path("rpc_id").asText(), invoked.toString());
    }

    @Test
    void modernProtocolTrafficIsCapturedToo() throws Exception {
        SessionCapture.configure(true, tempDir);
        DebugTrace.configure(true, tempDir);
        Path capture = SessionCapture.file();
        String meta =
                "\"_meta\":{\"io.modelcontextprotocol/protocolVersion\":\"2026-07-28\","
                        + "\"io.modelcontextprotocol/clientCapabilities\":{}}";
        var registry =
                new ProjectRegistry(
                        () -> {
                            try {
                                new CountDownLatch(1).await();
                            } catch (InterruptedException stopped) {
                                Thread.currentThread().interrupt();
                            }
                            throw new IllegalStateException("Preparation cancelled");
                        });
        var serverInput = new PipedInputStream(65536);
        var clientOutput = new PipedOutputStream(serverInput);
        var clientInput = new PipedInputStream(65536);
        var serverOutput = new PipedOutputStream(clientInput);
        Thread server =
                Thread.startVirtualThread(
                        () ->
                                McpStdioServer.start(
                                        registry,
                                        serverInput,
                                        serverOutput,
                                        McpToolProfile.parse("router")));
        try (var client =
                        new BufferedWriter(
                                new OutputStreamWriter(clientOutput, StandardCharsets.UTF_8));
                var responses =
                        new BufferedReader(
                                new InputStreamReader(clientInput, StandardCharsets.UTF_8));
                var reads = Executors.newVirtualThreadPerTaskExecutor()) {
            client.write(
                    "{\"jsonrpc\":\"2.0\",\"id\":\"d\",\"method\":\"server/discover\",\"params\":{"
                            + meta
                            + "}}\n");
            client.flush();
            read(responses, reads);
            client.write(
                    "{\"jsonrpc\":\"2.0\",\"id\":\"m3\",\"method\":\"tools/call\",\"params\":{\"name\":\"search_tools\",\"arguments\":{\"query\":\"implementations\",\"limit\":1},"
                            + meta
                            + "}}\n");
            client.flush();
            assertEquals("m3", read(responses, reads).path("id").asText());
            client.close();
            server.join(Duration.ofSeconds(5));
        } finally {
            clientOutput.close();
            registry.close();
            server.interrupt();
            server.join(Duration.ofSeconds(5));
        }

        List<JsonNode> lines =
                Files.readAllLines(capture).stream().map(McpSessionCaptureTest::tree).toList();
        for (String id : List.of("d", "m3")) {
            assertEquals(1, count(lines, "in", "request", id), id + " " + lines);
            assertEquals(1, count(lines, "out", "response", id), id + " " + lines);
        }
        assertFalse(find(lines, "out", "response", "d").path("is_error").asBoolean(true));
        JsonNode call = find(lines, "out", "response", "m3");
        assertEquals("search_tools", call.path("tool").asText(), call.toString());
        JsonNode invoked =
                Files.readAllLines(tempDir.resolve(".quill/debug/quill-debug.jsonl")).stream()
                        .map(McpSessionCaptureTest::tree)
                        .filter(line -> "tool_invoked".equals(line.path("event").asText()))
                        .findFirst()
                        .orElseThrow();
        assertEquals("m3", invoked.path("rpc_id").asText(), invoked.toString());
    }

    private static long count(List<JsonNode> lines, String direction, String kind, String id) {
        return lines.stream().filter(line -> matches(line, direction, kind, id)).count();
    }

    private static JsonNode find(List<JsonNode> lines, String direction, String kind, String id) {
        return lines.stream()
                .filter(line -> matches(line, direction, kind, id))
                .findFirst()
                .orElseThrow();
    }

    private static boolean matches(JsonNode line, String direction, String kind, String id) {
        return direction.equals(line.path("direction").asText())
                && kind.equals(line.path("kind").asText())
                && id.equals(line.path("rpc_id").asText());
    }

    private static JsonNode tree(String line) {
        try {
            return JSON.readTree(line);
        } catch (IOException error) {
            throw new UncheckedIOException(error);
        }
    }

    private JsonNode read(BufferedReader reader, ExecutorService executor) throws Exception {
        var line = executor.submit(reader::readLine);
        try {
            return JSON.readTree(line.get(5, TimeUnit.SECONDS));
        } finally {
            line.cancel(true);
        }
    }
}

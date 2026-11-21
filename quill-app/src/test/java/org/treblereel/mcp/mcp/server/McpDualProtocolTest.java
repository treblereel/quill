package org.treblereel.mcp.mcp.server;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.treblereel.mcp.mcp.project.ProjectRegistry;

/**
 * One stdio server answers both protocol eras: MCP 2026-07-28 (server/discover, per-request _meta,
 * no initialize) and 2025-11-25 (initialize). Claude Code probes with server/discover on every
 * launch; a -32601 sent it back to initialize.
 */
class McpDualProtocolTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private final AtomicReference<Throwable> failure = new AtomicReference<>();
    private static final String META =
            "\"_meta\":{\"io.modelcontextprotocol/protocolVersion\":\"2026-07-28\","
                    + "\"io.modelcontextprotocol/clientCapabilities\":{\"roots\":{\"listChanged\":true}},"
                    + "\"io.modelcontextprotocol/clientInfo\":{\"name\":\"dual-test\",\"version\":\"1\"}}";

    @Test
    void bothProtocolsAreServedOnOneStream() throws Exception {
        var entered = new CountDownLatch(1);
        var registry =
                new ProjectRegistry(
                        () -> {
                            entered.countDown();
                            try {
                                new CountDownLatch(1).await();
                            } catch (InterruptedException stopped) {
                                Thread.currentThread().interrupt();
                                throw new IllegalStateException("Preparation cancelled", stopped);
                            }
                            throw new AssertionError();
                        });
        var serverInput = new PipedInputStream(1 << 20);
        var clientOutput = new PipedOutputStream(serverInput);
        var clientInput = new PipedInputStream(1 << 20);
        var serverOutput = new PipedOutputStream(clientInput);
        Thread server =
                Thread.startVirtualThread(
                        () -> {
                            try {
                                McpStdioServer.start(
                                        registry,
                                        serverInput,
                                        serverOutput,
                                        McpToolProfile.parse("router"));
                            } catch (Throwable error) {
                                failure.set(error);
                            }
                        });
        try (var client =
                        new BufferedWriter(
                                new OutputStreamWriter(clientOutput, StandardCharsets.UTF_8));
                var responses =
                        new BufferedReader(
                                new InputStreamReader(clientInput, StandardCharsets.UTF_8));
                var reads = Executors.newVirtualThreadPerTaskExecutor()) {
            assertTrue(entered.await(5, TimeUnit.SECONDS));

            send(
                    client,
                    "{\"jsonrpc\":\"2.0\",\"id\":\"d\",\"method\":\"server/discover\",\"params\":{"
                            + META
                            + "}}");
            JsonNode discover = read(responses, reads);
            assertEquals("d", discover.path("id").asText(), discover.toString());
            JsonNode result = discover.path("result");
            assertEquals(
                    "[\"2026-07-28\"]",
                    result.path("supportedVersions").toString(),
                    discover.toString());
            assertTrue(result.path("capabilities").has("tools"), discover.toString());
            assertEquals(
                    "quill",
                    result.path("_meta")
                            .path("io.modelcontextprotocol/serverInfo")
                            .path("name")
                            .asText(),
                    discover.toString());
            assertTrue(result.path("instructions").asText().contains("Quill"), discover.toString());

            send(
                    client,
                    "{\"jsonrpc\":\"2.0\",\"id\":\"l\",\"method\":\"tools/list\",\"params\":{"
                            + META
                            + "}}");
            JsonNode list = read(responses, reads);
            boolean listed = false;
            for (JsonNode tool : list.path("result").path("tools"))
                listed |= tool.path("name").asText().equals("search_tools");
            assertTrue(listed, list.toString());

            send(
                    client,
                    "{\"jsonrpc\":\"2.0\",\"id\":\"c\",\"method\":\"tools/call\",\"params\":{\"name\":\"search_tools\","
                            + "\"arguments\":{\"query\":\"get_overview\",\"limit\":1},"
                            + META
                            + "}}");
            JsonNode call = read(responses, reads);
            assertEquals(
                    "complete", call.path("result").path("resultType").asText(), call.toString());
            assertFalse(call.path("result").path("isError").asBoolean(), call.toString());
            assertTrue(call.path("result").path("structuredContent").isObject(), call.toString());
            // The SDK fills empty content with the serialized structuredContent; the legacy side
            // sends an empty text block, so the payload must not reach the model twice.
            assertEquals(
                    "[{\"type\":\"text\",\"text\":\"\"}]",
                    call.path("result").path("content").toString(),
                    call.toString());

            // A legacy client on the same server still gets the 2025-11-25 handshake.
            send(
                    client,
                    "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{\"protocolVersion\":\"2025-11-25\",\"capabilities\":{},\"clientInfo\":{\"name\":\"legacy\",\"version\":\"1\"}}}");
            JsonNode initialized = read(responses, reads);
            assertEquals(
                    "quill",
                    initialized.path("result").path("serverInfo").path("name").asText(),
                    initialized.toString());
            send(client, "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}");

            // A modern call waiting for preparation is cancelled by its own id.
            send(
                    client,
                    "{\"jsonrpc\":\"2.0\",\"id\":42,\"method\":\"tools/call\",\"params\":{\"name\":\"get_overview\","
                            + "\"arguments\":{},"
                            + META
                            + "}}");
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
            while (registry.waitingRequests() == 0 && System.nanoTime() < deadline)
                Thread.sleep(10);
            assertEquals(1, registry.waitingRequests(), "The modern call waits for preparation");
            send(
                    client,
                    "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/cancelled\",\"params\":{\"requestId\":42}}");
            deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
            while (registry.waitingRequests() != 0 && System.nanoTime() < deadline)
                Thread.sleep(10);
            assertEquals(0, registry.waitingRequests(), "Cancellation reaches the modern call");

            // Interleaved traffic from both eras: every line on stdout is whole and every id
            // answered.
            var collected =
                    reads.submit(
                            () -> {
                                Map<String, JsonNode> byId = new HashMap<>();
                                for (int i = 0; i < 100; i++) {
                                    JsonNode line = JSON.readTree(responses.readLine());
                                    byId.put(line.path("id").asText(), line);
                                }
                                return byId;
                            });
            for (int i = 0; i < 100; i++) {
                String id = (i % 2 == 0 ? "m" : "") + (100 + i);
                String params =
                        "{\"name\":\"search_tools\",\"arguments\":{\"query\":\"overview\",\"limit\":3}"
                                + (i % 2 == 0 ? "," + META : "")
                                + "}";
                send(
                        client,
                        "{\"jsonrpc\":\"2.0\",\"id\":"
                                + (i % 2 == 0 ? "\"" + id + "\"" : id)
                                + ",\"method\":\"tools/call\",\"params\":"
                                + params
                                + "}");
            }
            Map<String, JsonNode> answered = collected.get(20, TimeUnit.SECONDS);
            assertEquals(100, answered.size());
            assertEquals(
                    "complete", answered.get("m100").path("result").path("resultType").asText());
            assertTrue(answered.get("101").path("result").has("structuredContent"));
            assertFalse(
                    answered.get("101").path("result").has("resultType"),
                    "Legacy results keep their shape");

            client.close();
            server.join(Duration.ofSeconds(10));
            assertFalse(server.isAlive(), "EOF stops both servers");
            assertNull(failure.get(), () -> String.valueOf(failure.get()));
        } finally {
            clientOutput.close();
            registry.close();
            server.interrupt();
            server.join(Duration.ofSeconds(5));
        }
    }

    private static void send(BufferedWriter client, String line) throws IOException {
        client.write(line);
        client.write('\n');
        client.flush();
    }

    private JsonNode read(BufferedReader reader, ExecutorService executor) throws Exception {
        var line = executor.submit(reader::readLine);
        try {
            return JSON.readTree(line.get(5, TimeUnit.SECONDS));
        } catch (TimeoutException silent) {
            throw new AssertionError(
                    "No response; server failure: " + failure.get(), failure.get());
        } finally {
            line.cancel(true);
        }
    }
}

package org.treblereel.mcp.diagnostics;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.modelcontextprotocol.spec.McpSchema;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.treblereel.mcp.core.Json;

/** Local, content-free measurements of MCP tool usage for UX evaluation. */
public final class UxTelemetry {

    private static final ObjectMapper JSON = Json.MAPPER;
    private static final Object WRITE_LOCK = new Object();
    private static final long MAX_LOG_BYTES = 5L * 1024 * 1024;
    private static volatile Path logFile;
    private static volatile String sessionId;
    private static volatile String toolProfile;

    private UxTelemetry() {}

    public static void configure(boolean enabled, Path root, String profile) {
        logFile = enabled
                ? root.toAbsolutePath().normalize().resolve(".quill/telemetry/mcp-tools.jsonl")
                : null;
        sessionId = enabled ? UUID.randomUUID().toString() : null;
        toolProfile = profile;
    }

    public static boolean enabled() {
        return logFile != null;
    }

    public static Path logFile() {
        return logFile;
    }

    public static void record(String tool, long durationMillis,
            McpSchema.CallToolResult result) {
        record(tool, null, durationMillis, result);
    }

    public static void record(String tool, String routedTool, long durationMillis,
            McpSchema.CallToolResult result) {
        record(tool, routedTool, durationMillis, result, null, null);
    }

    /**
     * @param client "name/version" from MCP initialize, when known
     * @param model  the model reported by the client for this call, when the client sends one
     */
    public static void record(String tool, String routedTool, long durationMillis,
            McpSchema.CallToolResult result, String client, String model) {
        record(tool, routedTool, durationMillis, result, client, model, 0);
    }

    /** @param waitMillis how long the call waited for project readiness before it ran */
    public static void record(String tool, String routedTool, long durationMillis,
            McpSchema.CallToolResult result, String client, String model, long waitMillis) {
        record(tool, routedTool, durationMillis, result, client, model, waitMillis, "none");
    }

    /**
     * @param pathOrigin where the call's path arguments lie: {@code main}, {@code worktree},
     *     {@code outside} or {@code none}
     */
    public static void record(String tool, String routedTool, long durationMillis,
            McpSchema.CallToolResult result, String client, String model, long waitMillis,
            String pathOrigin) {
        Path destination = logFile;
        if (destination == null) return;

        JsonNode payload = payload(result);
        ObjectNode event = JSON.createObjectNode();
        event.put("schema_version", 1);
        event.put("timestamp", Instant.now().toString());
        event.put("session_id", sessionId);
        event.put("tool_profile", toolProfile);
        event.put("tool", tool);
        if (routedTool != null && !routedTool.isBlank()) event.put("routed_tool", routedTool);
        if (client != null) event.put("client", client);
        if (model != null) event.put("model", model);
        event.put("duration_ms", Math.max(0, durationMillis));
        // Readiness: how long the call waited before it ran, and what it reported.
        long waited = Math.max(0, Math.min(waitMillis, durationMillis));
        event.put("wait_ms", waited);
        event.put("run_ms", Math.max(0, durationMillis - waited));
        event.put("response_bytes", responseBytes(result));
        event.put("status", Boolean.TRUE.equals(result.isError()) ? "error" : "ok");
        copyText(payload, event, "error_code");
        copyText(payload.path("_meta"), event, "answer_confidence");
        copyTrue(payload, event, "truncated");
        copyTrue(payload, event, "has_more");
        copyTrue(payload.path("_meta"), event, "stale_warning");
        var readiness = new java.util.TreeSet<String>();
        readiness(payload, readiness);
        if (!readiness.isEmpty()) event.set("readiness", JSON.valueToTree(readiness));
        event.put("path_origin", pathOrigin);
        JsonNode answered = payload.path("_meta");
        if (answered.path("caller_differs").path("count").isInt())
            event.put("caller_differs", answered.path("caller_differs").path("count").asInt());
        if (answered.path("source_overlay").isObject()) {
            event.put("overlay_classes", answered.path("source_overlay").path("classes").asInt());
            event.put("overlay_fallback", answered.path("source_overlay").path("fallback").asInt());
        }
        JsonNode meta = firstMeta(payload);
        if (meta != null) {
            copyText(meta, event, "freshness_basis");
            copyTrue(meta, event, "commit_stale");
            copyTrue(meta, event, "structure_stale");
            if (meta.path("stale_reasons").isArray() && !meta.path("stale_reasons").isEmpty())
                event.set("stale_reasons", meta.path("stale_reasons").deepCopy());
            try {
                if (meta.path("indexed_at").isTextual())
                    event.put("index_age_s", java.time.Duration.between(
                            Instant.parse(meta.path("indexed_at").asText()), Instant.now())
                            .toSeconds());
            } catch (RuntimeException unparsable) {
                QuillLog.swallowed(unparsable);
            }
        }

        synchronized (WRITE_LOCK) {
            try {
                Files.createDirectories(destination.getParent());
                rotate(destination);
                Files.writeString(destination, event + System.lineSeparator(),
                        StandardCharsets.UTF_8, StandardOpenOption.CREATE,
                        StandardOpenOption.APPEND);
            } catch (IOException ignored) {
                // UX telemetry is best effort and must never disturb the MCP client.
            }
        }
    }

    /** Readiness states an answer reports, at any depth: for one project or for several. */
    private static final java.util.Set<String> READINESS = java.util.Set.of(
            "build_required", "refresh_pending", "index_unavailable", "index_refresh_failed",
            "unsupported_project", "action_required");

    private static void readiness(JsonNode node, java.util.Set<String> found) {
        if (node == null || !node.isContainerNode()) return;
        for (String field : List.of("status", "code")) {
            String value = node.path(field).asText("");
            if (READINESS.contains(value)) found.add(value);
        }
        String error = node.path("error_code").asText("");
        if (error.equals("INDEX_REFRESH_TIMEOUT") || error.equals("REFRESH_PENDING"))
            found.add(error.toLowerCase(java.util.Locale.ROOT));
        for (JsonNode child : node) readiness(child, found);
    }

    /** The answer's freshness envelope: its own, or the first project's in a workspace answer. */
    private static JsonNode firstMeta(JsonNode node) {
        if (node == null || !node.isContainerNode()) return null;
        if (node.path("_meta").isObject() && node.path("_meta").has("indexed_at"))
            return node.path("_meta");
        for (JsonNode child : node) {
            JsonNode found = firstMeta(child);
            if (found != null) return found;
        }
        return null;
    }

    private static JsonNode payload(McpSchema.CallToolResult result) {
        Object structured = result.structuredContent();
        if (structured != null) return JSON.valueToTree(structured);
        List<McpSchema.Content> content = result.content();
        if (content != null && !content.isEmpty()
                && content.getFirst() instanceof McpSchema.TextContent text) {
            try {
                return JSON.readTree(text.text());
            } catch (Exception ignored) {
                QuillLog.swallowed(ignored);
                return JSON.createObjectNode();
            }
        }
        return JSON.createObjectNode();
    }

    private static long responseBytes(McpSchema.CallToolResult result) {
        try {
            if (result.structuredContent() != null) {
                return JSON.writeValueAsBytes(result.structuredContent()).length;
            }
            long bytes = 0;
            if (result.content() != null) {
                for (McpSchema.Content content : result.content()) {
                    if (content instanceof McpSchema.TextContent text) {
                        bytes += text.text().getBytes(StandardCharsets.UTF_8).length;
                    }
                }
            }
            return bytes;
        } catch (Exception ignored) {
            QuillLog.swallowed(ignored);
            return 0;
        }
    }

    private static void copyText(JsonNode source, ObjectNode destination, String field) {
        JsonNode value = source.path(field);
        if (value.isTextual() && !value.asText().isBlank()) {
            destination.put(field, value.asText());
        }
    }

    private static void copyTrue(JsonNode source, ObjectNode destination, String field) {
        if (source.path(field).asBoolean(false)) destination.put(field, true);
    }

    private static void rotate(Path destination) throws IOException {
        if (!Files.isRegularFile(destination) || Files.size(destination) < MAX_LOG_BYTES) return;
        Files.move(destination, destination.resolveSibling(destination.getFileName() + ".1"),
                StandardCopyOption.REPLACE_EXISTING);
    }
}

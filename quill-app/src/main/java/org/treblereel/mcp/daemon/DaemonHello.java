package org.treblereel.mcp.daemon;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.Optional;

/**
 * The first line a proxy sends on a daemon connection: the access token, and what this one session
 * asked for (tool profile, debug capture). A probe only asks whether a daemon answers here.
 */
public record DaemonHello(
        String token,
        String tools,
        boolean debug,
        String debugRoot,
        boolean telemetry,
        long clientPid,
        String version,
        boolean probe) {

    private static final ObjectMapper JSON = new ObjectMapper();

    static final String OK = "{\"ok\":true}";

    public static DaemonHello probe(String token, String version) {
        return new DaemonHello(token, null, false, null, false, 0, version, true);
    }

    public DaemonHello withToken(String value) {
        return new DaemonHello(
                value, tools, debug, debugRoot, telemetry, clientPid, version, probe);
    }

    public String toLine() {
        var node = JSON.createObjectNode();
        node.put("quill_daemon_hello", 1);
        node.put("token", token);
        if (tools != null) node.put("tools", tools);
        node.put("debug", debug);
        if (debugRoot != null) node.put("debug_root", debugRoot);
        node.put("telemetry", telemetry);
        node.put("client_pid", clientPid);
        if (version != null) node.put("version", version);
        node.put("probe", probe);
        return node.toString();
    }

    public static Optional<DaemonHello> parse(String line) {
        try {
            JsonNode node = JSON.readTree(line);
            if (node == null || node.path("quill_daemon_hello").asInt() != 1)
                return Optional.empty();
            String token = node.path("token").asText("");
            if (token.isEmpty()) return Optional.empty();
            return Optional.of(
                    new DaemonHello(
                            token,
                            node.hasNonNull("tools") ? node.get("tools").asText() : null,
                            node.path("debug").asBoolean(false),
                            node.hasNonNull("debug_root") ? node.get("debug_root").asText() : null,
                            node.path("telemetry").asBoolean(false),
                            node.path("client_pid").asLong(0),
                            node.hasNonNull("version") ? node.get("version").asText() : null,
                            node.path("probe").asBoolean(false)));
        } catch (java.io.IOException | RuntimeException malformed) {
            return Optional.empty();
        }
    }

    /** The daemon's refusal line; a proxy that reads it serves its session standalone. */
    static String refusal(String reason) {
        return JSON.createObjectNode().put("ok", false).put("reason", reason).toString();
    }
}

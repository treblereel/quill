package org.treblereel.mcp.diagnostics;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.modelcontextprotocol.spec.McpSchema;
import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.treblereel.mcp.core.Json;

/**
 * Records every MCP JSON-RPC message of one server process, in both directions, to its own {@code
 * .quill/debug/sessions/<time>-<pid>.jsonl} file when debug is on. A response line repeats the
 * method and tool of its request (paired by rpc id) so each line can be read on its own, and so the
 * file can be joined with an agent's transcript. Files are never rotated or deleted.
 */
public final class SessionCapture {

    /** Reactor context key under which the transport passes a {@code tools/call} rpc id. */
    public static final String RPC_ID = "quill.rpc_id";

    private static final ObjectMapper JSON = Json.MAPPER;
    private static final DateTimeFormatter STAMP =
            DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmssSSS'Z'").withZone(ZoneOffset.UTC);
    private static final Object LOCK = new Object();

    private static Sink sink;

    private SessionCapture() {}

    public static void configure(boolean enabled, Path root) {
        synchronized (LOCK) {
            if (sink != null) sink.close();
            sink = enabled ? open(root) : null;
        }
    }

    private static Sink open(Path root) {
        Path directory = root.toAbsolutePath().normalize().resolve(".quill/debug/sessions");
        String base = STAMP.format(Instant.now()) + "-" + ProcessHandle.current().pid();
        try {
            return Sink.open(directory, base);
        } catch (IOException | RuntimeException error) {
            warn(directory.resolve(base + ".jsonl"), error);
            return null;
        }
    }

    /**
     * The capture of one MCP session. A stdio server has one per process (the static methods); the
     * shared daemon has one per connection, each with its own file.
     */
    public static class Session implements AutoCloseable {
        private final Sink sink;

        private Session(Sink sink) {
            this.sink = sink;
        }

        /** Capturing under {@code root} when {@code enabled}; otherwise every call is a no-op. */
        public static Session open(boolean enabled, Path root) {
            return new Session(enabled && root != null ? SessionCapture.open(root) : null);
        }

        /** This process's own capture, as configured by {@link SessionCapture#configure}. */
        public static Session process() {
            return new Session(null) {
                @Override
                Sink sink() {
                    return current();
                }
            };
        }

        Sink sink() {
            return sink == null || sink.dead ? null : sink;
        }

        public Path file() {
            Sink current = sink();
            return current == null ? null : current.file;
        }

        public void started(Map<String, ?> details) {
            SessionCapture.started(sink(), details);
        }

        public void ended(String reason) {
            SessionCapture.ended(sink(), reason);
        }

        public void incoming(McpSchema.JSONRPCMessage message) {
            SessionCapture.incoming(sink(), message);
        }

        public void outgoing(McpSchema.JSONRPCMessage message) {
            SessionCapture.outgoing(sink(), message);
        }

        public void cancelled(Object rpcId) {
            SessionCapture.cancelled(sink(), rpcId);
        }

        /** Closes this session's own file; the process capture is left to its owner. */
        @Override
        public void close() {
            if (sink != null) sink.close();
        }
    }

    public static boolean enabled() {
        synchronized (LOCK) {
            return sink != null;
        }
    }

    /** The capture file of this process; {@code null} when capture is off. */
    public static Path file() {
        synchronized (LOCK) {
            return sink == null ? null : sink.file;
        }
    }

    /**
     * The first line of a session: which build, process and client started it. With {@link #ended}
     * it explains a session that holds no request at all.
     */
    public static void started(Map<String, ?> details) {
        started(current(), details);
    }

    private static void started(Sink current, Map<String, ?> details) {
        if (current == null) return;
        guard(
                current,
                () -> {
                    ObjectNode line = JSON.createObjectNode();
                    line.put("direction", "local");
                    line.put("kind", "session_start");
                    line.put("pid", ProcessHandle.current().pid());
                    line.put(
                            "parent",
                            ProcessHandle.current()
                                    .parent()
                                    .flatMap(parent -> parent.info().command())
                                    .map(command -> Path.of(command).getFileName().toString())
                                    .orElse("unknown"));
                    details.forEach((key, value) -> line.set(key, JSON.valueToTree(value)));
                    current.write(line, null);
                });
    }

    /**
     * The last line of a session, written once: why it ended ({@code stdin_eof} when the client
     * closed its pipe, {@code shutdown_signal} when it was terminated), how long it ran and what it
     * was still answering.
     */
    public static void ended(String reason) {
        ended(current(), reason);
    }

    private static void ended(Sink current, String reason) {
        if (current == null || !current.end()) return;
        guard(
                current,
                () -> {
                    ObjectNode line = JSON.createObjectNode();
                    line.put("direction", "local");
                    line.put("kind", "session_end");
                    line.put("reason", reason);
                    line.put("duration_ms", (System.nanoTime() - current.openedAt) / 1_000_000L);
                    line.put("requests", current.requests.get());
                    line.put("responses", current.responses.get());
                    var unanswered = line.putArray("unanswered");
                    current.pending.values().stream()
                            .map(
                                    call ->
                                            call.tool() == null
                                                    ? call.method()
                                                    : call.method() + " " + call.tool())
                            .sorted()
                            .limit(10)
                            .forEach(unanswered::add);
                    current.write(line, null);
                });
    }

    public static void incoming(McpSchema.JSONRPCMessage message) {
        incoming(current(), message);
    }

    private static void incoming(Sink current, McpSchema.JSONRPCMessage message) {
        if (current == null) return;
        guard(current, () -> recordIncoming(current, message));
    }

    private static void recordIncoming(Sink current, McpSchema.JSONRPCMessage message) {
        ObjectNode line = JSON.createObjectNode();
        line.put("direction", "in");
        switch (message) {
            case McpSchema.JSONRPCRequest request -> {
                line.put("kind", "request");
                putId(line, request.id());
                current.requests.incrementAndGet();
                Call call = Call.of(request);
                current.pending.put(key(request.id()), call);
                call.describe(line);
            }
            case McpSchema.JSONRPCNotification notification -> {
                line.put("kind", "notification");
                line.put("method", notification.method());
            }
            case McpSchema.JSONRPCResponse response -> {
                line.put("kind", "response");
                putId(line, response.id());
            }
            default -> line.put("kind", "unknown");
        }
        current.write(line, message);
    }

    public static void outgoing(McpSchema.JSONRPCMessage message) {
        outgoing(current(), message);
    }

    private static void outgoing(Sink current, McpSchema.JSONRPCMessage message) {
        if (current == null) return;
        guard(current, () -> recordOutgoing(current, message));
    }

    private static void recordOutgoing(Sink current, McpSchema.JSONRPCMessage message) {
        ObjectNode line = JSON.createObjectNode();
        line.put("direction", "out");
        switch (message) {
            case McpSchema.JSONRPCResponse response -> {
                line.put("kind", "response");
                putId(line, response.id());
                current.responses.incrementAndGet();
                Call call =
                        response.id() == null ? null : current.pending.remove(key(response.id()));
                if (call != null) call.finish(line);
                JsonNode result = JSON.valueToTree(response.result());
                line.put(
                        "is_error",
                        response.error() != null || result.path("isError").asBoolean(false));
                if (call != null && call.tool != null) answerStatus(line, result);
            }
            case McpSchema.JSONRPCRequest request -> {
                line.put("kind", "request");
                putId(line, request.id());
                line.put("method", request.method());
            }
            case McpSchema.JSONRPCNotification notification -> {
                line.put("kind", "notification");
                line.put("method", notification.method());
            }
            default -> line.put("kind", "unknown");
        }
        current.write(line, message);
    }

    /**
     * What a tool's answer says of itself, on its line: counting stale, partial or failed answers
     * needs no parsing of the messages.
     */
    private static void answerStatus(ObjectNode line, JsonNode result) {
        JsonNode answer = result.path("structuredContent");
        if (!answer.isObject()) {
            String text = result.path("content").path(0).path("text").asText("");
            if (!text.startsWith("{")) return;
            try {
                answer = JSON.readTree(text);
            } catch (Exception notJson) {
                return;
            }
        }
        if (answer.path("status").isTextual())
            line.put("answer_status", answer.path("status").asText());
        if (answer.path("answer_complete").isBoolean())
            line.put("answer_complete", answer.path("answer_complete").asBoolean());
        for (String field : List.of("truncated", "context_truncated"))
            if (answer.path(field).asBoolean(false)) line.put("answer_truncated", true);
        if (answer.path("error_code").isTextual())
            line.put("error_code", answer.path("error_code").asText());
    }

    /** Records that the client cancelled a request; the SDK sends no response for it. */
    public static void cancelled(Object rpcId) {
        cancelled(current(), rpcId);
    }

    private static void cancelled(Sink current, Object rpcId) {
        if (current == null || rpcId == null) return;
        guard(current, () -> recordCancelled(current, rpcId));
    }

    private static void recordCancelled(Sink current, Object rpcId) {
        ObjectNode line = JSON.createObjectNode();
        line.put("direction", "in");
        line.put("kind", "cancelled");
        putId(line, rpcId);
        Call call = current.pending.remove(key(rpcId));
        if (call != null) call.finish(line);
        current.write(line, null);
    }

    /**
     * Capture is diagnostics only: whatever it throws, including a native-image
     * MissingReflectionRegistrationError, turns capture off instead of failing the request.
     */
    private static void guard(Sink current, Runnable action) {
        try {
            action.run();
        } catch (VirtualMachineError fatal) {
            throw fatal;
        } catch (Throwable error) {
            warn(current.file, error);
            disable(current);
        }
    }

    /**
     * The JSON-RPC envelope built from record accessors. Jackson bean serialization of the SDK's
     * message records needs reflection metadata the native image only has for types the transport
     * itself writes; requests and notifications are only ever read.
     */
    static ObjectNode envelope(McpSchema.JSONRPCMessage message) {
        ObjectNode tree = JSON.createObjectNode();
        tree.put("jsonrpc", message.jsonrpc());
        switch (message) {
            case McpSchema.JSONRPCRequest request -> {
                tree.put("method", request.method());
                if (request.id() != null) tree.set("id", JSON.valueToTree(request.id()));
                if (request.params() != null)
                    tree.set("params", JSON.valueToTree(request.params()));
            }
            case McpSchema.JSONRPCNotification notification -> {
                tree.put("method", notification.method());
                if (notification.params() != null) {
                    tree.set("params", JSON.valueToTree(notification.params()));
                }
            }
            case McpSchema.JSONRPCResponse response -> {
                if (response.id() != null) tree.set("id", JSON.valueToTree(response.id()));
                if (response.result() != null)
                    tree.set("result", JSON.valueToTree(response.result()));
                if (response.error() != null) {
                    McpSchema.JSONRPCResponse.JSONRPCError error = response.error();
                    ObjectNode node = tree.putObject("error");
                    node.put("code", error.code());
                    node.put("message", error.message());
                    if (error.data() != null) node.set("data", JSON.valueToTree(error.data()));
                }
            }
            default -> {}
        }
        return tree;
    }

    private static Sink current() {
        synchronized (LOCK) {
            return sink;
        }
    }

    private static void disable(Sink failed) {
        synchronized (LOCK) {
            if (sink == failed) sink = null;
        }
        failed.dead = true;
        failed.close();
    }

    private static void warn(Path file, Throwable error) {
        String value = error.getMessage();
        System.err.println(
                "[quill-debug] session capture disabled, could not write "
                        + file
                        + ": "
                        + (value == null || value.isBlank()
                                ? error.getClass().getSimpleName()
                                : value));
    }

    private static String key(Object id) {
        return String.valueOf(id);
    }

    private static void putId(ObjectNode line, Object id) {
        if (id != null) line.put("rpc_id", key(id));
    }

    private record Call(String method, String tool, String innerTool, long started) {
        static Call of(McpSchema.JSONRPCRequest request) {
            String tool = null;
            String inner = null;
            if (request.params() instanceof Map<?, ?> params
                    && params.get("name") instanceof String name) {
                tool = name;
                if (params.get("arguments") instanceof Map<?, ?> arguments
                        && arguments.get("name") instanceof String routed
                        && "execute_tool".equals(name)) inner = routed;
            }
            return new Call(request.method(), tool, inner, System.nanoTime());
        }

        void describe(ObjectNode line) {
            line.put("method", method);
            if (tool != null) line.put("tool", tool);
            if (innerTool != null) line.put("inner_tool", innerTool);
        }

        void finish(ObjectNode line) {
            describe(line);
            line.put("duration_ms", (System.nanoTime() - started) / 1_000_000L);
        }
    }

    private static final class Sink {
        private final Path file;
        private final String session;
        private final BufferedWriter writer;
        private final Map<String, Call> pending = new ConcurrentHashMap<>();
        private final long openedAt = System.nanoTime();
        private final java.util.concurrent.atomic.AtomicLong requests =
                new java.util.concurrent.atomic.AtomicLong();
        private final java.util.concurrent.atomic.AtomicLong responses =
                new java.util.concurrent.atomic.AtomicLong();
        private final java.util.concurrent.atomic.AtomicBoolean ended =
                new java.util.concurrent.atomic.AtomicBoolean();
        private long seq;
        private boolean closed;

        /** Set when a write failed: its session stops capturing. */
        private volatile boolean dead;

        /** True for the first caller only: a session ends once. */
        boolean end() {
            return ended.compareAndSet(false, true);
        }

        private Sink(Path file, String session, BufferedWriter writer) {
            this.file = file;
            this.session = session;
            this.writer = writer;
        }

        /** Creates a file no earlier process wrote: same-millisecond starts get a suffix. */
        static Sink open(Path directory, String base) throws IOException {
            Files.createDirectories(directory);
            for (int attempt = 0; ; attempt++) {
                String stem = attempt == 0 ? base : base + "-" + attempt;
                Path candidate = directory.resolve(stem + ".jsonl");
                try {
                    return new Sink(
                            candidate,
                            stem,
                            Files.newBufferedWriter(
                                    candidate,
                                    StandardCharsets.UTF_8,
                                    StandardOpenOption.CREATE_NEW,
                                    StandardOpenOption.WRITE));
                } catch (FileAlreadyExistsException taken) {
                    if (attempt >= 1000) throw taken;
                }
            }
        }

        void write(ObjectNode line, McpSchema.JSONRPCMessage message) {
            Throwable failure = null;
            synchronized (this) {
                if (closed) return;
                try {
                    ObjectNode ordered = JSON.createObjectNode();
                    ordered.put("ts", Instant.now().toString());
                    ordered.put("session", session);
                    ordered.put("seq", ++seq);
                    ordered.setAll(line);
                    if (message != null) {
                        JsonNode tree = envelope(message);
                        ordered.put("chars", JSON.writeValueAsString(tree).length());
                        ordered.set("message", tree);
                    }
                    writer.write(JSON.writeValueAsString(ordered));
                    writer.newLine();
                    writer.flush();
                } catch (VirtualMachineError fatal) {
                    throw fatal;
                } catch (Throwable error) {
                    failure = error;
                }
            }
            // Outside this monitor: disable takes the class lock, which configure holds while
            // closing a sink.
            if (failure != null) {
                warn(file, failure);
                disable(this);
            }
        }

        void close() {
            synchronized (this) {
                if (closed) return;
                closed = true;
                try {
                    writer.close();
                } catch (IOException ignored) {
                    // Best effort: every line is already flushed.
                }
            }
        }
    }
}

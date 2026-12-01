package org.treblereel.mcp.command;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.*;
import java.nio.channels.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.concurrent.Callable;
import org.treblereel.mcp.db.QuillDatabase;
import org.treblereel.mcp.index.ProjectIndexStore;
import org.treblereel.mcp.mcp.prefetch.PrefetchContext;
import picocli.CommandLine.*;

/**
 * Read an existing index only. This hook never initializes MCP, runs builds or calls a provider.
 */
@Command(
        name = "prefetch",
        mixinStandardHelpOptions = true,
        description =
                "Read bounded indexed facts for literal symbols or HTTP operations from a client hook")
public final class PrefetchCommand implements Callable<Integer> {
    private static final ObjectMapper JSON =
            new ObjectMapper()
                    .enable(
                            com.fasterxml.jackson.core.JsonParser.Feature
                                    .STRICT_DUPLICATE_DETECTION);

    @ArgGroup(exclusive = true, multiplicity = "1")
    Scope scope;

    static final class Scope {
        @Option(names = "--project")
        Path project;

        /** A workspace root: facts from the projects whose indexes hold the named classes. */
        @Option(names = "--workspace")
        Path workspace;
    }

    Path root;

    @Override
    public Integer call() {
        root = scope.workspace != null ? scope.workspace : scope.project;
        var run = org.treblereel.mcp.diagnostics.PrefetchLog.Run.begin(root);
        ObjectNode record = run.record();
        record.put("version", org.treblereel.mcp.QuillTopCommand.version());
        // A client that gives up on the hook terminates it: the line then says how far it got.
        Thread terminated = new Thread(run::terminated, "quill-prefetch-terminated");
        try {
            Runtime.getRuntime().addShutdownHook(terminated);
        } catch (RuntimeException shuttingDown) {
            terminated = null;
        }
        try {
            run(record);
        } catch (Exception unavailable) {
            record.put("outcome", "error: " + unavailable.getClass().getSimpleName());
            System.err.println("[quill] Prefetch unavailable; use MCP for current evidence.");
        } finally {
            run.root(root);
            run.finish();
            try {
                if (terminated != null) Runtime.getRuntime().removeShutdownHook(terminated);
            } catch (RuntimeException shuttingDown) {
                // Already terminating: the hook has run or is running.
            }
        }
        return 0;
    }

    /** Each way out names itself in {@code record}, for the debug capture. */
    private void run(ObjectNode record) throws Exception {
        {
            byte[] input = System.in.readNBytes(1_000_001);
            if (input.length > 1_000_000) {
                skip(record, "input_too_large");
                return;
            }
            JsonNode hook = JSON.readTree(input);
            String event = hook.path("hook_event_name").asText();
            record.put("event", event);
            record.put("prompt_chars", hook.path("prompt").asText("").length());
            if (!event.equals("SessionStart") && !event.equals("UserPromptSubmit")) {
                skip(record, "other_event");
                return;
            }
            root = root.toRealPath();
            if (hook.hasNonNull("cwd")
                    && !Path.of(hook.path("cwd").asText()).toRealPath().startsWith(root)) {
                skip(record, "outside_project");
                return;
            }
            String session = hook.path("session_id").asText();
            if (session.isBlank() || session.length() > 512) {
                skip(record, "no_session");
                return;
            }
            record.put("session", session);
            record.put("stage", "lock");
            Path directory = root.resolve(".quill/prefetch");
            if (Files.isSymbolicLink(root.resolve(".quill")) || Files.isSymbolicLink(directory)) {
                skip(record, "unsafe_path");
                return;
            }
            Files.createDirectories(directory);
            Path state = directory.resolve(digest(session) + ".json"),
                    lock = directory.resolve(digest(session) + ".lock");
            if (!directory.toRealPath().startsWith(root)
                    || Files.isSymbolicLink(state)
                    || Files.isSymbolicLink(lock)) {
                skip(record, "unsafe_path");
                return;
            }
            try (var channel =
                            FileChannel.open(
                                    lock, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                    var guard = channel.tryLock()) {
                if (guard == null) {
                    skip(record, "busy");
                    return;
                }
                if (event.equals("SessionStart")) {
                    Files.deleteIfExists(state);
                    skip(record, "session_reset");
                    return;
                }
                Path index =
                        scope.workspace != null
                                ? null
                                : ProjectIndexStore.findBestAvailableDb(root);
                if (scope.workspace == null && index == null) {
                    // After an upgrade, until the server rebuilds the index: expected, not a fault.
                    skip(record, otherSchemaIndex() ? "index_outdated" : "no_index");
                    return;
                }
                ObjectNode delivered =
                        Files.isRegularFile(state)
                                ? (ObjectNode) JSON.readTree(state.toFile())
                                : JSON.createObjectNode();
                ObjectNode data;
                record.put("stage", "collect");
                long collecting = System.nanoTime();
                if (scope.workspace != null)
                    data =
                            org.treblereel.mcp.mcp.prefetch.WorkspacePrefetch.collect(
                                    root, hook.path("prompt").asText());
                else
                    try (var db =
                            org.treblereel.mcp.db.ReadQueryContext.openWithGraph(
                                    QuillDatabase.open(index))) {
                        data =
                                PrefetchContext.collect(
                                        db,
                                        root,
                                        hook.path("prompt").asText(),
                                        delivered.path("_endpoint").asText(null),
                                        db.index
                                                .getMetadata()
                                                .getOrDefault("index_id", "")
                                                .equals(delivered.path("_index_id").asText()));
                        // A session's first prompt that names nothing indexed still gets the
                        // project's
                        // shape once.
                        if (!delivered.has("_index_id")
                                && "ready".equals(data.path("status").asText())
                                && data.path("facts").isEmpty()
                                && data.path("unavailable").isEmpty()
                                && data.path("ambiguities").isEmpty())
                            data.withArray("facts")
                                    .add(
                                            org.treblereel.mcp.mcp.prefetch.NameTargetPrefetch
                                                    .projectFact(db, root));
                    }
                record.put("collect_ms", (System.nanoTime() - collecting) / 1_000_000L);
                record.put("stage", "bound");
                // What the prompt matched, also when the session already has it; never the prompt.
                var matched = record.putArray("matched");
                for (JsonNode fact : data.path("facts")) {
                    if (matched.size() >= 8) break;
                    JsonNode arguments = fact.path("arguments");
                    String name =
                            arguments
                                    .path("key")
                                    .asText(
                                            fact.path("target")
                                                    .asText(
                                                            fact.path("class")
                                                                    .asText(
                                                                            arguments
                                                                                    .path("target")
                                                                                    .asText(""))));
                    String label = fact.path("kind").asText() + ":" + name;
                    matched.add(label.length() > 160 ? label.substring(0, 160) : label);
                }
                // shortcut: cache tracks stdout emission, not host acknowledgement; verify delivery
                // in future CLI captures.
                if (!data.path("index_id").asText().equals(delivered.path("_index_id").asText()))
                    delivered.removeAll();
                delivered.put("_index_id", data.path("index_id").asText());
                if (data.has("endpoint_anchor"))
                    delivered.set("_endpoint", data.get("endpoint_anchor"));
                else delivered.remove("_endpoint");
                ArrayNode fresh = JSON.createArrayNode();
                for (JsonNode fact : data.path("facts")) {
                    ObjectNode identity = ((ObjectNode) fact).deepCopy();
                    identity.remove("_meta");
                    String id = digest(data.path("index_id").asText() + identity);
                    if (!delivered.has(id)) fresh.add(fact);
                }
                data.set("facts", fresh);
                boolean stale = "stale".equals(data.path("status").asText());
                if (!fresh.isEmpty() && (stale || "ready".equals(data.path("status").asText())))
                    data.put("producer", "quill.prefetch")
                            .put(
                                    "instructions",
                                    stale
                                            ? org.treblereel.mcp.mcp.prefetch.PrefetchRestatements
                                                    .staleInstructions(fresh)
                                            : org.treblereel.mcp.mcp.prefetch.PrefetchRestatements
                                                    .instructions(fresh));
                PrefetchContext.boundContext(data, hook.path("prompt").asText(""));
                // An omitted context was not acknowledged: a prompt naming the same target gets it
                // again. The session and its operation anchor go on, though (Apollo AQ-050: a reset
                // after a packet lost only its descriptor sent the next step the project overview
                // and the later steps nothing).
                boolean truncated = data.path("context_truncated").asBoolean();
                if (!truncated)
                    for (JsonNode fact : fresh) {
                        ObjectNode identity = ((ObjectNode) fact).deepCopy();
                        identity.remove("_meta");
                        delivered.put(digest(data.path("index_id").asText() + identity), true);
                    }
                if (truncated && data.path("facts").isEmpty()) {
                    delivered.remove("_index_id");
                    delivered.remove("_endpoint");
                }
                if (delivered.size() > 512) delivered = JSON.createObjectNode();
                Path temporary = Files.createTempFile(directory, "pending-", ".json");
                try {
                    JSON.writeValue(temporary.toFile(), delivered);
                    Files.move(
                            temporary,
                            state,
                            StandardCopyOption.ATOMIC_MOVE,
                            StandardCopyOption.REPLACE_EXISTING);
                } finally {
                    Files.deleteIfExists(temporary);
                }
                record.put("status", data.path("status").asText());
                record.put("index_id", data.path("index_id").asText());
                record.put("facts", fresh.size());
                var kinds = record.putArray("fact_kinds");
                fresh.valueStream()
                        .map(fact -> fact.path("kind").asText())
                        .distinct()
                        .forEach(kinds::add);
                record.put("unavailable", data.path("unavailable").size());
                record.put("ambiguities", data.path("ambiguities").size());
                record.put("truncated", truncated);
                if (fresh.isEmpty()
                        && data.path("unavailable").isEmpty()
                        && data.path("ambiguities").isEmpty()
                        && ("ready".equals(data.path("status").asText()) || stale)) {
                    skip(record, "nothing_new");
                    return;
                }
                PrefetchContext.stateRepeatsOnce(data);
                ObjectNode output = JSON.createObjectNode();
                output.putObject("hookSpecificOutput")
                        .put("hookEventName", event)
                        .put("additionalContext", data.toString());
                System.out.println(output);
                record.put("outcome", "delivered");
                record.put("chars", data.toString().length());
            }
        }
    }

    /** Whether .quill holds a published index of another schema version than this Quill reads. */
    private boolean otherSchemaIndex() {
        try (var files = Files.list(root.resolve(".quill"))) {
            return files.filter(path -> path.getFileName().toString().endsWith(".db"))
                    .filter(path -> !path.getFileName().toString().startsWith("."))
                    .mapToInt(org.treblereel.mcp.db.IndexSchema::inspectVersion)
                    .anyMatch(
                            version ->
                                    version >= 0
                                            && version
                                                    != org.treblereel.mcp.db.IndexSchema.VERSION);
        } catch (java.io.IOException | RuntimeException unreadable) {
            return false;
        }
    }

    private static void skip(ObjectNode record, String outcome) {
        record.put("outcome", outcome);
    }

    private static String digest(String text) throws Exception {
        return HexFormat.of()
                .formatHex(
                        MessageDigest.getInstance("SHA-256")
                                .digest(text.getBytes(StandardCharsets.UTF_8)));
    }
}

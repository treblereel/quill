package org.treblereel.mcp.diagnostics;

import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import org.treblereel.mcp.core.Json;

/**
 * One line per prefetch hook run in {@code .quill/debug/prefetch.jsonl}, when the project's debug
 * capture is on (its sessions directory exists, or {@code QUILL_DEBUG} is set). The hook is its own
 * process, launched without {@code --debug}; this is how real-use analysis learns whether agents
 * got packets. The prompt itself is not recorded, only its length.
 */
public final class PrefetchLog {
    private PrefetchLog() {}

    public static void write(Path root, ObjectNode record, long startedNanos) {
        if (root == null) return;
        try {
            Path project = root.toRealPath();
            Path debug = project.resolve(".quill/debug");
            if (Files.isSymbolicLink(project.resolve(".quill")) || Files.isSymbolicLink(debug))
                return;
            if (!Files.isDirectory(debug.resolve("sessions")) && !environmentEnabled()) return;
            Files.createDirectories(debug);
            ObjectNode line = Json.MAPPER.createObjectNode();
            line.put("ts", Instant.now().toString());
            line.put("pid", ProcessHandle.current().pid());
            line.setAll(record);
            if (!line.has("outcome")) line.put("outcome", "unknown");
            line.put("duration_ms", (System.nanoTime() - startedNanos) / 1_000_000L);
            // One append per line: concurrent hooks of other sessions do not interleave within it.
            Files.write(
                    debug.resolve("prefetch.jsonl"),
                    (Json.MAPPER.writeValueAsString(line) + "\n").getBytes(StandardCharsets.UTF_8),
                    StandardOpenOption.CREATE,
                    StandardOpenOption.APPEND);
        } catch (Exception unavailable) {
            // Diagnostics only: the hook's answer never depends on it.
        }
    }

    private static boolean environmentEnabled() {
        String value = System.getenv("QUILL_DEBUG");
        return value != null
                && (value.equals("1")
                        || value.equalsIgnoreCase("true")
                        || value.equalsIgnoreCase("yes"));
    }
}

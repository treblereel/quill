package org.treblereel.mcp.mcp.prefetch;

import com.fasterxml.jackson.databind.JsonNode;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.regex.Pattern;
import org.treblereel.mcp.model.MetaEnvelope;

/**
 * Whether the files changed after an index was taken can bear on a packet's facts. A changed file
 * bears on a fact when it is a build file, when its text names a target of the fact, or when the
 * fact names the file's class: only then can the fact's declarations or relations differ from the
 * index. Anything that cannot be compared counts as bearing on them.
 */
final class StaleRelevance {

    private static final int MAX_FILES = 200;
    private static final long MAX_BYTES = 1_000_000;
    private static final Set<String> FILE_REASONS =
            Set.of(
                    "commit_changed_after_index",
                    "worktree_changed_after_index",
                    "dirty_worktree_not_compiled");
    private static final Set<String> BUILD_FILES =
            Set.of(
                    ".gitmodules",
                    "pom.xml",
                    "build.gradle",
                    "build.gradle.kts",
                    "settings.gradle",
                    "settings.gradle.kts",
                    "gradle.properties");

    private StaleRelevance() {}

    static boolean unrelated(
            Path root, MetaEnvelope freshness, Set<String> changed, JsonNode facts) {
        if (!FILE_REASONS.containsAll(freshness.staleReasons())) return false;
        if (changed.size() > MAX_FILES || !facts.isArray() || facts.isEmpty()) return false;
        Set<String> targets = new LinkedHashSet<>();
        for (JsonNode fact : facts) if (!targets(fact, targets)) return false;
        String stated = facts.toString();
        for (String path : changed) {
            String name = path.substring(path.lastIndexOf('/') + 1);
            if (BUILD_FILES.contains(name)) return false;
            int dot = name.lastIndexOf('.');
            String base = dot > 0 ? name.substring(0, dot) : name;
            if (word(base).matcher(stated).find()) return false;
            String text;
            try {
                Path file = root.resolve(path);
                // A deleted file's uses are gone, which the index still shows.
                if (!Files.isRegularFile(file) || Files.size(file) > MAX_BYTES) return false;
                text = Files.readString(file, StandardCharsets.UTF_8);
            } catch (Exception unreadable) {
                return false;
            }
            for (String target : targets) if (word(target).matcher(text).find()) return false;
        }
        return true;
    }

    /** The names a changed file would have to mention to bear on the fact; false when none. */
    private static boolean targets(JsonNode fact, Set<String> names) {
        int before = names.size();
        JsonNode arguments = fact.path("arguments");
        for (String value :
                new String[] {
                    fact.path("class").asText(""),
                    fact.path("target").asText(""),
                    arguments.path("target").asText(""),
                    fact.path("injection_point").path("required_type").asText("")
                }) {
            String type = value.contains("#") ? value.substring(0, value.indexOf('#')) : value;
            type = type.substring(type.lastIndexOf('.') + 1);
            type = type.substring(type.lastIndexOf('$') + 1);
            if (!type.isBlank()) names.add(type);
        }
        String key = arguments.path("key").asText("");
        if (!key.isBlank()) names.add(key);
        return names.size() > before;
    }

    private static Pattern word(String name) {
        return Pattern.compile(
                "(?<![\\p{L}\\p{N}_$])" + Pattern.quote(name) + "(?![\\p{L}\\p{N}_$])");
    }
}

package org.treblereel.mcp.mcp.support;

import com.fasterxml.jackson.databind.JsonNode;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import org.treblereel.mcp.model.MetaEnvelope;

/**
 * Real use (caseflows, 2026-11): an active project's index lags some commit almost always, and
 * every answer was marked stale whatever the commits changed. Whether the files changed after an
 * index was taken can bear on a packet's facts or a tool's targets. A changed file bears on a fact
 * when it is a build file, when its text names a target of the fact, or when the fact names the
 * file's class: only then can the fact's declarations or relations differ from the index. Anything
 * that cannot be compared counts as bearing on them.
 */
public final class StaleRelevance {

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

    private static final Map<String, List<String>> COMMITTED =
            java.util.Collections.synchronizedMap(
                    new LinkedHashMap<>(16, 0.75f, true) {
                        @Override
                        protected boolean removeEldestEntry(
                                Map.Entry<String, List<String>> eldest) {
                            return size() > 16;
                        }
                    });

    /**
     * Adds the structural files changed after the index, in the worktree and in the commits since;
     * false when the commits cannot be compared.
     */
    public static boolean changedSinceIndex(
            Path root,
            Map<String, String> metadata,
            MetaEnvelope freshness,
            List<String> worktreeStructural,
            Set<String> changed) {
        changed.addAll(worktreeStructural);
        if (!freshness.commitStale()) return true;
        String from = metadata.get("last_commit"), to = freshness.currentCommit();
        if (from == null || to == null) return false;
        List<String> committed =
                COMMITTED.computeIfAbsent(
                        root + "\u0000" + from + "\u0000" + to,
                        ignored -> {
                            var paths =
                                    org.treblereel.mcp.core.GitAnalyzer.changedPaths(
                                            root, from, to, MAX_FILES + 1);
                            return paths == null ? null : List.copyOf(paths);
                        });
        if (committed == null || committed.size() > MAX_FILES) return false;
        committed.stream()
                .filter(org.treblereel.mcp.core.WorktreeInspector::isStructuralPath)
                .forEach(changed::add);
        return true;
    }

    /** Whether no changed file bears on these prefetch facts. */
    public static boolean unrelated(
            Path root, MetaEnvelope freshness, Set<String> changed, JsonNode facts) {
        if (!facts.isArray() || facts.isEmpty()) return false;
        Set<String> targets = new LinkedHashSet<>();
        for (JsonNode fact : facts) if (!targets(fact, targets)) return false;
        return unrelated(root, freshness, changed, targets, Set.of(), facts.toString());
    }

    /**
     * Whether no changed file bears on an answer about the named targets, whose own files are
     * given; {@code stated} is the answer's text, which may name further classes.
     */
    public static boolean unrelated(
            Path root,
            MetaEnvelope freshness,
            Set<String> changed,
            Set<String> targets,
            Set<String> targetFiles,
            String stated) {
        if (!FILE_REASONS.containsAll(freshness.staleReasons())) return false;
        if (changed.size() > MAX_FILES || targets.isEmpty()) return false;
        for (String path : changed) {
            if (targetFiles.contains(path)) return false;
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

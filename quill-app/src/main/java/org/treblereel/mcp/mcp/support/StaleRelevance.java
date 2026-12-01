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
    private static final Set<String> JVM_SOURCES = Set.of(".java", ".kt", ".groovy", ".scala");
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
    /**
     * Adds the files a prepared snapshot lists as differing from the index and returns the stale
     * reasons they account for; null when a class written after the index that has no source is
     * named by the answer, which then cannot be compared.
     */
    public static Set<String> listed(
            org.treblereel.mcp.model.IndexDrift drift, Set<String> changed, String stated) {
        Set<String> reasons = new LinkedHashSet<>();
        if (drift == null) return reasons;
        if (drift.sources() != null) {
            changed.addAll(drift.sources());
            reasons.add("indexed_jvm_sources_changed");
            reasons.add("indexed_java_sources_changed");
        }
        if (drift.classSources() != null) {
            for (String name : drift.classNames()) {
                String simple = name.substring(name.lastIndexOf('.') + 1);
                if (word(simple).matcher(stated).find()) return null;
            }
            changed.addAll(drift.classSources());
            // The compiled snapshot also covers the build files; it is accounted for when
            // classes or a build file are among the changes.
            if (!drift.classSources().isEmpty()
                    || !drift.classNames().isEmpty()
                    || changed.stream()
                            .anyMatch(
                                    path ->
                                            BUILD_FILES.contains(
                                                    path.substring(path.lastIndexOf('/') + 1))))
                reasons.add("compiled_snapshot_changed");
        }
        return reasons;
    }

    private static final Set<String> PROJECT_WIDE_BUILD_FILES =
            Set.of(".gitmodules", "settings.gradle", "settings.gradle.kts", "gradle.properties");

    private static final java.util.regex.Pattern PARENT_BLOCK =
            java.util.regex.Pattern.compile("<parent>.*?</parent>", java.util.regex.Pattern.DOTALL);
    private static final java.util.regex.Pattern GROUP_ID =
            java.util.regex.Pattern.compile("<groupId>\\s*([^<\\s]+)\\s*</groupId>");
    private static final java.util.regex.Pattern ARTIFACT_ID =
            java.util.regex.Pattern.compile("<artifactId>\\s*([^<\\s]+)\\s*</artifactId>");

    /**
     * Whether a changed build file can alter the facts of targets in these files. It can when a
     * target lies in its directory or below (its own module, a parent or aggregator, the project
     * root), when a build file in a target's directory chain names its artifact (a BOM import, a
     * parent elsewhere), when it is project-wide, or when either side cannot be read. A sibling
     * module's build file cannot: a use of the target it brings arrives with a changed source.
     * caseflows (2026-11-27): 23% of the last 400 commits touch a pom and 3% the BOM, and each one
     * marked every answer stale until the next build.
     */
    private static boolean buildFileBearsOn(
            Path root, String path, String name, Set<String> targetFiles) {
        if (targetFiles.isEmpty() || PROJECT_WIDE_BUILD_FILES.contains(name)) return true;
        String directory = path.contains("/") ? path.substring(0, path.lastIndexOf('/') + 1) : "";
        for (String target : targetFiles) if (target.startsWith(directory)) return true;
        Pattern named;
        try {
            Path file = root.resolve(path);
            // A removed build file's module is gone, which the index still shows.
            if (!Files.isRegularFile(file) || Files.size(file) > MAX_BYTES) return true;
            if (name.equals("pom.xml")) {
                String text = Files.readString(file, StandardCharsets.UTF_8);
                String own = PARENT_BLOCK.matcher(text).replaceAll("");
                var id = ARTIFACT_ID.matcher(own);
                if (!id.find()) return true;
                // The group is the module's own or its parent's.
                var group = GROUP_ID.matcher(own);
                if (!group.find()) {
                    var inherited = PARENT_BLOCK.matcher(text);
                    group = inherited.find() ? GROUP_ID.matcher(inherited.group()) : group;
                    if (!group.find(0)) return true;
                }
                if (group.group(1).contains("${") || id.group(1).contains("${")) return true;
                named = mavenReference(group.group(1), id.group(1));
            } else {
                // A Gradle project is named by its directory.
                if (directory.isEmpty()) return true;
                String trimmed = directory.substring(0, directory.length() - 1);
                named = word(trimmed.substring(trimmed.lastIndexOf('/') + 1));
            }
        } catch (Exception unreadable) {
            return true;
        }
        Set<String> seen = new LinkedHashSet<>();
        for (String target : targetFiles) {
            for (String at = target; at.contains("/"); ) {
                at = at.substring(0, at.lastIndexOf('/'));
                if (!seen.add(at)) break;
                if (namedIn(root, at + "/", named)) return true;
            }
        }
        return namedIn(root, "", named);
    }

    /**
     * A reference to this group and artifact in a POM: the two elements side by side, in either
     * order. A group written as a property cannot be told apart and counts as a reference.
     * Aggregators of different groups share names such as "parent", and every POM has a parent
     * element, so the artifact alone is not one.
     */
    private static Pattern mavenReference(String group, String artifact) {
        String g = "<groupId>\\s*(?:" + Pattern.quote(group) + "|[^<]*\\$\\{[^<]*)\\s*</groupId>";
        String a = "<artifactId>\\s*" + Pattern.quote(artifact) + "\\s*</artifactId>";
        return Pattern.compile(g + "\\s*" + a + "|" + a + "\\s*" + g);
    }

    private static boolean namedIn(Path root, String directory, java.util.regex.Pattern named) {
        for (String build : BUILD_FILES) {
            Path file = root.resolve(directory + build);
            try {
                if (!Files.isRegularFile(file)) continue;
                if (Files.size(file) > MAX_BYTES
                        || named.matcher(Files.readString(file, StandardCharsets.UTF_8)).find())
                    return true;
            } catch (Exception unreadable) {
                return true;
            }
        }
        return false;
    }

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
        // Every fact's own source file places its target in a module; without one for each, a
        // changed build file bears on the packet.
        Set<String> files = new LinkedHashSet<>();
        for (JsonNode fact : facts) {
            String source = fact.path("source").asText("");
            if (source.isBlank()) {
                files.clear();
                break;
            }
            files.add(source.replace('\\', '/'));
        }
        return unrelated(root, freshness, changed, targets, files, facts.toString());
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
        return unrelated(root, freshness, changed, targets, targetFiles, stated, Set.of());
    }

    /** Whether every stale reason comes with its files, few enough to compare. */
    public static boolean comparable(MetaEnvelope freshness, Set<String> changed, Set<String> listed) {
        for (String reason : freshness.staleReasons())
            if (!FILE_REASONS.contains(reason) && !listed.contains(reason)) return false;
        return changed.size() <= MAX_FILES;
    }

    /**
     * @param listed stale reasons that say only "something differs" but whose files are in {@code
     *     changed}, which makes them file reasons
     */
    public static boolean unrelated(
            Path root,
            MetaEnvelope freshness,
            Set<String> changed,
            Set<String> targets,
            Set<String> targetFiles,
            String stated,
            Set<String> listed) {
        for (String reason : freshness.staleReasons())
            if (!FILE_REASONS.contains(reason) && !listed.contains(reason)) return false;
        if (changed.size() > MAX_FILES || targets.isEmpty()) return false;
        for (String path : changed) {
            if (targetFiles.contains(path)) return false;
            String name = path.substring(path.lastIndexOf('/') + 1);
            if (BUILD_FILES.contains(name)) {
                if (buildFileBearsOn(root, path, name, targetFiles)) return false;
                continue;
            }
            int dot = name.lastIndexOf('.');
            String base = dot > 0 ? name.substring(0, dot) : name;
            // Only a JVM source declares a class of its file's name: case.yaml is not the class
            // an answer means by "case" (caseflows, 2026-11-27).
            if (JVM_SOURCES.contains(dot > 0 ? name.substring(dot) : "")
                    && word(base).matcher(stated).find()) return false;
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

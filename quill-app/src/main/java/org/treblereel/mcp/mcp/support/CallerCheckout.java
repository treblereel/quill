package org.treblereel.mcp.mcp.support;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.treblereel.mcp.core.SourceFileHashes;
import org.treblereel.mcp.diagnostics.QuillLog;

/**
 * The checkout a request speaks from. An agent that works in a linked Git worktree passes paths
 * inside it; the index describes the main checkout. Such a path is answered from the index, at
 * the same place in the indexed checkout, and the answer says whether the files it serves differ
 * in the caller's worktree. Only those files' contents are read from the worktree: its classes,
 * builds and index never reach the answer.
 */
public final class CallerCheckout {
    /** Files compared for one answer; past that the difference is reported as unknown. */
    static final int MAX_FILES = 50;

    public enum Origin {
        MAIN,
        WORKTREE,
        OUTSIDE,
        NONE;

        public String label() {
            return name().toLowerCase(Locale.ROOT);
        }
    }

    /**
     * {@code worktree} is the caller's checkout, {@code served} the indexed project and {@code
     * counterpart} the same project inside the worktree; all null unless the origin is {@link
     * Origin#WORKTREE}.
     */
    public record Call(
            Origin origin,
            Path worktree,
            Path served,
            Path counterpart,
            Map<String, Object> arguments) {}

    private record Mapping(Path worktree, Path served, Path counterpart) {}

    private CallerCheckout() {}

    /**
     * Rewrites absolute paths that lie in a registered linked worktree of an indexed project's
     * repository to the same place in that project. Other arguments are left as they are.
     */
    public static Call resolve(Collection<Path> projectRoots, Map<String, Object> arguments) {
        if (arguments == null || arguments.isEmpty())
            return new Call(Origin.NONE, null, null, null, arguments);
        Map<String, Object> result = new LinkedHashMap<>(arguments);
        Mapping[] used = {null};
        boolean[] seen = {false, false}; // an absolute path; one under a project
        for (var entry : arguments.entrySet()) {
            Object value = entry.getValue();
            // The checkout holding the edits is named on purpose; it is not a place to look up.
            if (entry.getKey().equals("checkout")) continue;
            if (value instanceof String text) {
                result.put(entry.getKey(), map(projectRoots, text, used, seen));
            } else if (value instanceof List<?> items) {
                List<Object> mapped = new ArrayList<>();
                for (Object item : items)
                    mapped.add(item instanceof String text ? map(projectRoots, text, used, seen) : item);
                result.put(entry.getKey(), mapped);
            }
        }
        if (used[0] != null)
            return new Call(
                    Origin.WORKTREE,
                    used[0].worktree(),
                    used[0].served(),
                    used[0].counterpart(),
                    result);
        return new Call(
                seen[1] ? Origin.MAIN : seen[0] ? Origin.OUTSIDE : Origin.NONE,
                null,
                null,
                null,
                arguments);
    }

    private static String map(Collection<Path> projectRoots, String text, Mapping[] used, boolean[] seen) {
        try {
            if (text.isBlank() || text.length() > 4096 || text.indexOf('\n') >= 0) return text;
            Path path = Path.of(text);
            if (!path.isAbsolute()) return text;
            path = path.normalize();
            seen[0] = true;
            // A worktree may lie inside the project directory, so it is looked for first.
            Path worktree = checkoutOf(path);
            if (worktree != null) {
                for (Path root : projectRoots) {
                    Path project = root.toAbsolutePath().normalize();
                    Path repository = repositoryOf(project);
                    if (repository == null || !registered(worktree, repository)) continue;
                    Path served = repository.resolve(worktree.relativize(path)).normalize();
                    if (!served.startsWith(project)) continue;
                    if (used[0] == null)
                        used[0] =
                                new Mapping(
                                        worktree,
                                        project,
                                        worktree.resolve(repository.relativize(project))
                                                .normalize());
                    return served.toString();
                }
                return text;
            }
            for (Path root : projectRoots)
                if (path.startsWith(root.toAbsolutePath().normalize())) seen[1] = true;
            return text;
        } catch (RuntimeException | IOException unreadable) {
            QuillLog.swallowed(unreadable);
            return text;
        }
    }

    /** The nearest ancestor whose {@code .git} is a file, as a linked worktree's is. */
    private static Path checkoutOf(Path path) {
        for (Path directory = path; directory != null; directory = directory.getParent()) {
            Path git = directory.resolve(".git");
            if (Files.isRegularFile(git)) return directory;
            if (Files.isDirectory(git)) return null;
        }
        return null;
    }

    /** The main checkout that holds {@code root}: the nearest ancestor with a {@code .git} directory. */
    private static Path repositoryOf(Path root) {
        for (Path directory = root; directory != null; directory = directory.getParent())
            if (Files.isDirectory(directory.resolve(".git"))) return directory;
        return null;
    }

    /**
     * Whether Git registered {@code worktree} as a linked worktree of {@code repository}, both
     * ways: its pointer names an entry of the repository, and that entry names it back. A
     * hand-written pointer, a separate clone and a submodule do not pass.
     */
    static boolean registered(Path worktree, Path repository) throws IOException {
        Path pointer = worktree.resolve(".git");
        String content = Files.readString(pointer).strip();
        if (!content.startsWith("gitdir:")) return false;
        Path entry = worktree.resolve(content.substring("gitdir:".length()).strip()).normalize();
        Path worktrees = repository.resolve(".git/worktrees").toRealPath();
        if (!Files.isDirectory(entry)) return false;
        entry = entry.toRealPath();
        if (!worktrees.equals(entry.getParent())) return false;
        Path back = entry.resolve("gitdir");
        if (!Files.isRegularFile(back)) return false;
        Path named = entry.resolve(Files.readString(back).strip()).normalize();
        return Files.exists(named) && named.toRealPath().equals(pointer.toRealPath());
    }

    /**
     * Says which checkout answered and which one asked, and, when a file the answer serves
     * differs between them, how many do. A fact, never an instruction.
     */
    public static void annotate(Call call, ObjectNode payload, String indexedCommit) {
        if (call == null || call.origin() != Origin.WORKTREE || payload == null) return;
        ObjectNode meta =
                payload.get("_meta") instanceof ObjectNode existing
                        ? existing
                        : payload.putObject("_meta");
        meta.put("served_checkout", call.served().toString());
        meta.put("caller_checkout", call.worktree().toString());
        Set<String> files = new LinkedHashSet<>();
        if (!collect(payload, call, files)) {
            meta.putObject("caller_differs").put("count", "unknown");
            return;
        }
        List<String> differing = new ArrayList<>();
        for (String file : files) {
            try {
                Path served = call.served().resolve(file), theirs = call.counterpart().resolve(file);
                boolean here = Files.isRegularFile(served), there = Files.isRegularFile(theirs);
                if (here != there
                        || here && !SourceFileHashes.hash(served).equals(SourceFileHashes.hash(theirs)))
                    differing.add(file);
            } catch (Exception unreadable) {
                QuillLog.swallowed(unreadable);
                differing.add(file);
            }
        }
        if (differing.isEmpty()) return;
        ObjectNode differs = meta.putObject("caller_differs");
        differs.put("count", differing.size());
        var listed = differs.putArray("files");
        differing.forEach(listed::add);
        meta.put(
                "caller_note",
                "Facts describe "
                        + call.served()
                        + " at "
                        + (indexedCommit == null ? "the indexed commit" : indexedCommit)
                        + "; "
                        + differing.size()
                        + " file(s) this response serves differ in "
                        + call.worktree()
                        + ".");
    }

    /** Collects the project files an answer names; false when there are more than the limit. */
    private static boolean collect(JsonNode node, Call call, Set<String> files) {
        if (node.isObject()) {
            var fields = node.fields();
            while (fields.hasNext()) {
                var field = fields.next();
                if (field.getValue().isTextual()
                        && Set.of("source_file", "source", "file", "path")
                                .contains(field.getKey())) {
                    String file = relative(field.getValue().asText(), call);
                    if (file != null) {
                        files.add(file);
                        if (files.size() > MAX_FILES) return false;
                    }
                } else if (!collect(field.getValue(), call, files)) return false;
            }
        } else if (node.isArray()) {
            for (JsonNode item : node) if (!collect(item, call, files)) return false;
        }
        return true;
    }

    /** A named file as a path relative to the served checkout, when it exists in either checkout. */
    private static String relative(String value, Call call) {
        try {
            if (value.isBlank() || value.length() > 4096) return null;
            // Usages name a source with its line: path/A.java:12.
            Path path = Path.of(value.replaceFirst(":\\d+$", ""));
            if (path.isAbsolute()) {
                if (!path.normalize().startsWith(call.served())) return null;
                path = call.served().relativize(path.normalize());
            }
            path = path.normalize();
            if (path.startsWith("..")) return null;
            if (!Files.isRegularFile(call.served().resolve(path))
                    && !Files.isRegularFile(call.counterpart().resolve(path))) return null;
            return path.toString().replace('\\', '/');
        } catch (RuntimeException invalid) {
            return null;
        }
    }
}

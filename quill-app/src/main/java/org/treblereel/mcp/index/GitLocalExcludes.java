package org.treblereel.mcp.index;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import org.eclipse.jgit.dircache.DirCache;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.storage.file.FileRepositoryBuilder;
import org.treblereel.mcp.diagnostics.QuillLog;

/**
 * Keeps what Quill creates in a project out of Git through the repository's local
 * .git/info/exclude, never a tracked file. Real use (caseflows and casehub, 2026-11): agents
 * reported Quill's ".quill/" line in the tracked .gitignore and its untracked .mcp.json, .codex/,
 * .mvn/ and AGENTS.md as uncommitted changes in every task, and an untracked AGENTS.md stopped a
 * rebase once upstream added its own. Quill's lines sit in one marked block that clean removes.
 */
public final class GitLocalExcludes {

    private static final String START = "# quill:local-excludes:start";
    private static final String END = "# quill:local-excludes:end";

    private GitLocalExcludes() {}

    private record Location(Path top, Path gitDir, Path exclude) {}

    public static boolean isRepository(Path root) {
        return locate(root) != null;
    }

    /** Lists these paths, relative to {@code root}, in the repository's local exclude. */
    public static void add(Path root, Collection<String> paths) {
        Location location = locate(root);
        if (location == null || paths.isEmpty()) return;
        String prefix = prefix(location, root);
        Set<String> entries = new TreeSet<>();
        for (String path : paths) entries.add(prefix + path.replace('\\', '/'));
        try {
            List<String> lines = read(location.exclude());
            entries.addAll(block(lines));
            write(location.exclude(), withoutBlock(lines), entries);
        } catch (IOException unavailable) {
            QuillLog.info(
                    "Could not update " + location.exclude() + ": " + unavailable.getMessage());
        }
    }

    /** Whether Quill's block lists this path, relative to {@code root}. */
    public static boolean lists(Path root, String path) {
        Location location = locate(root);
        if (location == null) return false;
        try {
            return block(read(location.exclude())).contains(prefix(location, root) + path);
        } catch (IOException unreadable) {
            return false;
        }
    }

    /** Which of these paths, relative to {@code root}, exist now. */
    public static Set<String> existing(Path root, Collection<String> paths) {
        Set<String> present = new LinkedHashSet<>();
        for (String path : paths) if (Files.exists(root.resolve(path))) present.add(path);
        return present;
    }

    /** Excludes the paths that exist now but did not before, unless Git tracks them. */
    public static void excludeCreated(Path root, Collection<String> paths, Set<String> before) {
        Location location = locate(root);
        if (location == null) return;
        String prefix = prefix(location, root).substring(1);
        List<String> created = new ArrayList<>();
        try (Repository repository =
                new FileRepositoryBuilder()
                        .setGitDir(location.gitDir().toFile())
                        .setWorkTree(location.top().toFile())
                        .build()) {
            DirCache index = repository.readDirCache();
            for (String path : paths) {
                if (before.contains(path) || !Files.exists(root.resolve(path))) continue;
                if (index.findEntry(prefix + path) >= 0) continue;
                created.add(path);
            }
        } catch (IOException unreadable) {
            QuillLog.info(
                    "Could not read the Git index of "
                            + location.top()
                            + ": "
                            + unreadable.getMessage());
            return;
        }
        add(root, created);
    }

    /** Removes Quill's lines for this project; the block goes when it is empty. */
    public static void removeAll(Path root) {
        Location location = locate(root);
        if (location == null || !Files.isRegularFile(location.exclude())) return;
        String prefix = prefix(location, root);
        try {
            List<String> lines = read(location.exclude());
            Set<String> entries = new TreeSet<>(block(lines));
            entries.removeIf(entry -> entry.startsWith(prefix));
            write(location.exclude(), withoutBlock(lines), entries);
        } catch (IOException unavailable) {
            QuillLog.info(
                    "Could not update " + location.exclude() + ": " + unavailable.getMessage());
        }
    }

    private static String prefix(Location location, Path root) {
        Path relative = location.top().relativize(root.toAbsolutePath().normalize());
        String path = relative.toString().replace('\\', '/');
        return path.isEmpty() ? "/" : "/" + path + "/";
    }

    private static List<String> read(Path file) throws IOException {
        return Files.isRegularFile(file)
                ? new ArrayList<>(Files.readAllLines(file, StandardCharsets.UTF_8))
                : new ArrayList<>();
    }

    private static List<String> block(List<String> lines) {
        int start = lines.indexOf(START), end = lines.indexOf(END);
        return start < 0 || end < start ? List.of() : lines.subList(start + 1, end);
    }

    private static List<String> withoutBlock(List<String> lines) {
        int start = lines.indexOf(START), end = lines.indexOf(END);
        if (start < 0 || end < start) return lines;
        List<String> rest = new ArrayList<>(lines.subList(0, start));
        rest.addAll(lines.subList(end + 1, lines.size()));
        return rest;
    }

    private static void write(Path file, List<String> lines, Set<String> entries)
            throws IOException {
        StringBuilder text = new StringBuilder();
        for (String line : lines) text.append(line).append('\n');
        if (!entries.isEmpty()) {
            text.append(START).append('\n');
            for (String entry : entries) text.append(entry).append('\n');
            text.append(END).append('\n');
        }
        if (text.isEmpty() && !Files.exists(file)) return;
        Files.createDirectories(file.getParent());
        Files.writeString(file, text.toString(), StandardCharsets.UTF_8);
    }

    /** The repository whose work tree holds {@code root}, with its common Git directory. */
    private static Location locate(Path root) {
        for (Path directory = root.toAbsolutePath().normalize();
                directory != null;
                directory = directory.getParent()) {
            Path marker = directory.resolve(".git");
            try {
                // A directory without HEAD is no repository (and no place to write).
                if (Files.isDirectory(marker) && Files.isRegularFile(marker.resolve("HEAD")))
                    return new Location(directory, marker, marker.resolve("info/exclude"));
                if (Files.isRegularFile(marker)) {
                    String content = Files.readString(marker).strip();
                    if (!content.startsWith("gitdir:")) return null;
                    Path gitDir = directory.resolve(content.substring(7).strip()).normalize();
                    Path common = gitDir;
                    Path commonFile = gitDir.resolve("commondir");
                    if (Files.isRegularFile(commonFile))
                        common = gitDir.resolve(Files.readString(commonFile).strip()).normalize();
                    return new Location(directory, gitDir, common.resolve("info/exclude"));
                }
            } catch (IOException unreadable) {
                return null;
            }
        }
        return null;
    }
}

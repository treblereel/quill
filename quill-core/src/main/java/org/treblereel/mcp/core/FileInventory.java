package org.treblereel.mcp.core;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;
import org.treblereel.mcp.diagnostics.QuillLog;
import org.treblereel.mcp.model.ClassOccurrenceRecord;
import org.treblereel.mcp.model.ClassRecord;
import org.treblereel.mcp.model.FileRecord;
import org.treblereel.mcp.model.GitFileStats;

/** Builds stable project/repository path identities for source, generated and historical files. */
public final class FileInventory {

    private FileInventory() {}

    public record Result(List<FileRecord> files, List<ClassRecord> classes) {}

    public static Result build(
            Path projectRoot,
            List<Path> moduleDirectories,
            List<Path> sourceRoots,
            List<ClassRecord> classes,
            List<GitFileStats> gitFiles,
            WorktreeInspector.Snapshot worktree) {
        return build(
                projectRoot,
                moduleDirectories,
                sourceRoots,
                classes,
                gitFiles,
                worktree,
                List.of());
    }

    public static Result build(
            Path projectRoot,
            List<Path> moduleDirectories,
            List<Path> sourceRoots,
            List<ClassRecord> classes,
            List<GitFileStats> gitFiles,
            WorktreeInspector.Snapshot worktree,
            List<ClassOccurrenceRecord> occurrences) {
        return build(
                projectRoot,
                moduleDirectories,
                sourceRoots,
                classes,
                gitFiles,
                worktree,
                occurrences,
                Map.of());
    }

    public static Result build(
            Path projectRoot,
            List<Path> moduleDirectories,
            List<Path> sourceRoots,
            List<ClassRecord> classes,
            List<GitFileStats> gitFiles,
            WorktreeInspector.Snapshot worktree,
            List<ClassOccurrenceRecord> occurrences,
            Map<String, Integer> previousFileIds) {
        Path root = projectRoot.toAbsolutePath().normalize();
        Path repositoryRoot =
                worktree.repositoryRoot() != null
                        ? worktree.repositoryRoot().toAbsolutePath().normalize()
                        : root;
        String projectPrefix =
                root.startsWith(repositoryRoot) ? normalize(repositoryRoot.relativize(root)) : "";
        if (!projectPrefix.isEmpty()) projectPrefix += "/";

        Map<String, MutableFile> byRepositoryPath = new LinkedHashMap<>();
        Map<String, String> worktreeStatuses = worktree.statusesByRepositoryPath();

        Set<Path> rootsToScan = new LinkedHashSet<>(sourceRoots);
        for (Path module : moduleDirectories) {
            rootsToScan.add(module.resolve("src/main/resources"));
            rootsToScan.add(module.resolve("src/test/resources"));
        }
        for (Path sourceRoot : rootsToScan) {
            addTree(root, repositoryRoot, sourceRoot, byRepositoryPath, worktreeStatuses);
        }

        for (WorktreeInspector.Change change : worktree.changes()) {
            byRepositoryPath.compute(
                    change.repositoryPath(),
                    (ignored, existing) -> {
                        MutableFile file =
                                existing != null
                                        ? existing
                                        : new MutableFile(
                                                change.projectPath(),
                                                change.repositoryPath(),
                                                kind(change.projectPath()),
                                                origin(change.projectPath()),
                                                change.status().equals("deleted")
                                                        ? "deleted"
                                                        : "current",
                                                null);
                        file.worktreeStatus = change.status();
                        if (change.status().equals("deleted")) file.lifecycle = "deleted";
                        return file;
                    });
        }

        for (GitFileStats stats : gitFiles) {
            String repositoryPath = normalize(Path.of(stats.filePath()));
            String projectPath = projectPath(repositoryPath, projectPrefix);
            if (projectPath == null) continue;
            Path currentPath = repositoryRoot.resolve(repositoryPath).normalize();
            boolean exists = currentPath.startsWith(repositoryRoot) && Files.exists(currentPath);
            byRepositoryPath.putIfAbsent(
                    repositoryPath,
                    new MutableFile(
                            projectPath,
                            repositoryPath,
                            kind(projectPath),
                            origin(projectPath),
                            exists ? "current" : "historical",
                            worktreeStatuses.get(repositoryPath)));
        }

        Modules modules = new Modules(root, moduleDirectories);
        Map<String, SourceContext> compiledContexts = new LinkedHashMap<>();
        for (ClassOccurrenceRecord occurrence : occurrences) {
            String source = normalizeSource(root, occurrence.sourceFile());
            if (source == null) continue;
            SourceContext context = new SourceContext(occurrence.module(), occurrence.sourceSet());
            compiledContexts.merge(
                    source,
                    context,
                    (left, right) -> left.equals(right) ? left : SourceContext.UNKNOWN);
        }

        List<MutableFile> ordered =
                byRepositoryPath.values().stream()
                        .sorted(Comparator.comparing(file -> file.repositoryPath))
                        .toList();
        List<FileRecord> files = new ArrayList<>();
        Map<String, Integer> fileIdsByProjectPath = new LinkedHashMap<>();
        Map<Integer, SourceContext> contextsByFileId = new LinkedHashMap<>();
        // A file keeps the id it had in the previous generation, so a new file does not shift the
        // ids (and every class's file_id) after it; new files take ids above the previous highest.
        Map<Integer, FileRecord> filesById = new HashMap<>();
        int nextId =
                previousFileIds.values().stream().mapToInt(Integer::intValue).max().orElse(0) + 1;
        for (MutableFile file : ordered) {
            SourceContext context = compiledContexts.get(file.projectPath);
            if (context == null) context = modules.context(file.projectPath);
            Integer previous = previousFileIds.get(file.projectPath);
            int id = previous != null ? previous : nextId++;
            FileRecord record =
                    new FileRecord(
                            id,
                            file.projectPath,
                            file.repositoryPath,
                            file.kind,
                            file.origin,
                            file.lifecycle,
                            file.worktreeStatus,
                            context.module(),
                            context.sourceSet());
            files.add(record);
            filesById.put(id, record);
            fileIdsByProjectPath.put(file.projectPath, id);
            contextsByFileId.put(id, context);
        }

        SourceNames sourceNames = new SourceNames(fileIdsByProjectPath.keySet());
        List<ClassRecord> classifiedClasses = new ArrayList<>();
        for (ClassRecord cls : classes) {
            String source = normalizeSource(root, cls.sourceFile());
            if (source == null || !Files.isRegularFile(root.resolve(source))) {
                String resolved = inferTopLevelSource(root, cls.className(), sourceNames);
                if (resolved != null) source = resolved;
            }
            Integer fileId = source != null ? fileIdsByProjectPath.get(source) : null;
            String classOrigin = source != null ? origin(source) : "orphan_output";
            String lifecycle = fileId != null ? filesById.get(fileId).lifecycle() : "current";
            SourceContext context =
                    fileId != null ? contextsByFileId.get(fileId) : modules.context(source);
            classifiedClasses.add(
                    new ClassRecord(
                            cls.id(),
                            cls.className(),
                            cls.kind(),
                            cls.superclass(),
                            cls.interfaces(),
                            source,
                            cls.sourceLine(),
                            cls.isBean(),
                            cls.sourceTokens(),
                            fileId,
                            classOrigin,
                            lifecycle,
                            context.module(),
                            context.sourceSet()));
        }
        return new Result(List.copyOf(files), List.copyOf(classifiedClasses));
    }

    private static void addTree(
            Path projectRoot,
            Path repositoryRoot,
            Path tree,
            Map<String, MutableFile> files,
            Map<String, String> worktreeStatuses) {
        if (!Files.isDirectory(tree)) return;
        try (Stream<Path> walk = Files.walk(tree)) {
            for (Path file : walk.filter(Files::isRegularFile).sorted().toList()) {
                Path absolute = file.toAbsolutePath().normalize();
                if (!absolute.startsWith(projectRoot) || !absolute.startsWith(repositoryRoot))
                    continue;
                String projectPath = normalize(projectRoot.relativize(absolute));
                String repositoryPath = normalize(repositoryRoot.relativize(absolute));
                files.put(
                        repositoryPath,
                        new MutableFile(
                                projectPath,
                                repositoryPath,
                                kind(projectPath),
                                origin(projectPath),
                                "current",
                                worktreeStatuses.get(repositoryPath)));
            }
        } catch (IOException e) {
            throw new RuntimeException("Failed to inventory " + tree, e);
        }
    }

    private static String normalizeSource(Path projectRoot, String sourceFile) {
        if (sourceFile == null) return null;
        Path source = Path.of(sourceFile).normalize();
        if (source.isAbsolute()) {
            if (!source.startsWith(projectRoot)) return null;
            source = projectRoot.relativize(source);
        }
        return normalize(source);
    }

    private static String inferTopLevelSource(Path root, String className, SourceNames names) {
        String topLevel =
                className.contains("$")
                        ? className.substring(0, className.indexOf('$'))
                        : className;
        String base = topLevel.replace('.', '/');
        return names.endingWith(base).stream()
                .sorted(Comparator.comparing(path -> !Files.isRegularFile(root.resolve(path))))
                .findFirst()
                .orElse(null);
    }

    /**
     * Project paths by file name, in path order. A packaged class's source ends in "/Name.java" or
     * "/Name.kt", so only paths of that file name can match; a default-package class's name is a
     * suffix of any file name, so it scans them all. caseflows (2026-11-26): the scan over 12.6k
     * paths for each class without a recorded source took 2.6 s of every preparation.
     */
    private static final class SourceNames {
        private final List<String> paths;
        private final Map<String, Integer> order = new HashMap<>();
        private final Map<String, List<String>> byName = new HashMap<>();

        SourceNames(java.util.Collection<String> paths) {
            this.paths = List.copyOf(paths);
            for (int i = 0; i < this.paths.size(); i++) order.put(this.paths.get(i), i);
            for (String path : this.paths)
                byName.computeIfAbsent(
                                path.substring(path.lastIndexOf('/') + 1), k -> new ArrayList<>())
                        .add(path);
        }

        List<String> endingWith(String base) {
            int slash = base.lastIndexOf('/');
            List<String> candidates = new ArrayList<>();
            if (slash < 0) {
                for (String path : paths)
                    if (path.endsWith(base + ".java") || path.endsWith(base + ".kt"))
                        candidates.add(path);
                return candidates;
            }
            String simple = base.substring(slash + 1);
            for (String path : merged(byName.get(simple + ".java"), byName.get(simple + ".kt")))
                if (path.endsWith(base + ".java") || path.endsWith(base + ".kt"))
                    candidates.add(path);
            return candidates;
        }

        /** Both lists keep path order; their merge does too, as the full scan would. */
        private List<String> merged(List<String> left, List<String> right) {
            if (left == null) return right == null ? List.of() : right;
            if (right == null) return left;
            List<String> all = new ArrayList<>(left);
            all.addAll(right);
            all.sort(Comparator.comparingInt(order::get));
            return all;
        }
    }

    private static String projectPath(String repositoryPath, String projectPrefix) {
        if (projectPrefix.isEmpty()) return repositoryPath;
        return repositoryPath.startsWith(projectPrefix)
                ? repositoryPath.substring(projectPrefix.length())
                : null;
    }

    private static String kind(String path) {
        if (path.endsWith(".java")) return "java";
        if (path.endsWith(".kt")) return "kotlin";
        if (path.contains("/META-INF/services/") || path.startsWith("META-INF/services/")) {
            return "service_descriptor";
        }
        return path.contains("/resources/") ? "resource" : "file";
    }

    private static String origin(String path) {
        if (path.contains("/target/generated-sources/")
                || path.startsWith("target/generated-sources/")
                || path.contains("/build/generated/")
                || path.startsWith("build/generated/")) {
            return "generated";
        }
        if (kind(path).equals("resource") || kind(path).equals("service_descriptor"))
            return "resource";
        return "source";
    }

    /**
     * The innermost module of a path, found by walking up its parents instead of testing every
     * module (637 on caseflows) for each of thousands of files.
     */
    private static final class Modules {
        private final Path root;
        private final Set<Path> directories = new java.util.HashSet<>();

        Modules(Path projectRoot, List<Path> moduleDirectories) {
            root = projectRoot.toAbsolutePath().normalize();
            moduleDirectories.forEach(
                    module -> directories.add(module.toAbsolutePath().normalize()));
        }

        SourceContext context(String projectPath) {
            if (projectPath == null) return SourceContext.UNKNOWN;
            Path absolute;
            try {
                absolute = root.resolve(projectPath).toAbsolutePath().normalize();
            } catch (RuntimeException ignored) {
                QuillLog.swallowed(ignored);
                return SourceContext.UNKNOWN;
            }
            Path owner = root;
            for (Path candidate = absolute; candidate != null; candidate = candidate.getParent())
                if (directories.contains(candidate)) {
                    owner = candidate;
                    break;
                }
            String module = owner.equals(root) ? "." : normalize(root.relativize(owner));
            String relative =
                    absolute.startsWith(owner)
                            ? normalize(owner.relativize(absolute))
                            : projectPath;
            return new SourceContext(module, sourceSet(relative));
        }
    }

    private static String sourceSet(String moduleRelativePath) {
        String normalized = moduleRelativePath.replace('\\', '/');
        if (normalized.startsWith("src/")) {
            int slash = normalized.indexOf('/', 4);
            return slash > 4 ? normalized.substring(4, slash) : null;
        }
        if (normalized.startsWith("target/generated-sources/")
                || normalized.startsWith("build/generated/")) {
            if (normalized.contains("/test/")) return "test";
            return "main";
        }
        return null;
    }

    private record SourceContext(String module, String sourceSet) {
        private static final SourceContext UNKNOWN = new SourceContext(null, null);
    }

    private static String normalize(Path path) {
        return path.normalize().toString().replace('\\', '/');
    }

    private static final class MutableFile {
        final String projectPath;
        final String repositoryPath;
        final String kind;
        final String origin;
        String lifecycle;
        String worktreeStatus;

        private MutableFile(
                String projectPath,
                String repositoryPath,
                String kind,
                String origin,
                String lifecycle,
                String worktreeStatus) {
            this.projectPath = projectPath;
            this.repositoryPath = repositoryPath;
            this.kind = kind;
            this.origin = origin;
            this.lifecycle = lifecycle;
            this.worktreeStatus = worktreeStatus;
        }
    }
}

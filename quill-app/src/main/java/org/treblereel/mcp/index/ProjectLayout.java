package org.treblereel.mcp.index;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;
import java.util.stream.Stream;
import org.treblereel.mcp.core.BuildSystem;
import org.treblereel.mcp.core.ClassFileSnapshot;
import org.treblereel.mcp.core.DependencyIndexer;
import org.treblereel.mcp.core.GitAnalyzer;
import org.treblereel.mcp.core.GradleProjectDiscovery;
import org.treblereel.mcp.core.MavenProjectDiscovery;
import org.treblereel.mcp.diagnostics.QuillLog;

/** Discovers compiled project layout and fingerprints the build inputs it represents. */
public final class ProjectLayout {

    public record CompiledOutput(Path directory, Path moduleDirectory, String sourceSet) {
        public CompiledOutput {
            directory = directory.toAbsolutePath().normalize();
            moduleDirectory = moduleDirectory.toAbsolutePath().normalize();
            if (!GradleProjectDiscovery.validSourceSet(sourceSet)) {
                throw new IllegalArgumentException("Unsupported source set: " + sourceSet);
            }
        }
    }

    public record ClassesDiscovery(
            List<CompiledOutput> outputs, List<Path> moduleDirectories,
            String moduleScope, boolean complete) {
        public ClassesDiscovery {
            outputs = List.copyOf(outputs);
            moduleDirectories = moduleDirectories.stream()
                    .map(path -> path.toAbsolutePath().normalize()).distinct().toList();
        }

        List<Path> classesDirectories() {
            return outputs.stream().map(CompiledOutput::directory).toList();
        }
    }

    private ProjectLayout() {}

    public static List<Path> findClassesDirs(Path root, boolean refreshGradleClasspath) {
        return discoverClassesDirs(root, refreshGradleClasspath).classesDirectories();
    }

    public static ClassesDiscovery discoverClassesDirs(Path root, boolean refreshGradleClasspath) {
        BuildSystem buildSystem = BuildSystem.detect(root);
        if (buildSystem == BuildSystem.MAVEN) {
            MavenProjectDiscovery.Discovery discovery = MavenProjectDiscovery.discover(root);
            Map<Path, CompiledOutput> result = new java.util.LinkedHashMap<>();
            for (Path module : discovery.moduleDirectories()) {
                addOutput(result, module.resolve("target/classes"), module, "main");
                addOutput(result, module.resolve("target/test-classes"), module, "test");
            }
            if (!discovery.complete()) {
                for (Path path : scanClassesDirs(root, ProjectLayout::isMavenClassesDir)) {
                    Path module = path.getParent().getParent();
                    addOutput(result, path, module,
                            path.endsWith("target/test-classes") ? "test" : "main");
                }
            }
            return new ClassesDiscovery(
                    List.copyOf(result.values()), discovery.moduleDirectories(),
                    "maven_reactor", discovery.complete());
        }

        GradleProjectDiscovery.Discovery discovery = refreshGradleClasspath
                ? GradleProjectDiscovery.discoverAndWriteClasspath(root)
                : GradleProjectDiscovery.discover(root);
        Map<Path, CompiledOutput> result = new java.util.LinkedHashMap<>();
        for (Path path : discovery.classesDirectories()) {
            Path module = discovery.classDirectoryOwners().get(path);
            String sourceSet = discovery.classDirectorySourceSets().get(path);
            if (module != null && sourceSet != null) addOutput(result, path, module, sourceSet);
        }
        if (!discovery.complete()) {
            for (Path path : scanClassesDirs(root, ProjectLayout::isGradleClassesDir)) {
                Path module = org.treblereel.mcp.core.BuildSystem.GRADLE.moduleDir(path);
                addOutput(result, path, module, gradleSourceSet(path));
            }
        }
        return new ClassesDiscovery(
                List.copyOf(result.values()), discovery.moduleDirectories(),
                "gradle_multiproject", discovery.complete());
    }

    public static List<Path> findSourceRoots(List<Path> moduleDirectories) {
        LinkedHashSet<Path> roots = new LinkedHashSet<>();
        for (Path module : moduleDirectories) {
            for (Path candidate : List.of(
                    module.resolve("src/main/java"),
                    module.resolve("src/main/kotlin"),
                    module.resolve("src/test/java"),
                    module.resolve("src/test/kotlin"),
                    module.resolve("target/generated-sources/annotations"),
                    module.resolve("target/generated-test-sources/test-annotations"),
                    module.resolve("build/generated/sources/annotationProcessor/java/main"),
                    module.resolve("build/generated/sources/annotationProcessor/java/test"),
                    module.resolve("build/generated/ksp/main/kotlin"),
                    module.resolve("build/generated/ksp/test/kotlin"))) {
                if (Files.isDirectory(candidate)) roots.add(candidate.toAbsolutePath().normalize());
            }
        }
        return List.copyOf(roots);
    }

    public static List<Path> findSourceRoots(Path root, List<Path> moduleDirectories) {
        LinkedHashSet<Path> roots = new LinkedHashSet<>(findSourceRoots(moduleDirectories));
        if (BuildSystem.detect(root) == BuildSystem.GRADLE) {
            GradleProjectDiscovery.discover(root).sourceRoots().stream()
                    .filter(Files::isDirectory).forEach(roots::add);
        }
        return List.copyOf(roots);
    }

    static List<Path> findIndexInputRoots(Path root, List<CompiledOutput> outputs) {
        var modules = outputs.stream().map(CompiledOutput::moduleDirectory).distinct().toList();
        var roots = new java.util.LinkedHashSet<>(findSourceRoots(root, modules));
        for (Path module : modules) {
            roots.add(module.resolve("src"));
            roots.add(module.resolve("src/main/resources"));
            roots.add(module.resolve("src/test/resources"));
        }
        for (var output : outputs) roots.add(output.moduleDirectory().resolve("src")
                .resolve(output.sourceSet()).resolve("resources"));
        for (Path module : modules) {
            Path captures = module.resolve(BuildSystem.detect(root) == BuildSystem.MAVEN ? "target" : "build");
            if (!Files.isDirectory(captures)) continue;
            try (var files = Files.list(captures)) {
                for (Path file : files.filter(path -> path.getFileName().toString().matches("quill-(java|kotlin)-[A-Za-z0-9._-]+\\.properties")).toList()) {
                    if (Files.size(file) > 4 * 1024 * 1024) throw new IllegalStateException("Compiler capture exceeds 4 MiB: " + file);
                    var values = new java.util.Properties();
                    try (var reader = Files.newBufferedReader(file)) { values.load(reader); }
                    for (String prefix : List.of("sourceRoot", "compilationRoot")) {
                        int count = Integer.parseInt(values.getProperty(prefix + ".count", "0"));
                        if (count < 0 || count > 4096) throw new IllegalStateException("Invalid captured root count in " + file);
                        for (int i = 0; i < count; i++) {
                            String value = values.getProperty(prefix + (prefix.equals("sourceRoot") ? "." : ".path.") + i);
                            if (value == null) throw new IllegalStateException("Missing captured source root in " + file);
                            Path path = Path.of(value).toAbsolutePath().normalize();
                            if (!path.startsWith(root.toAbsolutePath().normalize())) continue;
                            roots.add(path);
                            if (path.getFileName().toString().equals("java") || path.getFileName().toString().equals("kotlin"))
                                roots.add(path.getParent().resolve("resources"));
                        }
                    }
                }
            } catch (java.io.IOException invalid) { throw new IllegalStateException("Cannot read captured source roots for " + module, invalid); }
        }
        return List.copyOf(roots);
    }

    public static String computeStateFingerprint(Path root, List<Path> classesDirs) {
        return computeStateFingerprint(
                root, classesDirs, ClassFileSnapshot.fingerprint(classesDirs));
    }

    public static List<Path> staleTestOutputModules(List<CompiledOutput> outputs) {
        List<Path> stale = new java.util.ArrayList<>();
        Map<Path, List<CompiledOutput>> byModule = outputs.stream()
                .filter(output -> output.sourceSet().equals("test"))
                .collect(java.util.stream.Collectors.groupingBy(
                        CompiledOutput::moduleDirectory, java.util.LinkedHashMap::new,
                        java.util.stream.Collectors.toList()));
        for (var entry : byModule.entrySet()) {
            var compilation = CompiledOutputInspector.compilation(entry.getKey(), "test", entry.getValue().stream().map(CompiledOutput::directory).toList());
            if (compilation != null) {
                if (!compilation.path("status").asText().equals("matching")) stale.add(entry.getKey());
                continue;
            }
            long newestSource = Math.max(latestModified(entry.getKey().resolve("src/test/java")),
                    latestModified(entry.getKey().resolve("src/test/kotlin")));
            long newestClass = entry.getValue().stream()
                    .mapToLong(output -> latestModified(output.directory())).max().orElse(0);
            if (newestSource > newestClass) stale.add(entry.getKey());
        }
        return List.copyOf(stale);
    }

    public static boolean hasTestSources(Path module) {
        for (Path directory : List.of(
                module.resolve("src/test/java"),
                module.resolve("src/test/kotlin"),
                module.resolve("target/generated-test-sources"),
                module.resolve("build/generated/sources/annotationProcessor/java/test"),
                module.resolve("build/generated/ksp/test/kotlin"))) {
            if (containsSourceFiles(directory)) return true;
        }
        return false;
    }

    public static String computeStateFingerprint(
            Path root, List<Path> classesDirs, String classContentFingerprint) {
        return computeStateFingerprint(root, classesDirs, classContentFingerprint, GitAnalyzer.resolveHead(root));
    }

    static String computeStateFingerprint(Path root, List<Path> classesDirs,
            String classContentFingerprint, String head) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            BuildSystem buildSystem = BuildSystem.detect(root);
            Map<Path, Path> owners =
                    DependencyIndexer.mapClassDirectoriesToModules(root, buildSystem, classesDirs);
            updateDigest(digest, "head", head);
            updateDigest(digest, "build",
                    DependencyIndexer.buildFingerprint(root, buildSystem, owners.values()));
            updateDigest(digest, "classFiles", classContentFingerprint);
            updateDigest(digest, "generatedBytecode", org.treblereel.mcp.core.GeneratedBytecodeScanner.fingerprint(
                    owners.values().stream().distinct().toList()));

            Map<Path, List<Path>> outputsByModule = classesDirs.stream()
                    .map(path -> path.toAbsolutePath().normalize())
                    .filter(owners::containsKey)
                    .collect(java.util.stream.Collectors.groupingBy(
                            owners::get, java.util.LinkedHashMap::new,
                            java.util.stream.Collectors.toList()));
            for (Path classesDir : classesDirs.stream().map(path -> path.toAbsolutePath().normalize())
                    .filter(path -> !owners.containsKey(path)).sorted().toList()) {
                updateDigest(digest, "classpathMissing", classesDir.toString());
            }
            for (var entry : outputsByModule.entrySet().stream()
                    .sorted(Map.Entry.comparingByKey()).toList()) {
                Path moduleDir = entry.getKey();
                Path classpathFile = buildSystem.classpathFile(moduleDir);
                updateClasspathIdentity(digest, root, classpathFile, "classpathMissing", moduleDir);
                if (buildSystem == BuildSystem.GRADLE) {
                    updateClasspathIdentity(digest, root, moduleDir.resolve("build/quill-source-set-classpath.txt"),
                            "sourceSetClasspathMissing", moduleDir);
                }
                if (entry.getValue().stream().anyMatch(ProjectLayout::isTestOutputDirectory)) {
                    updateClasspathIdentity(digest, root, buildSystem.testClasspathFile(moduleDir),
                            "testClasspathMissing", moduleDir);
                }
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException("SHA-256 is not available", error);
        }
    }

    private static List<Path> scanClassesDirs(Path root, Predicate<Path> outputDirectory) {
        try (Stream<Path> walk = Files.walk(root)) {
            return walk.filter(Files::isDirectory)
                    .filter(outputDirectory)
                    .filter(path -> !hasPathSegment(path, ".gradle"))
                    .filter(path -> !hasPathSegment(path, "buildSrc"))
                    .filter(ProjectLayout::containsClassFiles)
                    .toList();
        } catch (IOException error) {
            return List.of();
        }
    }

    private static boolean containsClassFiles(Path directory) {
        if (!Files.isDirectory(directory)) return false;
        try (Stream<Path> classFiles = Files.walk(directory)) {
            return classFiles.anyMatch(file -> file.toString().endsWith(".class"));
        } catch (IOException error) {
            return false;
        }
    }

    private static long latestModified(Path directory) {
        if (!Files.isDirectory(directory)) return 0;
        try (Stream<Path> files = Files.walk(directory)) {
            return files.filter(Files::isRegularFile).mapToLong(file -> {
                try {
                    return Files.getLastModifiedTime(file).toMillis();
                } catch (IOException ignored) {
                    return 0;
                }
            }).max().orElse(0);
        } catch (IOException ignored) {
            return 0;
        }
    }

    private static boolean containsSourceFiles(Path directory) {
        if (!Files.isDirectory(directory)) return false;
        try (Stream<Path> files = Files.walk(directory)) {
            return files.filter(Files::isRegularFile).anyMatch(file -> {
                String name = file.getFileName().toString();
                return name.endsWith(".java") || name.endsWith(".kt");
            });
        } catch (IOException ignored) {
            return false;
        }
    }

    private static boolean hasPathSegment(Path path, String segment) {
        for (Path part : path) {
            if (part.toString().equals(segment)) return true;
        }
        return false;
    }

    private static void addOutput(Map<Path, CompiledOutput> outputs, Path directory,
            Path module, String sourceSet) {
        if (!containsClassFiles(directory)) return;
        CompiledOutput output = new CompiledOutput(directory, module, sourceSet);
        outputs.putIfAbsent(output.directory(), output);
    }

    private static boolean isMavenClassesDir(Path path) {
        return path.endsWith("target/classes") || path.endsWith("target/test-classes");
    }

    private static boolean isGradleClassesDir(Path path) {
        Path relative;
        try {
            relative = path.toAbsolutePath().normalize();
        } catch (RuntimeException error) {
            QuillLog.swallowed(error);
            return false;
        }
        for (int i = 0; i + 3 < relative.getNameCount(); i++) {
            if (relative.getName(i).toString().equals("build")
                    && relative.getName(i + 1).toString().equals("classes")
                    && (relative.getName(i + 3).toString().equals("main")
                        || relative.getName(i + 3).toString().equals("test"))) {
                return i + 4 == relative.getNameCount();
            }
        }
        return false;
    }

    private static String gradleSourceSet(Path path) {
        return path.getFileName().toString().equals("test") ? "test" : "main";
    }

    private static boolean isTestOutputDirectory(Path path) {
        return path.endsWith("target/test-classes")
                || path.getFileName() != null && path.getFileName().toString().equals("test")
                        && path.toString().contains("build" + java.io.File.separator + "classes");
    }

    private static void updateClasspathIdentity(MessageDigest digest, Path root, Path classpathFile,
            String missingKey, Path moduleDir) {
        if (!Files.isRegularFile(classpathFile)) {
            updateDigest(digest, missingKey, moduleDir.toString());
            return;
        }
        // By content: Quill processes regenerate these files with the same entries, and a new mtime
        // alone discarded a concurrent update's staged index. The jars keep size and mtime.
        updateFileContent(digest, root, classpathFile);
        for (Path jar : DependencyIndexer.parseClasspathFile(classpathFile).stream()
                .map(path -> path.toAbsolutePath().normalize()).sorted().toList()) {
            updateFileIdentity(digest, root, jar);
        }
    }

    private static void updateFileContent(MessageDigest digest, Path base, Path file) {
        Path normalized = file.toAbsolutePath().normalize();
        Path normalizedBase = base.toAbsolutePath().normalize();
        String name = normalized.startsWith(normalizedBase)
                ? normalizedBase.relativize(normalized).toString() : normalized.toString();
        updateDigest(digest, "file", name);
        try {
            updateDigest(digest, "content",
                    HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                            .digest(Files.readAllBytes(normalized))));
        } catch (IOException | NoSuchAlgorithmException error) {
            updateDigest(digest, "missing", normalized.toString());
        }
    }

    private static void updateFileIdentity(MessageDigest digest, Path base, Path file) {
        Path normalized = file.toAbsolutePath().normalize();
        try {
            Path normalizedBase = base.toAbsolutePath().normalize();
            String name = normalized.startsWith(normalizedBase)
                    ? normalizedBase.relativize(normalized).toString() : normalized.toString();
            updateDigest(digest, "file", name);
            updateDigest(digest, "size", Long.toString(Files.size(normalized)));
            updateDigest(digest, "mtime",
                    Long.toString(Files.getLastModifiedTime(normalized).toMillis()));
        } catch (IOException error) {
            updateDigest(digest, "missing", normalized.toString());
        }
    }

    private static void updateDigest(MessageDigest digest, String key, String value) {
        digest.update(key.getBytes(StandardCharsets.UTF_8));
        digest.update((byte) '=');
        if (value != null) digest.update(value.getBytes(StandardCharsets.UTF_8));
        digest.update((byte) 0);
    }
}

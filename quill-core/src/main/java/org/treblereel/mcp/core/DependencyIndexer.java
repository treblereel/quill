package org.treblereel.mcp.core;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.zip.ZipFile;
import org.jboss.jandex.CompositeIndex;
import org.jboss.jandex.Index;
import org.jboss.jandex.IndexReader;
import org.jboss.jandex.IndexView;
import org.jboss.jandex.IndexWriter;
import org.jboss.jandex.Indexer;
import org.treblereel.mcp.diagnostics.QuillLog;

public final class DependencyIndexer {

    private static final String CACHE_FORMAT = "quill-jandex-cache-v4";
    private static final String CACHE_DIRECTORY = "dependencies";
    private static final String CACHE_DIRECTORY_PROPERTY = "quill.cache.dir";
    private static final String CACHE_DIRECTORY_ENV = "QUILL_CACHE_DIR";
    private static final int MAX_SHARED_CACHE_ENTRIES = 16;
    private static final long MAX_SHARED_CACHE_BYTES = 512L * 1024 * 1024;
    private static final String FAILURE_CACHE_FORMAT = "quill-classpath-failure-v1";
    private static final String FAILURE_CACHE_FILE = "quill-classpath.failed";
    static final Duration GENERATION_FAILURE_BACKOFF = Duration.ofMinutes(5);
    private static final int MAX_INDEXING_SHARDS = 8;
    private static final long MEMORY_BUDGET_PER_WORKER = 256L * 1024 * 1024;
    private static final String WORKERS_ENV = "QUILL_DEPENDENCY_WORKERS";

    /**
     * Serializing the cache takes about half as long as indexing the JARs, and nothing in the
     * current run reads it, so it runs beside the rest of indexing. Tests replace it to hold
     * writes.
     */
    static volatile java.util.concurrent.Executor cacheWriter =
            Executors.newSingleThreadExecutor(
                    task -> {
                        Thread thread = new Thread(task, "quill-dependency-cache-write");
                        thread.setDaemon(true);
                        return thread;
                    });

    private static final Map<String, java.util.concurrent.CompletableFuture<Void>> PENDING_WRITES =
            new java.util.concurrent.ConcurrentHashMap<>();

    private DependencyIndexer() {}

    /**
     * Blocks until every cache file this process started writing is published or abandoned. A
     * process must call it before exiting, or a daemon writer dies mid-file and the cache is lost.
     *
     * @return milliseconds spent waiting
     */
    public static long awaitPendingCacheWrites() {
        long startedAt = System.nanoTime();
        for (var pending : List.copyOf(PENDING_WRITES.values())) awaitWrite(pending);
        return elapsedMillis(startedAt);
    }

    private static void awaitWrite(java.util.concurrent.CompletableFuture<Void> pending) {
        try {
            pending.join();
        } catch (RuntimeException failed) {
            // writeCachedIndex already treats the cache as optional; a failed write is a miss.
            QuillLog.swallowed(failed);
        }
    }

    private static void writeCachedIndexLater(String fingerprint, ShardedIndex index) {
        if (fingerprint == null) return;
        // Resolved now: where the cache is configured when indexing runs, not when the write does.
        Path cache = dependencyCachePath(fingerprint);
        var write =
                java.util.concurrent.CompletableFuture.runAsync(
                        () -> writeCachedIndex(fingerprint, cache, index), cacheWriter);
        PENDING_WRITES.put(fingerprint, write);
        write.whenComplete((ignored, failure) -> PENDING_WRITES.remove(fingerprint, write));
    }

    public enum Status {
        COMPLETE,
        DEGRADED,
        UNAVAILABLE
    }

    public record DependencyIndexResult(
            IndexView index,
            Status status,
            String detail,
            Map<String, Long> timings,
            List<Path> jars) {
        public DependencyIndexResult(IndexView index, Status status, String detail) {
            this(index, status, detail, Map.of(), List.of());
        }

        public DependencyIndexResult {
            timings = Collections.unmodifiableMap(new LinkedHashMap<>(timings));
            jars = List.copyOf(jars);
        }
    }

    static final class ShardedIndex {
        private final List<Index> shards;
        private final IndexView view;

        ShardedIndex(List<Index> shards) {
            this.shards = List.copyOf(shards);
            List<IndexView> views = new ArrayList<>(shards);
            this.view = shards.size() == 1 ? shards.getFirst() : CompositeIndex.create(views);
        }

        List<Index> shards() {
            return shards;
        }

        IndexView view() {
            return view;
        }
    }

    private record ClasspathRead(List<Path> jars, int missingJars, boolean readable) {}

    record ClasspathGenerationResult(boolean successful, String detail) {
        static ClasspathGenerationResult success() {
            return new ClasspathGenerationResult(true, "");
        }

        static ClasspathGenerationResult failure(String detail) {
            return new ClasspathGenerationResult(false, detail);
        }
    }

    private record GenerationFailure(String detail) {}

    private record BuildInputSnapshot(String fingerprint) {}

    @FunctionalInterface
    interface ClasspathGenerator {
        ClasspathGenerationResult generate(Path projectRoot, BuildSystem buildSystem);
    }

    public static DependencyIndexResult buildDependencyIndex(
            Path projectRoot, List<Path> classesDirs) {
        return buildDependencyIndex(
                projectRoot,
                classesDirs,
                Map.of(),
                DependencyIndexer::generateClasspathFilesDetailed,
                System.currentTimeMillis());
    }

    public static DependencyIndexResult buildDependencyIndex(
            Path projectRoot, List<Path> classesDirs, Map<Path, String> classDirectorySourceSets) {
        return buildDependencyIndex(
                projectRoot,
                classesDirs,
                classDirectorySourceSets,
                DependencyIndexer::generateClasspathFilesDetailed,
                System.currentTimeMillis());
    }

    /**
     * The dependency classpath of a project, resolved before its jars are indexed. {@code detail}
     * is null for a complete classpath with jars: its detail says how {@link #index} loaded them.
     */
    public record Classpath(
            Status status, String detail, List<Path> jars, Map<String, Long> timings) {}

    public static Classpath resolveClasspath(
            Path projectRoot, List<Path> classesDirs, Map<Path, String> classDirectorySourceSets) {
        return resolveClasspath(
                projectRoot,
                classesDirs,
                classDirectorySourceSets,
                DependencyIndexer::generateClasspathFilesDetailed,
                System.currentTimeMillis());
    }

    static DependencyIndexResult buildDependencyIndex(
            Path projectRoot,
            List<Path> classesDirs,
            ClasspathGenerator generator,
            long nowMillis) {
        return buildDependencyIndex(projectRoot, classesDirs, Map.of(), generator, nowMillis);
    }

    static DependencyIndexResult buildDependencyIndex(
            Path projectRoot,
            List<Path> classesDirs,
            Map<Path, String> classDirectorySourceSets,
            ClasspathGenerator generator,
            long nowMillis) {
        return index(
                resolveClasspath(
                        projectRoot, classesDirs, classDirectorySourceSets, generator, nowMillis));
    }

    static Classpath resolveClasspath(
            Path projectRoot,
            List<Path> classesDirs,
            Map<Path, String> classDirectorySourceSets,
            ClasspathGenerator generator,
            long nowMillis) {
        Map<String, Long> timings = new LinkedHashMap<>();
        timings.put("dependency_classpath", 0L);
        timings.put("dependency_cache_read", 0L);
        timings.put("dependency_jar_index", 0L);
        timings.put("dependency_cache_write", 0L);
        long classpathStartedAt = System.nanoTime();
        BuildSystem buildSystem = detectBuildSystem(projectRoot, classesDirs);
        Map<Path, Path> classDirectoryOwners =
                mapClassDirectoriesToModules(projectRoot, buildSystem, classesDirs);
        Set<Path> moduleDirs = new LinkedHashSet<>(classDirectoryOwners.values());
        Set<Path> testOutputModules =
                classDirectoryOwners.entrySet().stream()
                        .filter(
                                entry ->
                                        "test".equals(classDirectorySourceSets.get(entry.getKey()))
                                                || isTestClassesDirectory(entry.getKey()))
                        .map(Map.Entry::getValue)
                        .collect(java.util.stream.Collectors.toCollection(LinkedHashSet::new));
        Set<Path> additionalOutputModules =
                classDirectoryOwners.entrySet().stream()
                        .filter(
                                entry -> {
                                    String sourceSet = classDirectorySourceSets.get(entry.getKey());
                                    return sourceSet != null
                                            && !sourceSet.equals("main")
                                            && !sourceSet.equals("test");
                                })
                        .map(Map.Entry::getValue)
                        .collect(java.util.stream.Collectors.toSet());
        BuildInputSnapshot buildInputs = buildInputSnapshot(projectRoot, buildSystem, moduleDirs);
        String buildFingerprint = buildInputs.fingerprint();
        boolean anyStale = false;
        for (Path moduleDir : moduleDirs) {
            if (isStale(moduleDir, buildSystem, buildFingerprint)
                    || buildSystem == BuildSystem.GRADLE
                            && additionalOutputModules.contains(moduleDir)
                            && !Files.isRegularFile(
                                    moduleDir.resolve("build/quill-source-set-classpath.txt"))) {
                anyStale = true;
                break;
            }
        }

        String generationIssue = null;
        if (anyStale) {
            GenerationFailure cachedFailure =
                    readGenerationFailure(projectRoot, buildSystem, buildFingerprint, nowMillis);
            if (cachedFailure != null) {
                generationIssue =
                        cachedFailure.detail()
                                + "; retry suppressed for unchanged build files for up to "
                                + GENERATION_FAILURE_BACKOFF.toMinutes()
                                + " minutes";
            } else {
                ClasspathGenerationResult generated = generator.generate(projectRoot, buildSystem);
                if (generated.successful()) {
                    deleteGenerationFailure(projectRoot, buildSystem);
                } else {
                    generationIssue = generated.detail();
                    if (!Thread.currentThread().isInterrupted()) {
                        writeGenerationFailure(
                                projectRoot,
                                buildSystem,
                                buildFingerprint,
                                nowMillis,
                                generationIssue);
                    }
                }
            }
        }

        Set<Path> jars = new LinkedHashSet<>();
        int modulesResolved = 0;
        int missingJars = 0;
        for (Path moduleDir : moduleDirs) {
            Path cpFile = buildSystem.classpathFile(moduleDir);
            if (Files.exists(cpFile)) {
                ClasspathRead classpath = readClasspathFile(cpFile);
                jars.addAll(classpath.jars());
                missingJars += classpath.missingJars();
                if (classpath.readable()) modulesResolved++;
                if (generationIssue == null && classpath.readable()) {
                    writeFingerprint(moduleDir, buildSystem, buildFingerprint);
                }
            }
            if (buildSystem == BuildSystem.GRADLE) {
                Path additionalClasspath =
                        moduleDir.resolve("build/quill-source-set-classpath.txt");
                if (Files.exists(additionalClasspath)) {
                    ClasspathRead additional = readClasspathFile(additionalClasspath);
                    jars.addAll(additional.jars());
                    missingJars += additional.missingJars();
                    if (!additional.readable() && generationIssue == null)
                        generationIssue = "unreadable Gradle source-set classpath for " + moduleDir;
                } else if (additionalOutputModules.contains(moduleDir) && generationIssue == null) {
                    generationIssue = "missing Gradle source-set classpath for " + moduleDir;
                }
            }
            if (testOutputModules.contains(moduleDir)) {
                Path testClasspathFile = buildSystem.testClasspathFile(moduleDir);
                if (Files.exists(testClasspathFile)) {
                    ClasspathRead testClasspath = readClasspathFile(testClasspathFile);
                    jars.addAll(testClasspath.jars());
                    missingJars += testClasspath.missingJars();
                }
            }
        }
        timings.put("dependency_classpath", elapsedMillis(classpathStartedAt));

        if (modulesResolved == 0) {
            String detail = generationIssue != null ? generationIssue : "no classpath files found";
            return new Classpath(Status.UNAVAILABLE, detail, List.of(), timings);
        }
        boolean degraded =
                generationIssue != null || modulesResolved < moduleDirs.size() || missingJars > 0;
        String detail =
                degraded
                        ? dependencyDetail(
                                generationIssue, modulesResolved, moduleDirs.size(), missingJars)
                        : jars.isEmpty() ? "no dependency JARs in classpath" : null;
        return new Classpath(
                degraded ? Status.DEGRADED : Status.COMPLETE, detail, List.copyOf(jars), timings);
    }

    /** Loads the dependency index of a resolved classpath from the cache, or indexes its jars. */
    public static DependencyIndexResult index(Classpath classpath) {
        Map<String, Long> timings = new LinkedHashMap<>(classpath.timings());
        if (classpath.status() == Status.UNAVAILABLE || classpath.jars().isEmpty())
            return new DependencyIndexResult(
                    null, classpath.status(), classpath.detail(), timings, List.of());
        Set<Path> jars = new LinkedHashSet<>(classpath.jars());
        long cacheReadStartedAt = System.nanoTime();
        String cacheFingerprint = dependencyCacheFingerprint(jars);
        ShardedIndex index = readCachedIndex(cacheFingerprint);
        timings.put("dependency_cache_read", elapsedMillis(cacheReadStartedAt));
        boolean cacheHit = index != null;
        if (cacheHit) {
            QuillLog.info("Reusing dependency index for " + jars.size() + " JARs...");
        } else {
            // A cancelled read looks like a miss; indexing every jar then would be wasted work.
            if (Thread.currentThread().isInterrupted())
                throw new java.util.concurrent.CancellationException("dependency index cancelled");
            QuillLog.info("Indexing " + jars.size() + " dependency JARs...");
            long jarIndexStartedAt = System.nanoTime();
            index = indexJars(jars);
            timings.put("dependency_jar_index", elapsedMillis(jarIndexStartedAt));
            long cacheWriteStartedAt = System.nanoTime();
            writeCachedIndexLater(cacheFingerprint, index);
            timings.put("dependency_cache_write", elapsedMillis(cacheWriteStartedAt));
        }

        if (classpath.status() == Status.DEGRADED)
            return new DependencyIndexResult(
                    index.view(), Status.DEGRADED, classpath.detail(), timings, List.copyOf(jars));

        return new DependencyIndexResult(
                index.view(),
                Status.COMPLETE,
                jars.size() + (cacheHit ? " JARs loaded from cache" : " JARs indexed"),
                timings,
                List.copyOf(jars));
    }

    private static boolean isTestClassesDirectory(Path directory) {
        String normalized = directory.toAbsolutePath().normalize().toString().replace('\\', '/');
        return normalized.endsWith("/target/test-classes")
                || normalized.matches(".*/build/classes/[^/]+/test");
    }

    private static long elapsedMillis(long startedAtNanos) {
        return Math.max(0, (System.nanoTime() - startedAtNanos) / 1_000_000);
    }

    private static String dependencyDetail(
            String generationIssue, int modulesResolved, int moduleCount, int missingJars) {
        List<String> reasons = new ArrayList<>();
        if (generationIssue != null) reasons.add(generationIssue + "; using cached data");
        if (modulesResolved < moduleCount) {
            reasons.add(modulesResolved + "/" + moduleCount + " modules resolved");
        }
        if (missingJars > 0) reasons.add(missingJars + " classpath JARs missing");
        return String.join("; ", reasons);
    }

    public static Map<Path, Path> mapClassDirectoriesToModules(
            Path projectRoot, BuildSystem buildSystem, List<Path> classesDirs) {
        Map<Path, Path> result = new LinkedHashMap<>();
        List<Path> unresolved = new ArrayList<>();
        for (Path classesDir : classesDirs) {
            Path normalized = classesDir.toAbsolutePath().normalize();
            try {
                result.put(normalized, buildSystem.moduleDir(normalized));
            } catch (IllegalArgumentException e) {
                unresolved.add(normalized);
            }
        }

        if (buildSystem == BuildSystem.GRADLE && !unresolved.isEmpty()) {
            GradleProjectDiscovery.Discovery discovery =
                    GradleProjectDiscovery.discover(projectRoot);
            for (Path classesDir : unresolved) {
                Path module = discovery.classDirectoryOwners().get(classesDir);
                if (module != null) result.put(classesDir, module);
            }
        }
        return Collections.unmodifiableMap(new LinkedHashMap<>(result));
    }

    static boolean isStale(Path moduleDir) {
        BuildSystem buildSystem;
        try {
            buildSystem = BuildSystem.detect(moduleDir);
        } catch (IllegalArgumentException ignored) {
            buildSystem =
                    Files.isDirectory(moduleDir.resolve("build"))
                            ? BuildSystem.GRADLE
                            : BuildSystem.MAVEN;
        }
        BuildInputSnapshot buildInputs = buildInputSnapshot(moduleDir, buildSystem, List.of());
        return isStale(moduleDir, buildSystem, buildInputs.fingerprint());
    }

    private static boolean isStale(
            Path moduleDir, BuildSystem buildSystem, String expectedFingerprint) {
        Path cpFile = buildSystem.classpathFile(moduleDir);
        if (!Files.exists(cpFile)) return true;
        if (buildSystem == BuildSystem.MAVEN
                && (Files.isDirectory(moduleDir.resolve("src/main/kotlin"))
                        || Files.isDirectory(moduleDir.resolve("src/test/kotlin")))
                && (!Files.isRegularFile(moduleDir.resolve("target/quill-kotlin-main.properties"))
                        || !Files.isRegularFile(
                                moduleDir.resolve("target/quill-kotlin-test.properties"))))
            return true;

        Path fingerprintFile = buildSystem.classpathFingerprintFile(moduleDir);
        try {
            if (!Files.exists(fingerprintFile)) return true;
            return !Files.readString(fingerprintFile).trim().equals(expectedFingerprint);
        } catch (IOException e) {
            return true;
        }
    }

    public static String pomFingerprint(Path projectRoot) {
        return buildFingerprint(projectRoot);
    }

    public static String buildFingerprint(Path projectRoot) {
        return buildFingerprint(projectRoot, BuildSystem.detect(projectRoot));
    }

    static String buildFingerprint(Path projectRoot, BuildSystem buildSystem) {
        return buildFingerprint(projectRoot, buildSystem, List.of());
    }

    public static String buildFingerprint(
            Path projectRoot, BuildSystem buildSystem, Collection<Path> moduleDirectories) {
        return buildInputSnapshot(projectRoot, buildSystem, moduleDirectories).fingerprint();
    }

    private static BuildInputSnapshot buildInputSnapshot(
            Path projectRoot, BuildSystem buildSystem, Collection<Path> moduleDirectories) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            for (Path buildFile : buildFiles(projectRoot, buildSystem, moduleDirectories)) {
                digest.update(
                        buildFile
                                .toAbsolutePath()
                                .normalize()
                                .toString()
                                .getBytes(java.nio.charset.StandardCharsets.UTF_8));
                digest.update((byte) 0);
                try {
                    digest.update(Files.readAllBytes(buildFile));
                } catch (IOException e) {
                    digest.update((byte) 1);
                }
                digest.update((byte) 0);
            }
            return new BuildInputSnapshot(HexFormat.of().formatHex(digest.digest()));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is not available", e);
        }
    }

    private static List<Path> buildFiles(
            Path projectRoot, BuildSystem buildSystem, Collection<Path> moduleDirectories) {
        Set<Path> files = new LinkedHashSet<>();
        Path normalizedRoot = projectRoot.toAbsolutePath().normalize();
        Set<Path> scanRoots = new LinkedHashSet<>();
        scanRoots.add(normalizedRoot);
        moduleDirectories.stream()
                .map(path -> path.toAbsolutePath().normalize())
                .forEach(scanRoots::add);
        List<Path> independentScanRoots = new ArrayList<>();
        for (Path candidate : scanRoots) {
            if (independentScanRoots.stream().noneMatch(candidate::startsWith)) {
                independentScanRoots.removeIf(existing -> existing.startsWith(candidate));
                independentScanRoots.add(candidate);
            }
        }
        IgnoredTrees ignored = IgnoredTrees.of(normalizedRoot);
        for (Path scanRoot : independentScanRoots) {
            if (Files.isDirectory(scanRoot)) {
                try {
                    Files.walkFileTree(
                            scanRoot,
                            new SimpleFileVisitor<>() {
                                @Override
                                public FileVisitResult preVisitDirectory(
                                        Path directory, BasicFileAttributes attributes) {
                                    if (!directory.equals(scanRoot)
                                            && (isBuildOutputDirectory(directory)
                                                    || SourceFileHashes.excludedDirectory(directory)
                                                    || ignored.ignored(directory))) {
                                        return FileVisitResult.SKIP_SUBTREE;
                                    }
                                    return FileVisitResult.CONTINUE;
                                }

                                @Override
                                public FileVisitResult visitFile(
                                        Path file, BasicFileAttributes attributes) {
                                    if (attributes.isRegularFile()
                                            && isBuildFile(file, buildSystem)) {
                                        files.add(file.toAbsolutePath().normalize());
                                    }
                                    return FileVisitResult.CONTINUE;
                                }
                            });
                } catch (IOException e) {
                    // Ancestor build files collected below still provide a stable fallback.
                }
            }
        }

        Path current = normalizedRoot;
        while (current != null) {
            for (String name :
                    buildSystem == BuildSystem.MAVEN
                            ? List.of("pom.xml")
                            : List.of(
                                    "settings.gradle",
                                    "settings.gradle.kts",
                                    "build.gradle",
                                    "build.gradle.kts",
                                    "gradle.properties")) {
                Path candidate = current.resolve(name);
                if (Files.isRegularFile(candidate))
                    files.add(candidate.toAbsolutePath().normalize());
            }
            current = current.getParent();
        }
        return files.stream().sorted().toList();
    }

    private static boolean isBuildFile(Path path, BuildSystem buildSystem) {
        String name = path.getFileName().toString();
        if (buildSystem == BuildSystem.MAVEN) return name.equals("pom.xml");
        if (path.toString().contains(File.separator + "buildSrc" + File.separator)) {
            return Files.isRegularFile(path);
        }
        return name.equals("settings.gradle")
                || name.equals("settings.gradle.kts")
                || name.equals("build.gradle")
                || name.equals("build.gradle.kts")
                || name.equals("gradle.properties")
                || name.equals("libs.versions.toml")
                || name.equals("gradle-wrapper.properties");
    }

    private static boolean isBuildOutputDirectory(Path directory) {
        String name = directory.getFileName().toString();
        return name.equals("target") || name.equals("build") || name.equals(".gradle");
    }

    static void writeFingerprint(Path moduleDir, BuildSystem buildSystem, String fingerprint) {
        Path file = buildSystem.classpathFingerprintFile(moduleDir);
        try {
            // Quill servers watch build outputs; rewriting the same fingerprint would wake them
            // all.
            if (Files.isRegularFile(file) && Files.readString(file).trim().equals(fingerprint))
                return;
            Files.writeString(file, fingerprint);
        } catch (IOException e) {
            QuillLog.warn(
                    "could not persist dependency classpath fingerprint for "
                            + moduleDir
                            + ": "
                            + e.getMessage());
        }
    }

    static boolean generateClasspathFiles(Path projectRoot) {
        BuildSystem buildSystem;
        try {
            buildSystem = BuildSystem.detect(projectRoot);
        } catch (IllegalArgumentException ignored) {
            buildSystem = BuildSystem.MAVEN;
        }
        return generateClasspathFilesDetailed(projectRoot, buildSystem).successful();
    }

    private static BuildSystem detectBuildSystem(Path projectRoot, List<Path> classesDirs) {
        try {
            return BuildSystem.detect(projectRoot);
        } catch (IllegalArgumentException ignored) {
            return classesDirs.stream()
                            .anyMatch(
                                    path ->
                                            path.toString()
                                                    .contains(
                                                            File.separator
                                                                    + "build"
                                                                    + File.separator
                                                                    + "classes"
                                                                    + File.separator))
                    ? BuildSystem.GRADLE
                    : BuildSystem.MAVEN;
        }
    }

    private static ClasspathGenerationResult generateClasspathFilesDetailed(
            Path projectRoot, BuildSystem buildSystem) {
        if (buildSystem == BuildSystem.GRADLE) {
            return generateGradleClasspathFiles(projectRoot)
                    ? ClasspathGenerationResult.success()
                    : ClasspathGenerationResult.failure(
                            "Gradle dependency classpath discovery failed");
        }
        // The effective POM also supplies Kotlin settings for single-module projects.
        return MavenClasspathResolver.generate(projectRoot);
    }

    private static boolean generateGradleClasspathFiles(Path projectRoot) {
        return GradleProjectDiscovery.discover(projectRoot, true).complete();
    }

    private static GenerationFailure readGenerationFailure(
            Path projectRoot, BuildSystem buildSystem, String expectedFingerprint, long nowMillis) {
        Path failureCache = generationFailurePath(projectRoot, buildSystem);
        if (!Files.isRegularFile(failureCache)) return null;
        try {
            List<String> lines = Files.readAllLines(failureCache, StandardCharsets.UTF_8);
            if (lines.size() != 4
                    || !FAILURE_CACHE_FORMAT.equals(lines.get(0))
                    || !expectedFingerprint.equals(lines.get(1))) {
                return null;
            }
            long failedAtMillis = Long.parseLong(lines.get(2));
            long ageMillis = nowMillis - failedAtMillis;
            if (ageMillis < 0 || ageMillis >= GENERATION_FAILURE_BACKOFF.toMillis()) {
                return null;
            }
            String detail =
                    new String(Base64.getDecoder().decode(lines.get(3)), StandardCharsets.UTF_8);
            return new GenerationFailure(detail);
        } catch (IOException | IllegalArgumentException ignored) {
            return null;
        }
    }

    private static void writeGenerationFailure(
            Path projectRoot,
            BuildSystem buildSystem,
            String fingerprint,
            long failedAtMillis,
            String detail) {
        Path failureCache = generationFailurePath(projectRoot, buildSystem);
        try {
            Files.createDirectories(failureCache.getParent());
            String encodedDetail =
                    Base64.getEncoder().encodeToString(detail.getBytes(StandardCharsets.UTF_8));
            Files.writeString(
                    failureCache,
                    FAILURE_CACHE_FORMAT
                            + "\n"
                            + fingerprint
                            + "\n"
                            + failedAtMillis
                            + "\n"
                            + encodedDetail
                            + "\n",
                    StandardCharsets.UTF_8);
        } catch (IOException ignored) {
            // The failure cache is optional; dependency discovery remains correct without it.
        }
    }

    private static void deleteGenerationFailure(Path projectRoot, BuildSystem buildSystem) {
        try {
            Files.deleteIfExists(generationFailurePath(projectRoot, buildSystem));
        } catch (IOException ignored) {
            // A stale marker is ignored after its fingerprint or backoff expires.
        }
    }

    static Path generationFailurePath(Path projectRoot, BuildSystem buildSystem) {
        return projectRoot
                .resolve(buildSystem == BuildSystem.MAVEN ? "target" : "build")
                .resolve(FAILURE_CACHE_FILE);
    }

    public static List<Path> parseClasspathFile(Path cpFile) {
        return readClasspathFile(cpFile).jars();
    }

    private static ClasspathRead readClasspathFile(Path cpFile) {
        try {
            String classpath = Files.readString(cpFile).trim();
            if (classpath.isEmpty()) return new ClasspathRead(List.of(), 0, true);
            List<Path> jars = new ArrayList<>();
            int missing = 0;
            for (String entry : classpath.split(File.pathSeparator)) {
                Path path = Path.of(entry);
                if (!path.toString().endsWith(".jar")) continue;
                if (Files.exists(path)) jars.add(path);
                else missing++;
            }
            return new ClasspathRead(List.copyOf(jars), missing, true);
        } catch (IOException e) {
            return new ClasspathRead(List.of(), 0, false);
        }
    }

    static ShardedIndex indexJars(Collection<Path> jars) {
        List<Path> orderedJars = List.copyOf(jars);
        if (orderedJars.isEmpty()) {
            return new ShardedIndex(List.of(indexJarBatch(List.of())));
        }

        int shardCount = workerCount(orderedJars.size());
        Map<Path, Set<String>> selectedClasses = selectClasspathClasses(orderedJars);
        if (shardCount == 1) {
            return new ShardedIndex(List.of(indexJarBatch(orderedJars, selectedClasses)));
        }

        List<List<Path>> batches = contiguousBatches(orderedJars, shardCount);
        ExecutorService executor = Executors.newFixedThreadPool(shardCount);
        try {
            List<Future<Index>> futures = new ArrayList<>(shardCount);
            for (List<Path> batch : batches) {
                futures.add(executor.submit(() -> indexJarBatch(batch, selectedClasses)));
            }
            List<Index> indexes = new ArrayList<>(shardCount);
            for (Future<Index> future : futures) indexes.add(future.get());
            return new ShardedIndex(indexes);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Dependency indexing was interrupted", e);
        } catch (ExecutionException e) {
            throw new IllegalStateException("Parallel dependency indexing failed", e.getCause());
        } finally {
            executor.shutdownNow();
        }
    }

    private static List<List<Path>> contiguousBatches(List<Path> jars, int batchCount) {
        List<List<Path>> batches = new ArrayList<>(batchCount);
        int baseSize = jars.size() / batchCount;
        int remainder = jars.size() % batchCount;
        int start = 0;
        for (int i = 0; i < batchCount; i++) {
            int size = baseSize + (i < remainder ? 1 : 0);
            batches.add(jars.subList(start, start + size));
            start += size;
        }
        return batches;
    }

    private static int workerCount(int tasks) {
        return workerCount(
                tasks,
                Runtime.getRuntime().availableProcessors(),
                Runtime.getRuntime().maxMemory(),
                System.getenv(WORKERS_ENV));
    }

    static int workerCount(int tasks, int processors, long maxMemory, String configured) {
        if (tasks <= 0) return 1;
        int taskLimit = Math.min(tasks, MAX_INDEXING_SHARDS);
        if (configured != null && !configured.isBlank()) {
            try {
                int requested = Integer.parseInt(configured.trim());
                if (requested > 0) return Math.min(taskLimit, requested);
            } catch (NumberFormatException ignored) {
                // Fall through to the safe adaptive default.
            }
        }
        int cpuLimit = Math.max(1, processors);
        long memoryLimit = Math.max(1L, maxMemory / MEMORY_BUDGET_PER_WORKER);
        return (int) Math.max(1L, Math.min(taskLimit, Math.min(cpuLimit, memoryLimit)));
    }

    private static Map<Path, Set<String>> selectClasspathClasses(List<Path> jars) {
        Set<String> claimed = new HashSet<>();
        Map<Path, Set<String>> selected = new LinkedHashMap<>();
        for (Path jar : jars) {
            Set<String> jarClasses = new HashSet<>();
            try (JarFile jf = openJar(jar);
                    var entries = jf.versionedStream()) {
                entries.filter(DependencyIndexer::isClassEntry)
                        .forEach(
                                entry -> {
                                    String name = entry.getName();
                                    // module-info.class has the same path in every modular JAR but
                                    // describes
                                    // a distinct named module, so classpath shadowing does not
                                    // apply to it.
                                    if (name.equals("module-info.class") || claimed.add(name)) {
                                        jarClasses.add(name);
                                    }
                                });
            } catch (IOException e) {
                // Keep the empty selection; the indexing pass will skip the unreadable JAR too.
            }
            selected.put(jar, Set.copyOf(jarClasses));
        }
        return Collections.unmodifiableMap(selected);
    }

    private static Index indexJarBatch(Collection<Path> jars) {
        return indexJarBatch(jars, selectClasspathClasses(List.copyOf(jars)));
    }

    private static Index indexJarBatch(
            Collection<Path> jars, Map<Path, Set<String>> selectedClasses) {
        Indexer indexer = new Indexer();
        for (Path jar : jars) {
            Set<String> selected = selectedClasses.getOrDefault(jar, Set.of());
            try (JarFile jf = openJar(jar);
                    var entries = jf.versionedStream()) {
                Iterator<JarEntry> iterator = entries.iterator();
                while (iterator.hasNext()) {
                    JarEntry entry = iterator.next();
                    if (isClassEntry(entry) && selected.contains(entry.getName())) {
                        try (InputStream is = jf.getInputStream(entry)) {
                            indexer.index(is);
                        } catch (Exception e) {
                            QuillLog.swallowed(e);
                            // skip problematic class files
                        }
                    }
                }
            } catch (IOException e) {
                // skip unreadable JARs
            }
        }
        return indexer.complete();
    }

    private static JarFile openJar(Path jar) throws IOException {
        return new JarFile(jar.toFile(), false, ZipFile.OPEN_READ, JarFile.runtimeVersion());
    }

    private static boolean isClassEntry(JarEntry entry) {
        return entry.getName().endsWith(".class") && !entry.isDirectory();
    }

    static String dependencyCacheFingerprint(Collection<Path> jars) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            digest.update(CACHE_FORMAT.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            digest.update((byte) 0);
            digest.update(
                    Integer.toString(JarFile.runtimeVersion().feature())
                            .getBytes(java.nio.charset.StandardCharsets.UTF_8));
            digest.update((byte) 0);
            for (Path jar : jars) {
                Path normalized = jar.toAbsolutePath().normalize();
                digest.update(
                        normalized.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
                digest.update((byte) 0);
                digest.update(
                        Long.toString(Files.size(normalized))
                                .getBytes(java.nio.charset.StandardCharsets.UTF_8));
                digest.update((byte) 0);
                digest.update(
                        Files.getLastModifiedTime(normalized)
                                .toString()
                                .getBytes(java.nio.charset.StandardCharsets.UTF_8));
                digest.update((byte) 0);
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (IOException e) {
            return null;
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is not available", e);
        }
    }

    private static ShardedIndex readCachedIndex(String fingerprint) {
        if (fingerprint == null) return null;
        var pending = PENDING_WRITES.get(fingerprint);
        if (pending != null) awaitWrite(pending);
        Path cache = dependencyCachePath(fingerprint);
        if (!Files.isRegularFile(cache)) return null;
        try (DataInputStream input =
                new DataInputStream(new BufferedInputStream(Files.newInputStream(cache)))) {
            if (!CACHE_FORMAT.equals(input.readUTF()) || !fingerprint.equals(input.readUTF())) {
                return null;
            }
            int shardCount = input.readInt();
            if (shardCount < 1 || shardCount > MAX_INDEXING_SHARDS) return null;
            long cacheSize = Files.size(cache);
            List<byte[]> serializedShards = new ArrayList<>(shardCount);
            for (int i = 0; i < shardCount; i++) {
                int length = input.readInt();
                if (length < 1 || length > cacheSize) return null;
                byte[] serialized = input.readNBytes(length);
                if (serialized.length != length) return null;
                serializedShards.add(serialized);
            }
            return new ShardedIndex(readIndexShards(serializedShards));
        } catch (IOException | RuntimeException ignored) {
            QuillLog.swallowed(ignored);
            return null;
        }
    }

    private static List<Index> readIndexShards(List<byte[]> serializedShards) throws IOException {
        if (serializedShards.size() == 1) {
            return List.of(readIndexShard(serializedShards.getFirst()));
        }

        int threadCount = workerCount(serializedShards.size());
        ExecutorService executor = Executors.newFixedThreadPool(threadCount);
        try {
            List<Future<Index>> futures = new ArrayList<>(serializedShards.size());
            for (byte[] serialized : serializedShards) {
                futures.add(executor.submit(() -> readIndexShard(serialized)));
            }
            // Await in cache order so CompositeIndex keeps classpath shadowing semantics.
            List<Index> shards = new ArrayList<>(serializedShards.size());
            for (Future<Index> future : futures) shards.add(future.get());
            return shards;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Dependency cache loading was interrupted", e);
        } catch (ExecutionException e) {
            throw new IOException("Could not deserialize dependency cache", e.getCause());
        } finally {
            executor.shutdownNow();
        }
    }

    private static Index readIndexShard(byte[] serialized) throws IOException {
        return new IndexReader(new ByteArrayInputStream(serialized)).read();
    }

    private static void writeCachedIndex(String fingerprint, Path cache, ShardedIndex index) {
        Path temporary = null;
        try {
            Files.createDirectories(cache.getParent());
            temporary = Files.createTempFile(cache.getParent(), ".quill-dependencies-", ".tmp");
            try (DataOutputStream output =
                    new DataOutputStream(
                            new BufferedOutputStream(Files.newOutputStream(temporary)))) {
                output.writeUTF(CACHE_FORMAT);
                output.writeUTF(fingerprint);
                output.writeInt(index.shards().size());
                for (Index shard : index.shards()) {
                    ByteArrayOutputStream serialized = new ByteArrayOutputStream();
                    new IndexWriter(serialized).write(shard);
                    output.writeInt(serialized.size());
                    serialized.writeTo(output);
                }
            }
            try {
                Files.move(
                        temporary,
                        cache,
                        StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException ignored) {
                Files.move(temporary, cache, StandardCopyOption.REPLACE_EXISTING);
            }
            pruneSharedCache(cache);
        } catch (IOException ignored) {
            // The cache is optional; indexing remains correct without it.
        } finally {
            if (temporary != null) {
                try {
                    Files.deleteIfExists(temporary);
                } catch (IOException ignored) {
                    // Best-effort cleanup of an unpublished cache file.
                }
            }
        }
    }

    static Path dependencyCachePath(String fingerprint) {
        return sharedCacheRoot().resolve(CACHE_DIRECTORY).resolve(fingerprint + ".idx");
    }

    private static Path sharedCacheRoot() {
        String configured = System.getProperty(CACHE_DIRECTORY_PROPERTY);
        if (configured == null || configured.isBlank())
            configured = System.getenv(CACHE_DIRECTORY_ENV);
        if (configured != null && !configured.isBlank()) {
            return Path.of(configured).toAbsolutePath().normalize();
        }
        return Path.of(System.getProperty("user.home"), ".quill", "cache");
    }

    private static void pruneSharedCache(Path current) {
        Path directory = current.getParent();
        try (var files = Files.list(directory)) {
            List<Path> entries =
                    files.filter(path -> path.getFileName().toString().endsWith(".idx"))
                            .sorted(
                                    Comparator.comparingLong(DependencyIndexer::lastModified)
                                            .reversed())
                            .toList();
            long retainedBytes = 0;
            for (int i = 0; i < entries.size(); i++) {
                Path entry = entries.get(i);
                long size = Files.size(entry);
                boolean retain =
                        entry.equals(current)
                                || (i < MAX_SHARED_CACHE_ENTRIES
                                        && retainedBytes + size <= MAX_SHARED_CACHE_BYTES);
                if (retain) retainedBytes += size;
                else Files.deleteIfExists(entry);
            }
        } catch (IOException ignored) {
            // Cache pruning is best effort and never affects indexing correctness.
        }
    }

    private static long lastModified(Path path) {
        try {
            return Files.getLastModifiedTime(path).toMillis();
        } catch (IOException ignored) {
            return Long.MIN_VALUE;
        }
    }
}

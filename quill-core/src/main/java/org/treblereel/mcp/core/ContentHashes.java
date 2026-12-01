package org.treblereel.mcp.core;

import java.io.IOException;
import java.nio.file.FileVisitOption;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.treblereel.mcp.diagnostics.QuillLog;

/**
 * Content hashes of a project's files, reused while a file's identity (inode, device, size, mtime
 * and ctime in ns) stays the same, and kept in {@code .quill/content-hashes.cache} so the next
 * Quill process starts warm. caseflows (2026-11-21): a new server spent about half of a 16-26 s
 * first preparation re-reading every source and class to hash them.
 */
public final class ContentHashes {
    static final String FILE = ".quill/content-hashes.cache";
    private static final Set<Path> LOADED = ConcurrentHashMap.newKeySet();

    private ContentHashes() {}

    private static Map<String, SourceContentCache.Store> stores() {
        return Map.of(
                "sources", SourceContentCache.SOURCES,
                "trees", SourceContentCache.TREES,
                // Compiled classes, fingerprinted to tell whether outputs changed after indexing.
                "classes", SourceContentCache.CLASSES,
                "packages", SourceContentCache.PACKAGES);
    }

    /** Seeds the in-memory caches from the project's saved hashes, once per process. */
    public static void load(Path project) {
        Path root = real(project);
        if (root == null || !LOADED.add(root)) return;
        SourceContentCache.load(root.resolve(FILE), root, stores());
    }

    private record Saved(long taken, long atNanos) {}

    private static final Map<Path, Saved> SAVED = new ConcurrentHashMap<>();

    /**
     * The file holds tens of thousands of lines for a large project: not rewritten on every edit.
     */
    private static final long SAVE_INTERVAL_NANOS =
            java.util.concurrent.TimeUnit.SECONDS.toNanos(30);

    /**
     * Saves the hashes taken so far for files under the project, when this process learnt new ones
     * and its last save is older than 30 s.
     */
    public static void save(Path project) {
        Path root = real(project);
        if (root == null
                || !Files.isDirectory(root.resolve(".quill"))
                || Files.isSymbolicLink(root.resolve(".quill"))) return;
        long taken =
                SourceContentCache.SOURCES.taken.get()
                        + SourceContentCache.TREES.taken.get()
                        + SourceContentCache.CLASSES.taken.get()
                        + SourceContentCache.PACKAGES.taken.get();
        long now = System.nanoTime();
        Saved last = SAVED.get(root);
        if (last != null && (last.taken() == taken || now - last.atNanos() < SAVE_INTERVAL_NANOS))
            return;
        SAVED.put(root, new Saved(taken, now));
        try {
            SourceContentCache.save(root.resolve(FILE), root, stores());
        } catch (IOException | RuntimeException unavailable) {
            QuillLog.swallowed(unavailable);
        }
    }

    /**
     * The SHA-256 of a file tree as compiler-settings evidence records it: for each regular file in
     * path order, its relative path, a zero byte, the SHA-256 of its content and a zero byte. A
     * regular file hashes as its content; a missing root as "absent".
     */
    public static String treeHash(Path root) throws IOException {
        Map<Path, String> memo = PREPARATION.get();
        if (memo == null) return treeHash(root, true);
        Path key = root.toAbsolutePath().normalize();
        String known = memo.get(key);
        if (known != null) return known;
        String hash = treeHash(root, true);
        memo.put(key, hash);
        return hash;
    }

    /** Tree hashes already taken by the preparation running on this thread. */
    private static final ThreadLocal<Map<Path, String>> PREPARATION = new ThreadLocal<>();

    /** Other observations the preparation running on this thread already took, by key. */
    private static final ThreadLocal<Map<String, Object>> TAKEN = new ThreadLocal<>();

    /**
     * {@code observation} once per preparation for {@code key}; outside a preparation, every time.
     */
    @SuppressWarnings("unchecked")
    public static <T> T oncePerPreparation(String key, java.util.function.Supplier<T> observation) {
        Map<String, Object> taken = TAKEN.get();
        if (taken == null) return observation.get();
        Object known = taken.get(key);
        if (known != null) return (T) known;
        T value = observation.get();
        if (value != null) taken.put(key, value);
        return value;
    }

    @FunctionalInterface
    public interface Work<T> {
        T run() throws Exception;
    }

    /**
     * Runs one preparation, during which each file tree is walked once: a preparation is a
     * snapshot, and an edit made while it runs starts another one. caseflows walked the same
     * compiler-settings trees twice per preparation, a stat per file each time (2026-11-21).
     */
    public static <T> T withinPreparation(Work<T> work) throws Exception {
        if (PREPARATION.get() != null) return work.run();
        PREPARATION.set(new ConcurrentHashMap<>());
        TAKEN.set(new ConcurrentHashMap<>());
        try {
            return work.run();
        } finally {
            PREPARATION.remove();
            TAKEN.remove();
        }
    }

    /** {@link #withinPreparation(Work)} for work that throws no checked exception. */
    public static void withinPreparation(Runnable work) {
        if (PREPARATION.get() != null) {
            work.run();
            return;
        }
        PREPARATION.set(new ConcurrentHashMap<>());
        TAKEN.set(new ConcurrentHashMap<>());
        try {
            work.run();
        } finally {
            PREPARATION.remove();
            TAKEN.remove();
        }
    }

    /**
     * {@code work} for another thread, joining the preparation running on this one (if any): the
     * trees either thread walks are walked once.
     */
    public static <T> java.util.concurrent.Callable<T> inThisPreparation(
            java.util.concurrent.Callable<T> work) {
        Map<Path, String> memo = PREPARATION.get();
        Map<String, Object> taken = TAKEN.get();
        if (memo == null) return work;
        return () -> {
            Map<Path, String> previous = PREPARATION.get();
            Map<String, Object> previousTaken = TAKEN.get();
            PREPARATION.set(memo);
            if (taken != null) TAKEN.set(taken);
            try {
                return work.call();
            } finally {
                if (previous == null) PREPARATION.remove();
                else PREPARATION.set(previous);
                if (previousTaken == null) TAKEN.remove();
                else TAKEN.set(previousTaken);
            }
        };
    }

    static String treeHashUncached(Path root) throws IOException {
        return treeHash(root, false);
    }

    private static String treeHash(Path root, boolean cached) throws IOException {
        if (!Files.exists(root)) return "absent";
        if (Files.isRegularFile(root)) {
            Path file = root.toRealPath();
            return fileHash(
                    file,
                    cached
                            ? SourceContentCache.volume(
                                    file.getParent() == null ? file : file.getParent())
                            : null);
        }
        try {
            var digest = MessageDigest.getInstance("SHA-256");
            Path directory = root.toRealPath();
            // One volume probe per tree, not per file.
            var volume = cached ? SourceContentCache.volume(directory) : null;
            try (var files = Files.walk(directory, FileVisitOption.FOLLOW_LINKS)) {
                for (Path file : files.filter(Files::isRegularFile).sorted().toList()) {
                    digest.update(
                            directory
                                    .relativize(file)
                                    .toString()
                                    .replace('\\', '/')
                                    .getBytes(java.nio.charset.StandardCharsets.UTF_8));
                    digest.update((byte) 0);
                    digest.update(HexFormat.of().parseHex(fileHash(file, volume)));
                    digest.update((byte) 0);
                }
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
    }

    private static String fileHash(Path file, SourceContentCache.Volume volume) throws IOException {
        if (volume == null) return SourceFileHashes.hash(file);
        return SourceContentCache.hash(
                file, volume, SourceFileHashes::hash, SourceContentCache.TREES);
    }

    private static Path real(Path project) {
        try {
            return project.toRealPath();
        } catch (IOException | RuntimeException missing) {
            return null;
        }
    }
}

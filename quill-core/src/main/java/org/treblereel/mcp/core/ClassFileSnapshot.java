package org.treblereel.mcp.core;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/** Immutable bytecode captured once for all application-indexing passes. */
public final class ClassFileSnapshot {

    /** A class file, its bytes and their SHA-256, taken once for every fingerprint. */
    record Entry(Path classesDirectory, Path path, byte[] bytecode, String sha256) {}

    private final List<Path> classesDirectories;
    private final List<Entry> entries;
    private final String fingerprint;

    private ClassFileSnapshot(List<Path> classesDirectories, List<Entry> entries) {
        this.classesDirectories = List.copyOf(classesDirectories);
        this.entries = List.copyOf(entries);
        this.fingerprint = fingerprint(this.classesDirectories, this.entries);
    }

    public static ClassFileSnapshot capture(List<Path> classesDirectories) {
        List<Path> normalizedDirectories =
                classesDirectories.stream().map(path -> path.toAbsolutePath().normalize()).toList();
        List<Path[]> files = new ArrayList<>();
        for (Path directory : normalizedDirectories) {
            try (Stream<Path> walk = Files.walk(directory)) {
                walk.filter(Files::isRegularFile)
                        .filter(file -> file.toString().endsWith(".class"))
                        .forEach(path -> files.add(new Path[] {directory, path}));
            } catch (IOException e) {
                throw new RuntimeException("Failed to capture bytecode from " + directory, e);
            }
        }
        List<Entry> entries =
                files.parallelStream()
                        .map(
                                file -> {
                                    try {
                                        byte[] bytecode = Files.readAllBytes(file[1]);
                                        return new Entry(
                                                file[0], file[1], bytecode, contentHash(bytecode));
                                    } catch (IOException e) {
                                        throw new RuntimeException(
                                                "Failed to capture bytecode from " + file[0], e);
                                    }
                                })
                        .toList();
        return new ClassFileSnapshot(normalizedDirectories, entries);
    }

    public String fingerprint() {
        return fingerprint;
    }

    List<Entry> entries() {
        return entries;
    }

    /** The binary class name a class file stands for, from its path under its output directory. */
    static String className(Entry entry) {
        String relative =
                entry.classesDirectory().relativize(entry.path()).toString().replace('\\', '/');
        return relative.substring(0, relative.length() - ".class".length()).replace('/', '.');
    }

    /**
     * One short content hash per class name, over the output directory and bytes of every class
     * file of that name, so a class whose bytes or output directory change gets a new hash.
     */
    public java.util.SortedMap<String, String> classHashes() {
        Map<String, List<Entry>> byName = new HashMap<>();
        for (Entry entry : entries)
            byName.computeIfAbsent(className(entry), ignored -> new ArrayList<>()).add(entry);
        java.util.SortedMap<String, String> result = new java.util.TreeMap<>();
        byName.forEach(
                (name, files) -> {
                    MessageDigest digest = sha256();
                    files.stream()
                            .sorted(Comparator.comparing((Entry e) -> e.path().toString()))
                            .forEach(
                                    e -> {
                                        update(digest, "file", e.path().toString());
                                        update(digest, "sha256", e.sha256());
                                    });
                    result.put(name, HexFormat.of().formatHex(digest.digest()).substring(0, 16));
                });
        return result;
    }

    /** A snapshot of the class files whose class name is in {@code classNames}. */
    public ClassFileSnapshot restrictTo(java.util.Set<String> classNames) {
        return new ClassFileSnapshot(
                classesDirectories,
                entries.stream().filter(entry -> classNames.contains(className(entry))).toList());
    }

    /**
     * This snapshot with classes of one output directory taken from another compile: {@code
     * replaced} gives the bytes of a class by binary name, new or existing, and {@code removed}
     * drops classes. A replaced class keeps its place under {@code classesDirectory}, so its name,
     * module and hash behave as for a class the build wrote there. Nothing on disk changes.
     */
    public ClassFileSnapshot overlay(
            Path classesDirectory, Map<String, byte[]> replaced, java.util.Set<String> removed) {
        Path directory = classesDirectory.toAbsolutePath().normalize();
        if (!classesDirectories.contains(directory))
            throw new IllegalArgumentException("Not an output of this snapshot: " + directory);
        List<Entry> result = new ArrayList<>();
        for (Entry entry : entries) {
            if (entry.classesDirectory().equals(directory)) {
                String name = className(entry);
                if (replaced.containsKey(name) || removed.contains(name)) continue;
            }
            result.add(entry);
        }
        replaced.forEach(
                (name, bytecode) ->
                        result.add(
                                new Entry(
                                        directory,
                                        directory.resolve(name.replace('.', '/') + ".class"),
                                        bytecode.clone(),
                                        contentHash(bytecode))));
        return new ClassFileSnapshot(classesDirectories, result);
    }

    /**
     * Class names whose class files mention one of {@code classNames} in their constant pool, as an
     * internal name ({@code a/b/C}, also inside descriptors and signatures) or a dotted name. A
     * mention of a longer name with the same prefix also counts, so the result may only be too
     * large.
     */
    public java.util.Set<String> referrers(java.util.Collection<String> classNames) {
        java.util.Set<String> result = java.util.concurrent.ConcurrentHashMap.newKeySet();
        if (classNames.isEmpty()) return result;
        // Constant pool strings are stored as (modified) UTF-8 bytes, so a byte search over the
        // whole
        // class file finds every mention; a match across two entries only adds a false positive.
        List<byte[]> needles = new ArrayList<>();
        for (String name : classNames) {
            needles.add(name.replace('.', '/').getBytes(StandardCharsets.UTF_8));
            needles.add(name.getBytes(StandardCharsets.UTF_8));
        }
        entries.parallelStream()
                .forEach(
                        entry -> {
                            for (byte[] needle : needles) {
                                if (contains(entry.bytecode(), needle)) {
                                    result.add(className(entry));
                                    return;
                                }
                            }
                        });
        return result;
    }

    private static boolean contains(byte[] haystack, byte[] needle) {
        int last = haystack.length - needle.length;
        byte first = needle[0];
        outer:
        for (int i = 0; i <= last; i++) {
            if (haystack[i] != first) continue;
            for (int j = 1; j < needle.length; j++)
                if (haystack[i + j] != needle[j]) continue outer;
            return true;
        }
        return false;
    }

    /**
     * {@link #fingerprint()} of the outputs as they are now, without keeping their bytecode. Hashes
     * are reused for class files whose identity, size and timestamps are unchanged, and the rest
     * are read in parallel, so checking outputs after a build reads each new class once.
     */
    public static String fingerprint(List<Path> classesDirectories) {
        List<Path> directories =
                classesDirectories.stream().map(path -> path.toAbsolutePath().normalize()).toList();
        Map<Path, List<Path>> files = new HashMap<>();
        List<Path[]> all = new ArrayList<>();
        for (Path directory : directories) {
            List<Path> classes = new ArrayList<>();
            try {
                // The walk's own attributes avoid a second stat per class file.
                Files.walkFileTree(
                        directory,
                        new java.nio.file.SimpleFileVisitor<>() {
                            @Override
                            public java.nio.file.FileVisitResult visitFile(
                                    Path file,
                                    java.nio.file.attribute.BasicFileAttributes attributes) {
                                if (file.toString().endsWith(".class")
                                        && (attributes.isRegularFile()
                                                || attributes.isSymbolicLink()
                                                        && Files.isRegularFile(file)))
                                    classes.add(file);
                                return java.nio.file.FileVisitResult.CONTINUE;
                            }
                        });
                files.put(directory, classes);
                classes.forEach(file -> all.add(new Path[] {directory, file}));
            } catch (IOException e) {
                throw new RuntimeException("Failed to capture bytecode from " + directory, e);
            }
        }
        Map<Path, SourceContentCache.Volume> volumes = new HashMap<>();
        directories.forEach(
                directory -> volumes.put(directory, SourceContentCache.volume(directory)));
        Map<Path, String> hashes = new java.util.concurrent.ConcurrentHashMap<>();
        all.parallelStream()
                .forEach(
                        pair -> {
                            try {
                                hashes.put(
                                        pair[1],
                                        SourceContentCache.hash(
                                                pair[1],
                                                volumes.get(pair[0]),
                                                file -> contentHash(Files.readAllBytes(file)),
                                                SourceContentCache.CLASSES));
                            } catch (IOException e) {
                                throw new RuntimeException(
                                        "Failed to capture bytecode from " + pair[1], e);
                            }
                        });
        return fingerprint(directories, files, hashes::get);
    }

    private static String fingerprint(List<Path> directories, List<Entry> entries) {
        Map<Path, List<Path>> files = new HashMap<>();
        Map<Path, String> hashes = new HashMap<>();
        for (Entry entry : entries) {
            files.computeIfAbsent(entry.classesDirectory(), ignored -> new ArrayList<>())
                    .add(entry.path());
            hashes.put(entry.path(), entry.sha256());
        }
        return fingerprint(directories, files, hashes::get);
    }

    /**
     * One digest over each output directory and the relative path and content hash of every class
     * in it.
     */
    private static String fingerprint(
            List<Path> directories,
            Map<Path, List<Path>> files,
            java.util.function.Function<Path, String> contentHash) {
        MessageDigest digest = sha256();
        List<Path> orderedDirectories =
                directories.stream().sorted(Comparator.comparing(Path::toString)).toList();
        for (Path directory : orderedDirectories) {
            update(digest, "classesDir", directory.toString());
            files.getOrDefault(directory, List.of()).stream()
                    .sorted(Comparator.comparing(Path::toString))
                    .forEach(
                            path -> {
                                update(digest, "file", directory.relativize(path).toString());
                                update(digest, "sha256", contentHash.apply(path));
                            });
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    private static String contentHash(byte[] bytecode) {
        return HexFormat.of().formatHex(sha256().digest(bytecode));
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is not available", e);
        }
    }

    private static void update(MessageDigest digest, String key, String value) {
        digest.update(key.getBytes(StandardCharsets.UTF_8));
        digest.update((byte) '=');
        digest.update(value.getBytes(StandardCharsets.UTF_8));
        digest.update((byte) 0);
    }
}

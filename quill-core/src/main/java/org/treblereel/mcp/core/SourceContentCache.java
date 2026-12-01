package org.treblereel.mcp.core;

import java.io.IOException;
import java.nio.file.*;
import java.nio.file.attribute.FileTime;
import java.util.*;
import java.util.concurrent.*;
import org.treblereel.mcp.diagnostics.QuillLog;

/** SHA reuse only on local volumes with a nanosecond change-time and stable inode identity. */
final class SourceContentCache {
    private static final Set<String> LOCAL_VOLUMES =
            Set.of("apfs", "hfs", "ext4", "xfs", "btrfs", "tmpfs", "overlay");
    private static final ExecutorService VOLUME_PROBE =
            Executors.newSingleThreadExecutor(
                    task -> {
                        Thread thread = new Thread(task, "quill-volume-probe");
                        thread.setDaemon(true);
                        return thread;
                    });
    private static final ConcurrentHashMap<Object, CompletableFuture<Boolean>> VOLUMES =
            new ConcurrentHashMap<>();

    /**
     * Identity of one file state, comparable across processes: inode, device, size and both times
     * in ns.
     */
    private record Token(String key, String device, long size, long modified, long changed) {}

    private record Entry(Token token, String hash) {}

    /**
     * Reused hashes of one kind of file, bounded so a large output tree cannot evict the other
     * kind.
     */
    static final class Store {
        private final Map<Path, Entry> entries;
        private final ConcurrentHashMap<Path, CompletableFuture<Entry>> pending =
                new ConcurrentHashMap<>();

        /** Hashes taken in this process, so a save can skip when nothing new was learnt. */
        final java.util.concurrent.atomic.AtomicLong taken =
                new java.util.concurrent.atomic.AtomicLong();

        Store(int capacity) {
            entries =
                    new LinkedHashMap<>(16, .75f, true) {
                        @Override
                        protected boolean removeEldestEntry(
                                Map.Entry<Path, SourceContentCache.Entry> entry) {
                            return size() > capacity;
                        }
                    };
        }
    }

    /** Sized for large projects: caseflows has about 9,500 tracked files. */
    static final Store SOURCES = new Store(1 << 16);

    /**
     * Files under compilation roots and outputs that compiler-settings evidence hashes as trees.
     */
    static final Store TREES = new Store(1 << 17);

    /** Compiled classes; sized for large multi-module outputs. */
    static final Store CLASSES = new Store(1 << 17);

    /**
     * The package each JVM source declares, which maps classes to moved sources: "-" for a Java
     * file without a package declaration.
     */
    static final Store PACKAGES = new Store(1 << 16);

    record Volume(Object device, boolean supported) {}

    static Volume volume(Path root) {
        try {
            Object device = Files.getAttribute(root, "unix:dev");
            if (VOLUMES.size() > 128) VOLUMES.clear();
            var probe =
                    VOLUMES.computeIfAbsent(
                            device,
                            ignored ->
                                    CompletableFuture.supplyAsync(
                                            () -> {
                                                try {
                                                    return LOCAL_VOLUMES.contains(
                                                            Files.getFileStore(root)
                                                                    .type()
                                                                    .toLowerCase(Locale.ROOT));
                                                } catch (IOException | RuntimeException unknown) {
                                                    QuillLog.swallowed(unknown);
                                                    return false;
                                                }
                                            },
                                            VOLUME_PROBE));
            return awaitVolume(device, probe);
        } catch (IOException | UnsupportedOperationException | IllegalArgumentException unknown) {
            return new Volume(null, false);
        }
    }

    // A stalled mount-table query must disable SHA reuse, not stall the caller.
    static Volume awaitVolume(Object device, CompletableFuture<Boolean> probe) {
        try {
            return new Volume(device, probe.get(50, TimeUnit.MILLISECONDS));
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return new Volume(device, false);
        } catch (ExecutionException | TimeoutException unknown) {
            return new Volume(device, false);
        }
    }

    private static Token token(Path file) throws IOException {
        var attributes = Files.readAttributes(file, "unix:fileKey,dev,size,lastModifiedTime,ctime");
        Object key = attributes.get("fileKey");
        return new Token(
                key == null ? null : key.toString(),
                String.valueOf(attributes.get("dev")),
                ((Number) attributes.get("size")).longValue(),
                ((FileTime) attributes.get("lastModifiedTime")).to(TimeUnit.NANOSECONDS),
                ((FileTime) attributes.get("ctime")).to(TimeUnit.NANOSECONDS));
    }

    @FunctionalInterface
    interface Reader {
        String read(Path file) throws IOException;
    }

    static String hash(Path file, Volume volume) throws IOException {
        return hash(file, volume, SourceFileHashes::hash);
    }

    static String hash(Path file, Volume volume, Reader reader) throws IOException {
        return hash(file, volume, reader, SOURCES);
    }

    static String hash(Path file, Volume volume, Reader reader, Store store) throws IOException {
        if (!volume.supported()) return reader.read(file);
        Token before;
        try {
            before = token(file);
        } catch (UnsupportedOperationException | IllegalArgumentException unsupported) {
            return reader.read(file);
        }
        if (before.key() == null
                || !Objects.equals(String.valueOf(volume.device()), before.device())
                || before.changed() % 1_000_000_000L == 0) return reader.read(file);
        synchronized (store.entries) {
            var entry = store.entries.get(file);
            if (entry != null && entry.token().equals(before)) return entry.hash();
        }
        var future = new CompletableFuture<Entry>();
        var existing = store.pending.putIfAbsent(file, future);
        if (existing != null) {
            try {
                Entry entry = existing.get();
                if (entry.token().equals(token(file))) return entry.hash();
                // A completed observation is not evidence for a newer write.
                return reader.read(file);
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
                throw new IOException("Interrupted source observation", error);
            } catch (ExecutionException error) {
                throw new IOException("Concurrent source observation failed", error.getCause());
            }
        }
        try {
            String hash = reader.read(file);
            Token after = token(file);
            if (!before.equals(after))
                throw new IOException("Source changed during content observation");
            var entry = new Entry(after, hash);
            synchronized (store.entries) {
                store.entries.put(file, entry);
            }
            store.taken.incrementAndGet();
            future.complete(entry);
            return hash;
        } catch (IOException | RuntimeException | Error error) {
            future.completeExceptionally(error);
            throw error;
        } finally {
            store.pending.remove(file, future);
        }
    }

    private static final String HEADER = "quill-content-hashes 1";

    /**
     * Writes the entries of {@code stores} that lie under {@code project} to {@code file},
     * replacing it atomically. A later process loads them with {@link #load}; each entry is reused
     * only while its token still matches the file, as within one process.
     */
    static void save(Path file, Path project, Map<String, Store> stores) throws IOException {
        StringBuilder out = new StringBuilder(HEADER).append('\n');
        for (var named : stores.entrySet()) {
            List<Map.Entry<Path, Entry>> entries;
            synchronized (named.getValue().entries) {
                entries = new ArrayList<>(named.getValue().entries.entrySet());
            }
            for (var item : entries) {
                if (!item.getKey().startsWith(project)) continue;
                Token token = item.getValue().token();
                String path = item.getKey().toString();
                if (path.indexOf('\t') >= 0 || path.indexOf('\n') >= 0 || token.key() == null)
                    continue;
                out.append(named.getKey())
                        .append('\t')
                        .append(path)
                        .append('\t')
                        .append(token.key())
                        .append('\t')
                        .append(token.device())
                        .append('\t')
                        .append(token.size())
                        .append('\t')
                        .append(token.modified())
                        .append('\t')
                        .append(token.changed())
                        .append('\t')
                        .append(item.getValue().hash())
                        .append('\n');
            }
        }
        Files.createDirectories(file.getParent());
        Path temporary = Files.createTempFile(file.getParent(), "content-hashes-", ".tmp");
        try {
            Files.writeString(temporary, out);
            Files.move(
                    temporary,
                    file,
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    /** Seeds {@code stores} from {@code file}; a missing, foreign or damaged line is skipped. */
    static void load(Path file, Path project, Map<String, Store> stores) {
        List<String> lines;
        try {
            lines = Files.readAllLines(file);
        } catch (IOException | RuntimeException absent) {
            return;
        }
        if (lines.isEmpty() || !lines.getFirst().equals(HEADER)) return;
        for (String line : lines.subList(1, lines.size())) {
            String[] parts = line.split("\t", -1);
            if (parts.length != 8) continue;
            Store store = stores.get(parts[0]);
            if (store == null) continue;
            try {
                Path path = Path.of(parts[1]);
                boolean valid =
                        store == PACKAGES
                                ? parts[7].matches("[^\\t\\r\\n]*")
                                : parts[7].matches("[0-9a-f]{64}");
                if (!path.isAbsolute() || !path.startsWith(project) || !valid) continue;
                var entry =
                        new Entry(
                                new Token(
                                        parts[2],
                                        parts[3],
                                        Long.parseLong(parts[4]),
                                        Long.parseLong(parts[5]),
                                        Long.parseLong(parts[6])),
                                parts[7]);
                synchronized (store.entries) {
                    store.entries.putIfAbsent(path, entry);
                }
            } catch (RuntimeException damaged) {
                QuillLog.swallowed(damaged);
            }
        }
    }
}

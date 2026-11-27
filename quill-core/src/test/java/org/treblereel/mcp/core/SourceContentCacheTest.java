package org.treblereel.mcp.core;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SourceContentCacheTest {
    @TempDir Path root;

    private SourceContentCache.Volume readyVolume() throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(1);
        var volume = SourceContentCache.volume(root);
        while (!volume.supported() && System.nanoTime() < deadline) {
            Thread.sleep(10);
            volume = SourceContentCache.volume(root);
        }
        return volume;
    }

    @Test
    void blockedVolumeProbeFallsBackWithoutPoisoningLaterEvidence() {
        var pending = new CompletableFuture<Boolean>();
        var volume =
                assertTimeout(
                        java.time.Duration.ofSeconds(1),
                        () -> SourceContentCache.awaitVolume(42, pending));
        assertFalse(volume.supported());
        assertFalse(pending.isCancelled());
        pending.complete(true);
        assertTrue(SourceContentCache.awaitVolume(42, pending).supported());
    }

    @Test
    void warmReuseDetectsSameSizeEditsWithRestoredMtime() throws Exception {
        Path file = root.resolve("sample.java");
        Files.writeString(file, "aaa");
        var original = Files.getLastModifiedTime(file);
        var volume = SourceContentCache.volume(root);
        AtomicInteger reads = new AtomicInteger();
        SourceContentCache.Reader reader =
                p -> {
                    reads.incrementAndGet();
                    return SourceFileHashes.hash(p);
                };
        String first = SourceContentCache.hash(file, volume, reader);
        assertEquals(first, SourceContentCache.hash(file, volume, reader));
        if (volume.supported()) assertEquals(1, reads.get());
        Files.writeString(file, "bbb");
        Files.setLastModifiedTime(file, original);
        String changed = SourceContentCache.hash(file, volume, reader);
        assertNotEquals(first, changed);
        assertEquals(SourceFileHashes.hash(file), changed);
        assertTrue(reads.get() >= 2);
    }

    /**
     * A new server's first preparation re-read every source and class of caseflows to hash them
     * (2026-11-21); hashes another server already took now carry over through .quill.
     */
    @Test
    void savedHashesSpareTheNextProcessUnchangedReadsButNotChangedOnes() throws Exception {
        var volume = readyVolume();
        if (!volume.supported()) return;
        Path a = root.resolve("A.java"), b = root.resolve("B.java");
        Files.writeString(a, "class A {}");
        Files.writeString(b, "class B {}");
        AtomicInteger reads = new AtomicInteger();
        SourceContentCache.Reader reader =
                p -> {
                    reads.incrementAndGet();
                    return SourceFileHashes.hash(p);
                };
        var first = new SourceContentCache.Store(100);
        String hashA = SourceContentCache.hash(a.toRealPath(), volume, reader, first);
        String hashB = SourceContentCache.hash(b.toRealPath(), volume, reader, first);
        Path file = root.resolve(".quill/content-hashes.cache");
        SourceContentCache.save(file, root.toRealPath(), Map.of("sources", first));
        assertEquals(2, reads.get());

        var next = new SourceContentCache.Store(100);
        SourceContentCache.load(file, root.toRealPath(), Map.of("sources", next));
        assertEquals(hashA, SourceContentCache.hash(a.toRealPath(), volume, reader, next));
        assertEquals(hashB, SourceContentCache.hash(b.toRealPath(), volume, reader, next));
        assertEquals(2, reads.get(), "Unchanged files are not read again");

        var mtime = Files.getLastModifiedTime(b);
        Files.writeString(b, "class X {}");
        Files.setLastModifiedTime(b, mtime);
        var again = new SourceContentCache.Store(100);
        SourceContentCache.load(file, root.toRealPath(), Map.of("sources", again));
        assertEquals(
                SourceFileHashes.hash(b),
                SourceContentCache.hash(b.toRealPath(), volume, reader, again));
        assertEquals(3, reads.get(), "A same-size edit with a restored mtime is read");
    }

    @Test
    void aDamagedCacheFileIsIgnored() throws Exception {
        Path file = Files.createDirectories(root.resolve(".quill")).resolve("content-hashes.cache");
        Files.writeString(file, "quill-content-hashes 1\nsources\tnot\tenough\n\u0000garbage\n");
        var store = new SourceContentCache.Store(10);
        assertDoesNotThrow(
                () -> SourceContentCache.load(file, root.toRealPath(), Map.of("sources", store)));
        Path a = root.resolve("A.java");
        Files.writeString(a, "class A {}");
        assertEquals(
                SourceFileHashes.hash(a),
                SourceContentCache.hash(
                        a.toRealPath(), readyVolume(), SourceFileHashes::hash, store));
    }

    @Test
    void treeHashThroughTheCacheMatchesAFullRead() throws Exception {
        Path tree = Files.createDirectories(root.resolve("classes/p"));
        Files.writeString(tree.resolve("A.class"), "one");
        Files.writeString(tree.resolve("B.class"), "two");
        String expected = ContentHashes.treeHashUncached(root.resolve("classes"));
        assertEquals(expected, ContentHashes.treeHash(root.resolve("classes")));
        assertEquals(expected, ContentHashes.treeHash(root.resolve("classes")));
        var mtime = Files.getLastModifiedTime(tree.resolve("B.class"));
        Files.writeString(tree.resolve("B.class"), "TWO");
        Files.setLastModifiedTime(tree.resolve("B.class"), mtime);
        assertNotEquals(expected, ContentHashes.treeHash(root.resolve("classes")));
        assertEquals(
                ContentHashes.treeHashUncached(root.resolve("classes")),
                ContentHashes.treeHash(root.resolve("classes")));
    }

    /**
     * caseflows (2026-11-21): one preparation walked the same compiler-settings trees twice, once
     * resolving the index and again checking build inputs; a preparation is one snapshot.
     */
    @Test
    void withinOnePreparationATreeIsWalkedOnce() throws Exception {
        Path tree = Files.createDirectories(root.resolve("out/p"));
        Files.writeString(tree.resolve("A.class"), "one");
        Path out = root.resolve("out");
        String[] seen = new String[2];
        ContentHashes.withinPreparation(
                () -> {
                    seen[0] = ContentHashes.treeHash(out);
                    Files.writeString(tree.resolve("B.class"), "two");
                    seen[1] = ContentHashes.treeHash(out);
                    return null;
                });
        assertEquals(seen[0], seen[1], "The second walk of the same preparation is the first one");
        assertNotEquals(
                seen[0], ContentHashes.treeHash(out), "Outside a preparation every call walks");
        String[] next = new String[1];
        ContentHashes.withinPreparation(
                () -> {
                    next[0] = ContentHashes.treeHash(out);
                    return null;
                });
        assertEquals(
                ContentHashes.treeHashUncached(out), next[0], "A new preparation starts empty");
    }

    /** Work handed to another thread inside a preparation sees the trees it already walked. */
    @Test
    void anotherThreadJoinsThePreparationThatHandedItWork() throws Exception {
        Path tree = Files.createDirectories(root.resolve("shared/classes"));
        Files.writeString(tree.resolve("A.class"), "one");
        Path out = root.resolve("shared");
        String[] seen = new String[2];
        ContentHashes.withinPreparation(
                () -> {
                    seen[0] = ContentHashes.treeHash(out);
                    Files.writeString(tree.resolve("B.class"), "two");
                    FutureTask<String> task =
                            new FutureTask<>(
                                    ContentHashes.inThisPreparation(
                                            () -> ContentHashes.treeHash(out)));
                    Thread worker = new Thread(task);
                    worker.start();
                    seen[1] = task.get();
                    return null;
                });
        assertEquals(seen[0], seen[1]);
        FutureTask<String> outside =
                new FutureTask<>(
                        ContentHashes.inThisPreparation(() -> ContentHashes.treeHash(out)));
        new Thread(outside).start();
        assertEquals(ContentHashes.treeHashUncached(out), outside.get(), "Outside one it walks");
    }

    @Test
    void missingChangeTimeSupportAlwaysUsesActualContentReads() throws Exception {
        Path file = root.resolve("fallback.java");
        Files.writeString(file, "abc");
        var unsupported = new SourceContentCache.Volume(null, false);
        AtomicInteger reads = new AtomicInteger();
        SourceContentCache.Reader reader =
                p -> {
                    reads.incrementAndGet();
                    return SourceFileHashes.hash(p);
                };
        assertEquals(
                SourceContentCache.hash(file, unsupported, reader),
                SourceContentCache.hash(file, unsupported, reader));
        assertEquals(2, reads.get());
    }

    @Test
    void liveEnumerationFindsIgnoredAdditionsDeletionsAndRejectsEscapingSymlinks()
            throws Exception {
        Path src = Files.createDirectories(root.resolve("target/generated-sources"));
        Path file = src.resolve("One.java");
        Files.writeString(file, "class One {}");
        var expected = SourceFileHashes.captureJava(root, List.of(src));
        assertEquals(expected, SourceFileHashes.captureJavaCached(root, List.of(src)));
        Files.writeString(src.resolve("Two.java"), "class Two {}");
        assertEquals(2, SourceFileHashes.captureJavaCached(root, List.of(src)).size());
        Files.delete(file);
        assertFalse(
                SourceFileHashes.captureJavaCached(root, List.of(src))
                        .containsKey("target/generated-sources/One.java"));
        Path outside = Files.createTempFile("outside-java-cache-", ".java");
        try {
            Files.writeString(outside, "outside");
            Files.createSymbolicLink(src.resolve("Outside.java"), outside);
            assertEquals(1, SourceFileHashes.captureJavaCached(root, List.of(src)).size());
        } finally {
            Files.deleteIfExists(outside);
        }
    }

    @Test
    void concurrentMissesCoalesceAndFailuresDoNotPoisonFutureReads() throws Exception {
        var volume = readyVolume();
        org.junit.jupiter.api.Assumptions.assumeTrue(volume.supported());
        Path file = root.resolve("shared.java");
        Files.writeString(file, "abc");
        AtomicInteger reads = new AtomicInteger();
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var executor = Executors.newFixedThreadPool(4);
        SourceContentCache.Reader reader =
                p -> {
                    reads.incrementAndGet();
                    entered.countDown();
                    try {
                        assertTrue(release.await(2, TimeUnit.SECONDS));
                    } catch (InterruptedException e) {
                        throw new java.io.IOException(e);
                    }
                    return SourceFileHashes.hash(p);
                };
        try {
            var first = executor.submit(() -> SourceContentCache.hash(file, volume, reader));
            assertTrue(entered.await(1, TimeUnit.SECONDS));
            var others = new ArrayList<Future<String>>();
            for (int i = 0; i < 3; i++)
                others.add(executor.submit(() -> SourceContentCache.hash(file, volume, reader)));
            release.countDown();
            String hash = first.get(2, TimeUnit.SECONDS);
            for (var other : others) assertEquals(hash, other.get(2, TimeUnit.SECONDS));
            assertEquals(1, reads.get());
        } finally {
            release.countDown();
            executor.shutdownNow();
        }
        Files.writeString(file, "def");
        assertThrows(
                java.io.IOException.class,
                () ->
                        SourceContentCache.hash(
                                file,
                                volume,
                                p -> {
                                    throw new java.io.IOException("expected");
                                }));
        assertEquals(SourceFileHashes.hash(file), SourceContentCache.hash(file, volume));
    }

    @Test
    void writeDuringHashingIsNotCachedAsVerifiedContent() throws Exception {
        var volume = readyVolume();
        org.junit.jupiter.api.Assumptions.assumeTrue(volume.supported());
        Path file = root.resolve("race.java");
        Files.writeString(file, "before");
        assertThrows(
                java.io.IOException.class,
                () ->
                        SourceContentCache.hash(
                                file,
                                volume,
                                p -> {
                                    String hash = SourceFileHashes.hash(p);
                                    Files.writeString(p, "after!");
                                    return hash;
                                }));
        assertEquals(SourceFileHashes.hash(file), SourceContentCache.hash(file, volume));
    }
}

package org.treblereel.mcp.core;

import static org.junit.jupiter.api.Assertions.*;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ClassFileSnapshotTest {
    @TempDir Path root;

    @Test void fingerprintIsIndependentOfOutputEnumerationOrderAndIncludesEmptyOutputs() throws Exception {
        Path first = Files.createDirectories(root.resolve("first"));
        Path second = Files.createDirectories(root.resolve("second"));
        Path empty = Files.createDirectories(root.resolve("empty"));
        Files.write(first.resolve("Z.class"), new byte[] {1, 2});
        Files.write(first.resolve("A.class"), new byte[] {3, 4});
        Files.write(second.resolve("A.class"), new byte[] {5, 6});
        var snapshot = ClassFileSnapshot.capture(List.of(first, second, empty));
        assertEquals(snapshot.fingerprint(), ClassFileSnapshot.capture(List.of(empty, second, first)).fingerprint());
        assertNotEquals(snapshot.fingerprint(), ClassFileSnapshot.capture(List.of(first, second)).fingerprint());
        assertEquals(3, snapshot.entries().size());
    }

    @Test void sameSizeAndTimestampRewriteAndDeletionStillChangeContentEvidence() throws Exception {
        Path output = Files.createDirectories(root.resolve("classes"));
        Path file = Files.write(output.resolve("A.class"), new byte[] {1, 2});
        var timestamp = Files.getLastModifiedTime(file);
        var original = ClassFileSnapshot.capture(List.of(output));
        Files.write(file, new byte[] {2, 1});
        Files.setLastModifiedTime(file, timestamp);
        var rewritten = ClassFileSnapshot.capture(List.of(output));
        assertNotEquals(original.fingerprint(), rewritten.fingerprint());
        assertArrayEquals(new byte[] {1, 2}, original.entries().getFirst().bytecode());
        Files.delete(file);
        assertNotEquals(rewritten.fingerprint(), ClassFileSnapshot.capture(List.of(output)).fingerprint());
    }

    @Test void streamingFingerprintMatchesTheIndexedSnapshotAndSeesRewritesAndDeletions() throws Exception {
        Path first = Files.createDirectories(root.resolve("first/p"));
        Path second = Files.createDirectories(root.resolve("second"));
        Files.write(first.resolve("A.class"), new byte[] {1, 2});
        Files.write(second.resolve("B.class"), new byte[] {3});
        List<Path> outputs = List.of(root.resolve("first"), second);
        String indexed = ClassFileSnapshot.capture(outputs).fingerprint();
        assertEquals(indexed, ClassFileSnapshot.fingerprint(outputs));
        assertEquals(indexed, ClassFileSnapshot.fingerprint(List.of(second, root.resolve("first"))));

        Path file = first.resolve("A.class");
        var timestamp = Files.getLastModifiedTime(file);
        Files.write(file, new byte[] {2, 1});
        Files.setLastModifiedTime(file, timestamp);
        String rewritten = ClassFileSnapshot.fingerprint(outputs);
        assertNotEquals(indexed, rewritten);
        assertEquals(ClassFileSnapshot.capture(outputs).fingerprint(), rewritten);

        Files.delete(file);
        Files.write(file, new byte[] {1, 2});
        assertEquals(indexed, ClassFileSnapshot.fingerprint(outputs), "same content written again");
        Files.delete(second.resolve("B.class"));
        assertNotEquals(indexed, ClassFileSnapshot.fingerprint(outputs));
    }
    @Test void replacedClassChangesItsHashOnly() throws Exception {
        Path output = Files.createDirectories(root.resolve("classes/p")).getParent();
        Files.write(output.resolve("p/A.class"), new byte[] {1});
        Files.write(output.resolve("p/B.class"), new byte[] {2});
        var disk = ClassFileSnapshot.capture(List.of(output));
        var overlaid = disk.overlay(output, java.util.Map.of("p.A", new byte[] {9}), java.util.Set.of());
        assertNotEquals(disk.classHashes().get("p.A"), overlaid.classHashes().get("p.A"));
        assertEquals(disk.classHashes().get("p.B"), overlaid.classHashes().get("p.B"));
        assertNotEquals(disk.fingerprint(), overlaid.fingerprint());
        assertArrayEquals(new byte[] {1}, disk.restrictTo(java.util.Set.of("p.A")).entries().getFirst().bytecode());
    }

    @Test void addsNewAndDropsRemovedClasses() throws Exception {
        Path output = Files.createDirectories(root.resolve("classes/p")).getParent();
        Files.write(output.resolve("p/A.class"), new byte[] {1});
        Files.write(output.resolve("p/B.class"), new byte[] {2});
        var overlaid = ClassFileSnapshot.capture(List.of(output))
                .overlay(output, java.util.Map.of("p.N", new byte[] {3}), java.util.Set.of("p.B"));
        assertEquals(java.util.Set.of("p.A", "p.N"), overlaid.classHashes().keySet());
    }

    @Test void restrictToAndReferrersSeeOverlayBytes() throws Exception {
        Path output = Files.createDirectories(root.resolve("classes/p")).getParent();
        Files.write(output.resolve("p/A.class"), new byte[] {1});
        byte[] mention = "xx p/Target yy".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        var overlaid = ClassFileSnapshot.capture(List.of(output)).overlay(output, java.util.Map.of("p.A", mention), java.util.Set.of());
        assertArrayEquals(mention, overlaid.restrictTo(java.util.Set.of("p.A")).entries().getFirst().bytecode());
        assertEquals(java.util.Set.of("p.A"), overlaid.referrers(List.of("p.Target")));
    }

    @Test void rejectsADirectoryOutsideTheSnapshot() throws Exception {
        Path output = Files.createDirectories(root.resolve("classes"));
        var disk = ClassFileSnapshot.capture(List.of(output));
        assertThrows(IllegalArgumentException.class,
                () -> disk.overlay(root.resolve("other"), java.util.Map.of(), java.util.Set.of()));
    }
}

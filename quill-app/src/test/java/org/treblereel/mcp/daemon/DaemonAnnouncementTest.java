package org.treblereel.mcp.daemon;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class DaemonAnnouncementTest {
    @TempDir Path temp;

    private Path executable(String content) throws Exception {
        Path file = temp.resolve("quill-binary");
        Files.writeString(file, content);
        Files.setLastModifiedTime(file, FileTime.from(Instant.parse("2026-11-22T00:00:00Z")));
        return file;
    }

    private Path root(String name) throws Exception {
        return Files.createDirectories(temp.resolve(name));
    }

    @Test
    void keyChangesWithRootModeAndBinaryIdentity() throws Exception {
        Path binary = executable("one");
        Path a = root("a");
        DaemonKey key = DaemonKey.of(a, null, binary, "1.0").orElseThrow();
        assertTrue(key.key16().matches("[0-9a-f]{16}"), key.key16());
        assertEquals(key, DaemonKey.of(a, null, binary, "1.0").orElseThrow());
        assertEquals("workspace", key.mode());
        assertEquals(a.toRealPath(), key.root());
        assertEquals(
                a.toRealPath().resolve(".quill/daemon-" + key.key16() + ".json"),
                key.announcement());
        assertEquals(a.toRealPath().resolve(".quill/daemon-" + key.key16() + ".log"), key.log());

        assertNotEquals(
                key.key16(), DaemonKey.of(root("b"), null, binary, "1.0").orElseThrow().key16());
        DaemonKey project = DaemonKey.of(null, List.of(a), binary, "1.0").orElseThrow();
        assertEquals("project", project.mode());
        assertNotEquals(key.key16(), project.key16());
        assertNotEquals(key.key16(), DaemonKey.of(a, null, binary, "1.1").orElseThrow().key16());
        Files.setLastModifiedTime(binary, FileTime.from(Instant.parse("2026-11-23T00:00:00Z")));
        assertNotEquals(key.key16(), DaemonKey.of(a, null, binary, "1.0").orElseThrow().key16());
        assertNotEquals(
                key.key16(),
                DaemonKey.of(a, null, executable("longer"), "1.0").orElseThrow().key16());
    }

    @Test
    void noKeyForSeveralProjectRoots() throws Exception {
        Path binary = executable("one");
        assertTrue(DaemonKey.of(null, List.of(root("a"), root("b")), binary, "1.0").isEmpty());
        assertEquals(
                Path.of("").toRealPath(),
                DaemonKey.of(null, List.of(), binary, "1.0").orElseThrow().root());
        assertEquals(
                Path.of("").toRealPath(),
                DaemonKey.of(null, null, binary, "1.0").orElseThrow().root());
    }

    @Test
    void publishIsExclusiveAndOwnerOnly() throws Exception {
        Path file = root("p/.quill").resolve("daemon-0123456789abcdef.json");
        var first = new DaemonAnnouncement(4242, "a".repeat(64), 7, "1.0", "project", "/p");
        assertTrue(first.publish(file));
        assertEquals(
                "rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(file)));
        assertEquals(first, DaemonAnnouncement.read(file).orElseThrow());

        assertFalse(
                new DaemonAnnouncement(1, "b".repeat(64), 8, "1.0", "project", "/p").publish(file));
        assertEquals(first, DaemonAnnouncement.read(file).orElseThrow());
        try (var files = Files.list(file.getParent())) {
            assertEquals(1, files.count(), "No temporary file is left behind");
        }
    }

    @Test
    void removeOnlyTakesItsOwnFile() throws Exception {
        Path file = root("p/.quill").resolve("daemon-0123456789abcdef.json");
        new DaemonAnnouncement(4242, "a".repeat(64), 7, "1.0", "project", "/p").publish(file);
        DaemonAnnouncement.remove(file, "b".repeat(64));
        assertTrue(Files.exists(file));
        DaemonAnnouncement.remove(file, "a".repeat(64));
        assertFalse(Files.exists(file));
        DaemonAnnouncement.remove(file, "a".repeat(64)); // already gone: no error
    }

    @Test
    void unreadableOrPartialFileReadsAsEmpty() throws Exception {
        Path file = root("p/.quill").resolve("daemon-0123456789abcdef.json");
        assertTrue(DaemonAnnouncement.read(file).isEmpty());
        Files.writeString(file, "{\"port\":42");
        assertTrue(DaemonAnnouncement.read(file).isEmpty());
        Files.writeString(file, "{\"port\":0,\"token\":\"\"}");
        assertTrue(DaemonAnnouncement.read(file).isEmpty());
    }
}

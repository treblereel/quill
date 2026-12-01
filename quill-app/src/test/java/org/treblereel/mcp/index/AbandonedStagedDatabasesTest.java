package org.treblereel.mcp.index;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * caseflows (2026-11-21): 3.9 GB of staged index databases and journals from October, left by
 * indexing runs that were killed before publishing or discarding them.
 */
class AbandonedStagedDatabasesTest {
    @TempDir Path root;

    @Test
    void stagedDatabasesAndTheirJournalsAreRemovedAndEverythingElseIsKept() throws Exception {
        Path quill = Files.createDirectories(root.resolve(".quill"));
        String staged = ".1990cb02-5d61c2ddea4f.db." + UUID.randomUUID() + ".tmp";
        Files.write(quill.resolve(staged), new byte[1000]);
        Files.write(quill.resolve(staged + "-journal"), new byte[500]);
        Files.write(
                quill.resolve(".32954cbe-b22e1ffe1f9f.db." + UUID.randomUUID() + ".tmp-wal"),
                new byte[10]);
        Path published = Files.write(quill.resolve("5c049f4c-6ff6285cf066.db"), new byte[100]);
        Path refs = Files.writeString(quill.resolve("refs.json"), "{}");
        Path other =
                Files.writeString(quill.resolve(".refs.json." + UUID.randomUUID() + ".tmp"), "{}");
        Path lock = Files.write(quill.resolve("index.lock"), new byte[0]);

        long freed = ProjectIndexStore.removeAbandonedStagedDatabases(root);

        assertEquals(1510, freed);
        try (var left = Files.list(quill)) {
            assertEquals(4, left.count());
        }
        assertTrue(Files.exists(published));
        assertTrue(Files.exists(refs));
        assertTrue(Files.exists(other), "Only staged databases are this cleanup's business");
        assertTrue(Files.exists(lock));
        assertFalse(Files.exists(quill.resolve(staged)));
    }

    @Test
    void validationSidecarsWithoutTheirDatabaseGoToo() throws Exception {
        Path quill = Files.createDirectories(root.resolve(".quill"));
        Path kept = Files.write(quill.resolve("a.db"), new byte[10]);
        Path keptSidecar = Files.writeString(quill.resolve("a.db.validated"), "x");
        Files.writeString(quill.resolve("gone.db.validated"), "x");
        Files.writeString(quill.resolve(".a.db.validated." + UUID.randomUUID() + ".tmp"), "x");
        ProjectIndexStore.removeAbandonedStagedDatabases(root);
        try (var left = Files.list(quill)) {
            assertEquals(2, left.count());
        }
        assertTrue(Files.exists(kept));
        assertTrue(Files.exists(keptSidecar));
    }

    @Test
    void aProjectWithoutQuillDataIsLeftAlone() throws Exception {
        assertEquals(0, ProjectIndexStore.removeAbandonedStagedDatabases(root));
        assertFalse(Files.exists(root.resolve(".quill")));
    }
}

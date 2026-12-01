package org.treblereel.mcp.index;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.treblereel.mcp.mcp.JavaEvidenceFixture;

/**
 * caseflows (2026-11-21): each new Quill process ran PRAGMA quick_check over the 593 MB published
 * index before its first answer, though another process had checked the same unchanged file.
 */
class ValidatedDatabaseSidecarTest {
    @TempDir Path root;

    private Path published() throws Exception {
        JavaEvidenceFixture.index(root, "package p; class Fixture {}");
        Files.createDirectories(root.resolve(".quill"));
        Path db = Files.copy(root.resolve("index.db"), root.resolve(".quill/fixture.db"));
        Files.writeString(root.resolve(".quill/refs.json"), "{\"@worktree\":\"fixture\"}");
        return db;
    }

    @Test
    void aCheckOfAnUnchangedPublishedIndexCarriesOverToTheNextProcess() throws Exception {
        Path db = published();
        ProjectIndexStore.forgetValidations();
        int before = ProjectIndexStore.QUICK_CHECKS.get();
        assertNotNull(ProjectIndexStore.findBestAvailableDb(root));
        assertEquals(before + 1, ProjectIndexStore.QUICK_CHECKS.get());
        assertTrue(Files.exists(Path.of(db + ".validated")));

        ProjectIndexStore.forgetValidations(); // as a new process would start
        assertNotNull(ProjectIndexStore.findBestAvailableDb(root));
        assertEquals(
                before + 1, ProjectIndexStore.QUICK_CHECKS.get(), "The sidecar spares the check");

        // Any write changes the file's ctime: the old check no longer covers it.
        Files.setLastModifiedTime(db, FileTime.from(Instant.now().plusSeconds(5)));
        ProjectIndexStore.forgetValidations();
        assertNotNull(ProjectIndexStore.findBestAvailableDb(root));
        assertEquals(before + 2, ProjectIndexStore.QUICK_CHECKS.get());

        ProjectIndexStore.deleteDatabaseArtifacts(db);
        assertFalse(Files.exists(Path.of(db + ".validated")));
    }

    /**
     * caseflows (2026-11-22): after an upgrade to schema v36, prefetch opened the v35 index because
     * the old Quill's sidecar vouched for it, and failed with SchemaVersionException. A check only
     * carries over within the schema version that made it.
     */
    @Test
    void aSidecarOfAnotherSchemaVersionDoesNotSpareTheCheck() throws Exception {
        Path db = published();
        ProjectIndexStore.forgetValidations();
        assertNotNull(ProjectIndexStore.findBestAvailableDb(root));
        Path sidecar = Path.of(db + ".validated");
        String written = Files.readString(sidecar);
        assertTrue(
                written.contains("schema=" + org.treblereel.mcp.db.IndexSchema.VERSION), written);

        for (String older :
                new String[] {
                    written.replaceAll("(?m)^schema=.*\\R", ""),
                    written.replace(
                            "schema=" + org.treblereel.mcp.db.IndexSchema.VERSION,
                            "schema=" + (org.treblereel.mcp.db.IndexSchema.VERSION - 1))
                }) {
            Files.writeString(sidecar, older);
            ProjectIndexStore.forgetValidations();
            int before = ProjectIndexStore.QUICK_CHECKS.get();
            assertNotNull(ProjectIndexStore.findBestAvailableDb(root));
            assertEquals(before + 1, ProjectIndexStore.QUICK_CHECKS.get(), older);
        }
    }

    @Test
    void aStagedDatabaseIsAlwaysCheckedAndGetsNoSidecar() throws Exception {
        Path db = published();
        Path staged =
                Files.copy(
                        db,
                        root.resolve(
                                ".quill/.fixture.db.0f0e0d0c-0b0a-0908-0706-050403020100.tmp"));
        int before = ProjectIndexStore.QUICK_CHECKS.get();
        ProjectIndexStore.validateForPublication(staged);
        ProjectIndexStore.validateForPublication(staged);
        assertEquals(before + 2, ProjectIndexStore.QUICK_CHECKS.get());
        assertFalse(Files.exists(Path.of(staged + ".validated")));
    }
}

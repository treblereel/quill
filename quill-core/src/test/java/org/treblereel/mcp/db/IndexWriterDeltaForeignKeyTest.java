package org.treblereel.mcp.db;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jdbi.v3.core.Jdbi;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.treblereel.mcp.model.ClassMemberRecord;
import org.treblereel.mcp.model.ClassRecord;

/**
 * A delta write keeps some tables as they are and rewrites others; it must still refuse a result
 * whose rows point at rows that are gone, wherever they sit.
 */
class IndexWriterDeltaForeignKeyTest {
    @TempDir Path temp;

    private Jdbi base() {
        Path path = temp.resolve("index.db");
        IndexWriter.writeFresh(
                QuillDatabase.createForBulkLoad(path),
                new IndexFixture()
                        .classes(List.of(cls(1, "CLASS"), cls(2, "CLASS")))
                        .classMembers(List.of(member(1), member(2)))
                        .metadata(Map.of("index_id", "base"))
                        .snapshot());
        return QuillDatabase.openWritable(path);
    }

    @Test
    void aKeptRowPointingAtARemovedRowIsRefused() {
        Jdbi db = base();
        var snapshot =
                new IndexFixture()
                        .classes(List.of(cls(1, "CLASS")))
                        .metadata(Map.of("index_id", "next"))
                        .snapshot();

        var failure =
                assertThrows(
                        IllegalStateException.class,
                        () ->
                                IndexWriter.writeDelta(
                                        db,
                                        snapshot,
                                        Map.of("class_members", IndexWriter.TableScope.KEEP),
                                        Set.of()));
        assertEquals("Delta index update produced invalid foreign keys", failure.getMessage());
    }

    @Test
    void aKeptRowPointingAtAChangedRowStays() {
        Jdbi db = base();
        var snapshot =
                new IndexFixture()
                        .classes(List.of(cls(1, "CLASS"), cls(2, "INTERFACE")))
                        .metadata(Map.of("index_id", "next"))
                        .snapshot();

        IndexWriter.writeDelta(
                db, snapshot, Map.of("class_members", IndexWriter.TableScope.KEEP), Set.of());

        int members =
                db.withHandle(
                        h ->
                                h.createQuery("SELECT COUNT(*) FROM class_members")
                                        .mapTo(Integer.class)
                                        .one());
        assertEquals(2, members);
    }

    @Test
    void aRewrittenRowPointingAtAMissingRowIsRefused() {
        Jdbi db = base();
        var snapshot =
                new IndexFixture()
                        .classes(List.of(cls(1, "CLASS"), cls(2, "CLASS")))
                        .classMembers(List.of(member(1), member(3)))
                        .metadata(Map.of("index_id", "next"))
                        .snapshot();

        assertThrows(
                RuntimeException.class,
                () ->
                        IndexWriter.writeDelta(
                                db,
                                snapshot,
                                Map.of("class_members", IndexWriter.TableScope.OWNED),
                                Set.of(1, 3)));
    }

    private static ClassRecord cls(int id, String kind) {
        return new ClassRecord(
                id, "acme.C" + id, kind, null, List.of(), "C" + id + ".java", 1, false, 1);
    }

    private static ClassMemberRecord member(int classId) {
        return new ClassMemberRecord(
                classId,
                "METHOD",
                "run",
                "void run()",
                "()V",
                "void",
                List.of(),
                "public",
                List.of(),
                List.of(),
                List.of());
    }
}

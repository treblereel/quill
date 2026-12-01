package org.treblereel.mcp.mcp.support;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.file.Files;
import java.nio.file.Path;
import org.eclipse.jgit.api.Git;
import org.jdbi.v3.core.Jdbi;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.treblereel.mcp.core.WorktreeSnapshotCache;
import org.treblereel.mcp.mcp.JavaEvidenceFixture;
import org.treblereel.mcp.mcp.TestReads;

/**
 * Real use (caseflows and casehub, 2026-11): an active project's index lags some commit almost
 * always, and every answer then said stale_scope "repository", answer_confidence "low", whatever
 * the commits changed; the instructions send the agent to re-read such answers. A tool that names
 * its target class keeps its confidence when no change since the index bears on that class.
 */
class StaleScopeRelevanceTest {
    @TempDir Path root;

    private Jdbi indexedThenCommitted(String file, String text) throws Exception {
        Jdbi db = JavaEvidenceFixture.index(root, "package p; class Fixture {int value;}");
        try (var git = Git.init().setDirectory(root.toFile()).call()) {
            git.add().addFilepattern("src").call();
            var indexed = git.commit().setMessage("indexed").setSign(false).call();
            db.useHandle(
                    handle -> {
                        handle.execute(
                                "DELETE FROM metadata WHERE key IN ('last_commit', 'project_root')");
                        handle.execute(
                                "INSERT INTO metadata(key, value) VALUES ('last_commit', ?), ('project_root', ?)",
                                indexed.getName(),
                                root.toString());
                    });
            Path changed = root.resolve(file);
            Files.createDirectories(changed.getParent());
            Files.writeString(changed, text);
            git.add().addFilepattern(".").call();
            git.commit().setMessage("after indexing").setSign(false).call();
        }
        WorktreeSnapshotCache.shared().invalidate(root);
        return db;
    }

    private ObjectNode meta(Jdbi db, boolean withTarget) throws Exception {
        return TestReads.read(
                db,
                reader -> {
                    ObjectNode answer = new ObjectMapper().createObjectNode();
                    var cls = reader.symbols.findClassByName("p.Fixture").orElseThrow();
                    if (withTarget)
                        ToolResponseSupport.appendMeta(
                                answer, reader, 0, cls.sourceFile(), cls.module());
                    else ToolResponseSupport.appendMeta(answer, reader, 0);
                    return (ObjectNode) answer.path("_meta");
                });
    }

    @Test
    void commitsThatDoNotBearOnTheTargetLeaveItsAnswerConfident() throws Exception {
        Jdbi db =
                indexedThenCommitted(
                        "src/main/java/p/Unrelated.java", "package p; class Unrelated {}");

        ObjectNode meta = meta(db, true);

        assertEquals("unrelated_changes", meta.path("stale_scope").asText(), meta.toString());
        assertEquals("high", meta.path("answer_confidence").asText(), meta.toString());
        assertFalse(meta.path("stale_warning").asBoolean(true), meta.toString());
        assertEquals(1, meta.path("changes_since_index").path("files").asInt(), meta.toString());
        // Without a target nothing can be compared: the whole repository answer stays doubtful.
        assertEquals("repository", meta(db, false).path("stale_scope").asText());
    }

    @Test
    void aChangedFileThatNamesTheTargetKeepsTheDoubt() throws Exception {
        Jdbi db =
                indexedThenCommitted(
                        "src/main/java/p/User.java", "package p; class User { Fixture fixture; }");

        ObjectNode meta = meta(db, true);

        assertEquals("low", meta.path("answer_confidence").asText(), meta.toString());
        assertFalse(meta.path("stale_scope").asText().equals("unrelated_changes"), meta.toString());
    }

    /**
     * caseflows (2026-11-27): the stale-classes warning counted 172 modules by file times when 10
     * held the changed sources, and its command was a second request away. An answer the changes
     * bear on names the modules that hold them and the one command that compiles those.
     */
    @Test
    void anAnswerTheChangesBearOnNamesTheirModulesAndTheCompileCommand() throws Exception {
        Files.createDirectories(root.resolve("lib/src/main/java/q"));
        Files.writeString(
                root.resolve("pom.xml"),
                "<project><modelVersion>4.0.0</modelVersion><groupId>g</groupId><artifactId>app</artifactId>"
                        + "<version>1</version><packaging>pom</packaging><modules><module>lib</module></modules></project>");
        Files.writeString(
                root.resolve("lib/pom.xml"),
                "<project><modelVersion>4.0.0</modelVersion><parent><groupId>g</groupId><artifactId>app</artifactId>"
                        + "<version>1</version></parent><artifactId>lib</artifactId></project>");
        Jdbi db = JavaEvidenceFixture.index(root, "package p; class Fixture {int value;}");
        try (var git = Git.init().setDirectory(root.toFile()).call()) {
            git.add().addFilepattern(".").call();
            var indexed = git.commit().setMessage("indexed").setSign(false).call();
            db.useHandle(
                    handle -> {
                        handle.execute(
                                "DELETE FROM metadata WHERE key IN ('last_commit', 'project_root')");
                        handle.execute(
                                "INSERT INTO metadata(key, value) VALUES ('last_commit', ?), ('project_root', ?)",
                                indexed.getName(),
                                root.toString());
                    });
            Files.writeString(
                    root.resolve("lib/src/main/java/q/User.java"),
                    "package q; class User { p.Fixture fixture; }");
            git.add().addFilepattern(".").call();
            git.commit().setMessage("after indexing").setSign(false).call();
        }
        WorktreeSnapshotCache.shared().invalidate(root);

        ObjectNode meta = meta(db, true);

        assertEquals("low", meta.path("answer_confidence").asText(), meta.toString());
        var changes = meta.path("changes_since_index");
        assertEquals(1, changes.path("files").asInt(), meta.toString());
        assertEquals("[\"lib\"]", changes.path("modules").toString(), meta.toString());
        String compile = changes.path("compile").asText();
        // Which modules the command names is the verification plan's own choice.
        assertTrue(compile.contains("test-compile"), meta.toString());
    }

    @Test
    void aBuildFileChangeKeepsTheDoubt() throws Exception {
        Jdbi db = indexedThenCommitted("pom.xml", "<project/>");

        assertEquals("low", meta(db, true).path("answer_confidence").asText());
    }

    /** get_context answers for several classes: a change bearing on any of them keeps the doubt. */
    @Test
    void anAnswerAboutSeveralClassesIsConfidentOnlyWhenNoChangeBearsOnAny() throws Exception {
        Jdbi db =
                indexedThenCommitted(
                        "src/main/java/p/User.java", "package p; class User { Other other; }");

        ObjectNode unrelated =
                targets(db, "src/main/java/p/Fixture.java", "src/main/java/p/Thing.java");
        ObjectNode named =
                targets(db, "src/main/java/p/Fixture.java", "src/main/java/p/Other.java");

        assertEquals(
                "unrelated_changes", unrelated.path("stale_scope").asText(), unrelated.toString());
        assertEquals("low", named.path("answer_confidence").asText(), named.toString());
    }

    private ObjectNode targets(Jdbi db, String... sources) throws Exception {
        return TestReads.read(
                db,
                reader -> {
                    ObjectNode answer = new ObjectMapper().createObjectNode();
                    ToolResponseSupport.appendMetaForTargets(
                            answer, reader, 0, java.util.List.of(sources));
                    return (ObjectNode) answer.path("_meta");
                });
    }
}

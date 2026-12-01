package org.treblereel.mcp.index;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.eclipse.jgit.api.Git;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.treblereel.mcp.core.GitAnalyzer;
import org.treblereel.mcp.db.IndexFixture;
import org.treblereel.mcp.db.IndexWriter;
import org.treblereel.mcp.db.QuillDatabase;
import org.treblereel.mcp.model.ClassRecord;

/** Git history depends on HEAD only, so an update at the base's HEAD reads it from the base. */
class GitReuseTest {

    @TempDir Path repository;
    @TempDir Path databases;

    private Path project;
    private Git git;

    @BeforeEach
    void history() throws Exception {
        git = Git.init().setDirectory(repository.toFile()).call();
        project = Files.createDirectories(repository.resolve("service"));
        commit("service/src/A.java", "class A {}", "add A");
        commit("service/src/B.java", "class B {}", "add B");
        commit("README.md", "outside the project", "docs");
        commit("service/src/A.java", "class A { int x; }", "change A");
    }

    @Test
    void theBaseHistoryIsReusedWithTheCurrentClassIds() throws Exception {
        Path base = base(Map.of("src/A.java", 1, "src/B.java", 2));
        Map<String, Integer> current = Map.of("src/A.java", 7, "src/C.java", 9);

        assertEquals(
                GitAnalyzer.analyze(project, 5_000, current),
                DatabaseDelta.reusableGit(base, inputs("1.0"), project, current, 5_000));
    }

    @Test
    void newLinearCommitsExtendTheBaseHistory() throws Exception {
        Map<String, Integer> classes = Map.of("src/A.java", 1, "src/B.java", 2);
        Path base = base(classes);
        commit("service/src/B.java", "class B { int y; }", "change B");
        commit("NOTES.md", "outside", "notes");
        commit("service/src/C.java", "class C {}", "add C");
        Map<String, Integer> current = Map.of("src/A.java", 1, "src/B.java", 2, "src/C.java", 3);

        GitAnalyzer.GitAnalysisResult extended =
                DatabaseDelta.reusableGit(base, inputs("1.0"), project, current, 5_000);

        assertNotNull(extended);
        assertEquals(GitAnalyzer.analyze(project, 5_000, current), extended);
    }

    @Test
    void aMergeOrAFullWindowWalksTheWholeHistory() throws Exception {
        Map<String, Integer> classes = Map.of("src/A.java", 1, "src/B.java", 2);
        Path base = base(classes);
        commit("service/src/B.java", "class B { int y; }", "change B");
        assertNull(DatabaseDelta.reusableGit(base, inputs("1.0"), project, classes, 4));

        String main = git.getRepository().getBranch();
        git.checkout().setCreateBranch(true).setName("side").call();
        commit("service/src/D.java", "class D {}", "add D");
        git.checkout().setName(main).call();
        commit("service/src/E.java", "class E {}", "add E");
        git.merge().include(git.getRepository().resolve("side")).setCommit(false).call();
        git.commit()
                .setMessage("merge side")
                .setAuthor("Ann", "ann@example.com")
                .setSign(false)
                .call();
        assertEquals(2, git.log().setMaxCount(1).call().iterator().next().getParentCount());
        assertNull(DatabaseDelta.reusableGit(base, inputs("1.0"), project, classes, 5_000));
    }

    @Test
    void anotherIndexerOrNoBaseReanalyzes() throws Exception {
        Map<String, Integer> classes = Map.of("src/A.java", 1, "src/B.java", 2);
        Path base = base(classes);

        assertNull(DatabaseDelta.reusableGit(base, inputs("1.1"), project, classes, 5_000));
        assertNull(DatabaseDelta.reusableGit(null, inputs("1.0"), project, classes, 5_000));
    }

    private Path base(Map<String, Integer> classes) {
        GitAnalyzer.GitAnalysisResult history = GitAnalyzer.analyze(project, 5_000, classes);
        Path db = databases.resolve("base.db");
        IndexWriter.writeFresh(
                QuillDatabase.createForBulkLoad(db),
                new IndexFixture()
                        .classes(
                                classes.entrySet().stream()
                                        .map(
                                                e ->
                                                        new ClassRecord(
                                                                e.getValue(),
                                                                "p.C" + e.getValue(),
                                                                "CLASS",
                                                                null,
                                                                List.of(),
                                                                e.getKey(),
                                                                1,
                                                                false,
                                                                0))
                                        .toList())
                        .metadata(
                                Map.of(
                                        DatabaseDelta.INDEXER_VERSION,
                                        "1.0",
                                        "last_commit",
                                        history.headHash(),
                                        "git_scanned_commits",
                                        Integer.toString(history.scannedCommits()),
                                        "git_repository_commits",
                                        Integer.toString(history.repositoryCommits())))
                        .gitFileStats(history.fileStats())
                        .gitCommits(history.commits())
                        .gitCommitFiles(history.commitFiles())
                        .snapshot());
        return db;
    }

    private static Map<String, String> inputs(String version) {
        return Map.of(DatabaseDelta.INDEXER_VERSION, version);
    }

    private void commit(String path, String text, String message) throws Exception {
        Path file = repository.resolve(path);
        Files.createDirectories(file.getParent());
        Files.writeString(file, text);
        git.add().addFilepattern(path).call();
        git.commit().setMessage(message).setAuthor("Ann", "ann@example.com").setSign(false).call();
    }
}

package org.treblereel.mcp.index;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import org.eclipse.jgit.api.Git;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Real use (caseflows and casehub, 2026-11): agents reported Quill's uncommitted edits in every
 * task: a ".quill/" line in the tracked .gitignore and untracked .mcp.json, .codex/, .mvn/ and
 * AGENTS.md; an untracked AGENTS.md from Quill stopped a rebase once upstream added its own. In a
 * Git repository Quill now lists what it creates in the repository's local .git/info/exclude.
 */
class GitLocalExcludesTest {
    @TempDir Path root;

    private Git repository() throws Exception {
        Git git = Git.init().setDirectory(root.toFile()).call();
        Files.writeString(root.resolve(".gitignore"), "target/\n");
        Files.writeString(root.resolve("pom.xml"), "<project/>");
        git.add().addFilepattern(".").call();
        git.commit().setMessage("init").setSign(false).call();
        return git;
    }

    private String excludes() throws Exception {
        return Files.readString(root.resolve(".git/info/exclude"));
    }

    @Test
    void theIndexDirectoryGoesToTheLocalExcludeNotTheTrackedGitignore() throws Exception {
        try (Git git = repository()) {
            ProjectConfiguration.prepareForIndex(root, true);
            ProjectConfiguration.ignoreIndexDirectory(root);

            assertEquals("target/\n", Files.readString(root.resolve(".gitignore")));
            assertTrue(excludes().contains("/.quill/"), excludes());
            assertTrue(
                    git.status().call().isClean(), git.status().call().getUntracked().toString());
        }
    }

    @Test
    void onlyFilesQuillCreatedAndGitDoesNotTrackAreExcluded() throws Exception {
        try (Git git = repository()) {
            Set<String> before =
                    GitLocalExcludes.existing(root, ProjectConfiguration.CREATED_FILES);
            Files.writeString(root.resolve(".mcp.json"), "{}");
            Files.createDirectories(root.resolve(".codex"));
            Files.writeString(root.resolve(".codex/config.toml"), "");
            Files.writeString(root.resolve("AGENTS.md"), "quill");

            GitLocalExcludes.excludeCreated(root, ProjectConfiguration.CREATED_FILES, before);

            assertTrue(excludes().contains("/.mcp.json"), excludes());
            assertTrue(excludes().contains("/.codex/config.toml"), excludes());
            assertTrue(excludes().contains("/AGENTS.md"), excludes());
            assertFalse(excludes().contains("pom.xml"), excludes());
            assertTrue(
                    git.status().call().isClean(), git.status().call().getUntracked().toString());
        }
    }

    /** A file the user already had, tracked or not, is theirs to commit: it is never excluded. */
    @Test
    void aFileThatExistedBeforeIsNotExcluded() throws Exception {
        try (Git ignored = repository()) {
            Files.writeString(root.resolve("CLAUDE.md"), "my notes");
            Set<String> before =
                    GitLocalExcludes.existing(root, ProjectConfiguration.CREATED_FILES);
            Files.writeString(root.resolve("CLAUDE.md"), "my notes\nquill");

            GitLocalExcludes.excludeCreated(root, ProjectConfiguration.CREATED_FILES, before);

            assertFalse(
                    Files.exists(root.resolve(".git/info/exclude"))
                            && excludes().contains("CLAUDE.md"));
        }
    }

    @Test
    void cleanRemovesOnlyQuillsBlockAndKeepsTheUsersLines() throws Exception {
        try (Git ignored = repository()) {
            Files.createDirectories(root.resolve(".git/info"));
            Files.writeString(root.resolve(".git/info/exclude"), "# mine\n/notes.md\n");
            GitLocalExcludes.add(root, List.of(".quill/", ".mcp.json"));

            GitLocalExcludes.removeAll(root);

            assertEquals("# mine\n/notes.md\n", excludes());
        }
    }

    /** A project in a subdirectory of the repository lists its paths from the repository root. */
    @Test
    void aProjectBelowTheRepositoryRootIsExcludedByItsRepositoryPath() throws Exception {
        try (Git ignored = repository()) {
            Path project = Files.createDirectories(root.resolve("apps/one"));

            GitLocalExcludes.add(project, List.of(".quill/"));

            assertTrue(excludes().contains("/apps/one/.quill/"), excludes());
        }
    }
}

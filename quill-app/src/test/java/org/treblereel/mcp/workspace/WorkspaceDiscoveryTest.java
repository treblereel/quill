package org.treblereel.mcp.workspace;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class WorkspaceDiscoveryTest {

    @TempDir Path root;

    @Test
    void skipsLinkedWorktreeWhoseMainRepositoryIsInTheWorkspace() throws Exception {
        Path workspace = Files.createDirectories(root.resolve("workspace"));
        Path main = mainRepository(workspace.resolve("platform"));
        Path worktree = linkedWorktree(main, workspace.resolve("platform-pr785"), "platform-pr785");

        var discovery = discover(workspace);

        assertEquals(List.of("platform"), names(discovery));
        assertTrue(
                discovery.diagnostics().stream()
                        .anyMatch(
                                message ->
                                        message.contains(worktree.toString())
                                                && message.contains("linked checkout")),
                discovery.diagnostics().toString());
    }

    @Test
    void keepsLinkedWorktreeWhoseMainRepositoryIsOutsideTheWorkspace() throws Exception {
        Path workspace = Files.createDirectories(root.resolve("workspace"));
        Path main = mainRepository(root.resolve("elsewhere/engine"));
        linkedWorktree(main, workspace.resolve("engine-fix"), "engine-fix");

        var discovery = discover(workspace);

        assertEquals(List.of("engine-fix"), names(discovery));
        assertTrue(discovery.diagnostics().isEmpty(), discovery.diagnostics().toString());
    }

    @Test
    void gitFileWithoutCommonDirIsNotTreatedAsWorktree() throws Exception {
        Path main = mainRepository(root.resolve("app"));
        Path moduleGitDir = Files.createDirectories(main.resolve(".git/modules/library"));
        Path library = Files.createDirectories(main.resolve("library"));
        Files.writeString(library.resolve(".git"), "gitdir: ../.git/modules/library\n");
        Files.writeString(moduleGitDir.resolve("HEAD"), "ref: refs/heads/main\n");

        assertNull(WorkspaceDiscovery.mainWorkingTree(library));
        assertNull(WorkspaceDiscovery.mainWorkingTree(main));
    }

    private static Path mainRepository(Path directory) throws Exception {
        Files.createDirectories(directory.resolve(".git"));
        Files.writeString(directory.resolve(".git/HEAD"), "ref: refs/heads/main\n");
        return directory;
    }

    /** Mirrors the layout `git worktree add` writes. */
    private static Path linkedWorktree(Path main, Path directory, String name) throws Exception {
        Path gitDir = Files.createDirectories(main.resolve(".git/worktrees/" + name));
        Files.writeString(gitDir.resolve("commondir"), "../..\n");
        Files.writeString(gitDir.resolve("gitdir"), directory.resolve(".git") + "\n");
        Files.writeString(gitDir.resolve("HEAD"), "ref: refs/heads/" + name + "\n");
        Files.createDirectories(directory);
        Files.writeString(directory.resolve(".git"), "gitdir: " + gitDir + "\n");
        return directory;
    }

    private static WorkspaceDiscovery.Result discover(Path workspace) {
        return WorkspaceDiscovery.discover(
                new WorkspaceManifest(1, workspace, 1, List.of(".git", ".quill"), "fixture"));
    }

    private static List<String> names(WorkspaceDiscovery.Result discovery) {
        return discovery.repositories().stream().map(WorkspaceDiscovery.Repository::name).toList();
    }
}

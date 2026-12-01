package org.treblereel.mcp.command;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.treblereel.mcp.workspace.WorkspaceDiscovery;

/**
 * Real use 2026-11-22/23: no casehub session, at the root or in a repository, ever got a prefetch
 * packet; workspace configuration skipped the hooks.
 */
class WorkspaceClientConfigurationTest {

    @TempDir Path root;

    @Test
    void theRootGetsTheWorkspaceHookAndEachRepositoryItsOwnProjectHook() throws Exception {
        Path repository = Files.createDirectories(root.resolve("service"));
        Files.writeString(repository.resolve("pom.xml"), "<project/>");
        String binary = root.resolve("bin/quill").toString();

        WorkspaceClientConfiguration.install(
                root,
                List.of(new WorkspaceDiscovery.Repository("service", repository, "service")),
                false,
                binary);

        String atRoot = Files.readString(root.resolve(".claude/settings.json"));
        assertTrue(
                atRoot.contains("prefetch --workspace '" + root.toAbsolutePath().normalize() + "'"),
                atRoot);
        String inRepository = Files.readString(repository.resolve(".claude/settings.json"));
        assertTrue(
                inRepository.contains(
                        "prefetch --project '" + repository.toAbsolutePath().normalize() + "'"),
                inRepository);
        assertTrue(
                Files.readString(repository.resolve(".codex/hooks.json"))
                        .contains("prefetch --project"));
    }
}

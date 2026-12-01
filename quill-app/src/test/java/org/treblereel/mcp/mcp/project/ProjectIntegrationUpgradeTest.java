package org.treblereel.mcp.mcp.project;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.treblereel.mcp.index.ProjectConfiguration;
import org.treblereel.mcp.workspace.SingleProjectScope;

/** A server start brings a project's integrations up to this Quill, instructions included. */
class ProjectIntegrationUpgradeTest {

    @TempDir Path root;

    @Test
    void aServerStartRefreshesInstructionsAnOlderQuillWrote() throws Exception {
        Files.writeString(root.resolve("pom.xml"), "<project/>");
        Files.writeString(
                root.resolve("CLAUDE.md"),
                "<!-- quill:managed:start -->\n<!-- quill:instructions:v5 -->\nold\n"
                        + "<!-- quill:managed:end -->\n");
        SingleProjectScope scope = new SingleProjectScope();
        scope.register(root);

        new ProjectRegistry(scope).upgradeProjectIntegrations();

        assertEquals(
                ProjectConfiguration.InstructionsState.CURRENT,
                ProjectConfiguration.inspectClaudeMd(root));
    }
}

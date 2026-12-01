package org.treblereel.mcp.mcp.project;

import static org.junit.jupiter.api.Assertions.assertFalse;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.treblereel.mcp.workspace.WorkspaceManifestStore;
import org.treblereel.mcp.workspace.WorkspaceProjectScope;

/**
 * casehub (2026-11-22): the first preparation of every workspace project failed with a
 * NullPointerException and ran again a second later, because it read the set of projects before the
 * first discovery had published it.
 */
class WorkspaceFirstPreparationTest {
    @TempDir Path workspace;

    @Test
    void theFirstPreparationOfAWorkspaceProjectDoesNotFail() throws Exception {
        WorkspaceManifestStore.initialize(workspace, 1);
        // Enough projects that the first ones prepare while the rest are still being observed.
        for (int i = 0; i < 40; i++) {
            String name = "project" + i;
            Path root = Files.createDirectories(workspace.resolve(name));
            Files.createDirectories(root.resolve(".git"));
            Files.writeString(
                    root.resolve("pom.xml"),
                    "<project><modelVersion>4.0.0</modelVersion><groupId>g</groupId><artifactId>"
                            + name
                            + "</artifactId><version>1</version></project>");
        }
        PrintStream original = System.err;
        var captured = new ByteArrayOutputStream();
        System.setErr(new PrintStream(captured, true, StandardCharsets.UTF_8));
        try (var registry = new ProjectRegistry(new WorkspaceProjectScope(workspace))) {
            registry.prewarmAsync().get(60, TimeUnit.SECONDS);
        } finally {
            System.setErr(original);
        }
        String log = captured.toString(StandardCharsets.UTF_8);
        assertFalse(log.contains("NullPointerException"), log);
    }
}

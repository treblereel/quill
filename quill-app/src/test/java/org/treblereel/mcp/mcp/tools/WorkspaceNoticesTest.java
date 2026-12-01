package org.treblereel.mcp.mcp.tools;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * casehub workspace (2026-11-21): every query carried 314 lines (1324 more cut) of "Worktree ...:
 * linked checkout of ...; skipped". Notices are summarized by reason once there are more than a
 * few.
 */
class WorkspaceNoticesTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    private static JsonNode summary(ObjectNode root, String reason) {
        return summary(root, "uninitialized_summary", reason);
    }

    private static JsonNode summary(ObjectNode root, String key, String reason) {
        for (JsonNode entry : root.path(key))
            if (reason.equals(entry.path("reason").asText())) return entry;
        throw new AssertionError(reason + " not in " + root);
    }

    @Test
    void manyNoticesAreSummarizedByReason() {
        List<String> notices = new ArrayList<>();
        for (int i = 0; i < 300; i++)
            notices.add(
                    "Worktree /work/engine-"
                            + i
                            + ": linked checkout of /work/engine; skipped, its main repository is indexed");
        for (int i = 0; i < 20; i++)
            notices.add(
                    "Worktree /work/platform-"
                            + i
                            + ": linked checkout of /work/platform; skipped, its main repository is indexed");
        notices.add("Submodule /work/engine/docs: uninitialized; initialize/build it explicitly");
        notices.add("Could not inspect /work/tmp: permission denied");
        ObjectNode root = JSON.createObjectNode();
        WorkspaceNotices.append(root, notices);

        // A notice of no known reason may be a real failure: it stays listed in full.
        assertEquals(
                "[\"Could not inspect /work/tmp: permission denied\"]",
                root.path("uninitialized").toString());
        JsonNode worktrees = summary(root, "linked_worktree_skipped");
        assertEquals(320, worktrees.path("count").asInt(), root.toString());
        assertEquals(
                "[\"/work/engine\",\"/work/platform\"]", worktrees.path("repositories").toString());
        assertEquals(3, worktrees.path("examples").size());
        assertEquals(1, summary(root, "submodule_not_initialized").path("count").asInt());
        assertTrue(root.toString().length() < 2_000, root.toString().length() + "");
    }

    @Test
    void workspaceDiagnosticsKeepFailuresVisibleBehindManySkippedWorktrees() {
        List<String> diagnostics = new ArrayList<>();
        for (int i = 0; i < 40; i++)
            diagnostics.add(
                    "Worktree /work/engine-"
                            + i
                            + ": linked checkout of /work/engine; skipped, its main repository is indexed");
        diagnostics.add("Repository 'agency' query failed: index missing");
        ObjectNode root = JSON.createObjectNode();
        WorkspaceResponses.appendDiagnostics(root, diagnostics);

        assertEquals(41, root.path("diagnostic_count").asInt(), root.toString());
        assertEquals(
                "[\"Repository 'agency' query failed: index missing\"]",
                root.path("diagnostics").toString());
        assertEquals(
                40,
                summary(root, "diagnostics_summary", "linked_worktree_skipped")
                        .path("count")
                        .asInt());
    }

    @Test
    void aFewNoticesStayAsTheyAre() {
        ObjectNode root = JSON.createObjectNode();
        WorkspaceNotices.append(
                root,
                List.of(
                        "Worktree /work/engine-1: linked checkout of /work/engine; skipped, its main repository is indexed",
                        "Submodule unavailable: /work/engine/docs"));
        assertEquals(2, root.path("uninitialized").size(), root.toString());
        assertFalse(root.has("uninitialized_summary"), root.toString());
    }

    @Test
    void noNoticesAddNothing() {
        ObjectNode root = JSON.createObjectNode();
        WorkspaceNotices.append(root, List.of());
        assertTrue(root.isEmpty(), root.toString());
    }
}

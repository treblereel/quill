package org.treblereel.mcp.mcp.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

class ResponseBudgetTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    /**
     * Claude Code refuses an MCP result past about 25k tokens: across recorded sessions it took
     * Quill answers of up to 49,865 characters and refused every one from 57,515 up.
     */
    @Test
    void theDefaultBudgetFitsAnAnswerClaudeCodeAccepts() throws Exception {
        ObjectNode root = JSON.createObjectNode();
        var items = root.putArray("items");
        for (int i = 0; i < 520; i++) {
            items.addObject().put("id", i).put("payload", "x".repeat(100));
        }
        assertTrue(root.toString().length() > 57_000);

        String result = ResponseBudget.apply(root.toString());

        assertTrue(result.getBytes(StandardCharsets.UTF_8).length < 49_865);
    }

    @Test
    void leavesResponsesWithinBudgetUntouched() {
        String json = "{\"items\":[1,2,3]}";
        assertEquals(json, ResponseBudget.apply(json, 1024));
    }

    @Test
    void truncatesLargestArraysAndReportsOmissions() throws Exception {
        ObjectNode root = JSON.createObjectNode();
        var items = root.putArray("items");
        for (int i = 0; i < 100; i++) {
            items.addObject().put("id", i).put("payload", "x".repeat(100));
        }

        String result = ResponseBudget.apply(root.toString(), 2048);
        var parsed = JSON.readTree(result);

        assertTrue(result.getBytes(StandardCharsets.UTF_8).length <= 2048);
        assertTrue(parsed.path("_response_budget").path("truncated").asBoolean());
        assertEquals(
                100,
                parsed.path("_response_budget").path("original_bytes").asInt() > 0
                        ? parsed.path("items").size()
                                + parsed.path("_response_budget")
                                        .path("omitted_items")
                                        .path("items")
                                        .asInt()
                        : -1);
        assertTrue(parsed.path("items").size() < 100);
    }

    /**
     * casehub workspace search_classes (2026-11-21): 314 skipped-worktree notices stayed while the
     * budget dropped all four matching classes, whose entries were larger than one notice.
     */
    @Test
    void diagnosticsAreTrimmedBeforeAnyResult() throws Exception {
        ObjectNode root = JSON.createObjectNode();
        var projects = root.putArray("projects");
        var classes =
                projects.addObject()
                        .put("project", "platform")
                        .putObject("data")
                        .putArray("classes");
        for (int i = 0; i < 4; i++)
            classes.addObject()
                    .put("class", "io.casehub.platform.StepKeywords" + i)
                    .put(
                            "source",
                            "platform/src/main/java/io/casehub/platform/StepKeywords" + i + ".java")
                    .put("evidence", "x".repeat(400));
        var notices = root.putArray("uninitialized");
        for (int i = 0; i < 400; i++)
            notices.add(
                    "Worktree /work/engine-" + i + ": linked checkout of /work/engine; skipped");
        var warnings = root.putArray("project_warnings");
        for (int i = 0; i < 50; i++)
            warnings.addObject().put("project", "p" + i).put("status", "build_required");

        String result = ResponseBudget.apply(root.toString(), 8 * 1024);
        var parsed = JSON.readTree(result);

        assertTrue(
                result.getBytes(StandardCharsets.UTF_8).length <= 8 * 1024, result.length() + "");
        assertEquals(
                4, parsed.path("projects").path(0).path("data").path("classes").size(), result);
        assertFalse(
                parsed.path("_response_budget")
                        .path("omitted_items")
                        .has("projects[].data.classes"),
                result);
        assertTrue(parsed.path("uninitialized").size() < 400, result);
    }
}

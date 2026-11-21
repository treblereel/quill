package org.treblereel.mcp.mcp.tools;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * How answers from several projects are combined. casehub workspace search_classes (2026-11-21): 32
 * of 33 project entries were empty ({@code classes: []}, about 890 characters each).
 */
class ProjectFanOutTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    private static ProjectQueryExecutor.QueryResult result(String project, int total) {
        ObjectNode data = JSON.createObjectNode();
        var classes = data.putArray("classes");
        for (int i = 0; i < total; i++) classes.addObject().put("class", project + ".C" + i);
        data.put("showing", total).put("total", total);
        return new ProjectQueryExecutor.QueryResult(project, data, null);
    }

    private static ObjectNode combine(List<ProjectQueryExecutor.QueryResult> results) {
        ObjectNode root = JSON.createObjectNode();
        QuillTools.appendProjectResults(root, results);
        return root;
    }

    @Test
    void projectsWithoutMatchesCollapseIntoACount() {
        ObjectNode root =
                combine(List.of(result("platform", 2), result("agency", 0), result("engine", 0)));
        assertEquals(1, root.path("projects").size(), root.toString());
        assertEquals("platform", root.path("projects").path(0).path("project").asText());
        assertEquals(
                2, root.path("projects_without_matches").path("count").asInt(), root.toString());
        assertEquals(
                "[\"agency\",\"engine\"]",
                root.path("projects_without_matches").path("examples").toString());
        assertFalse(root.path("projects_without_matches").path("has_more").asBoolean());
    }

    @Test
    void atMostFiveExamplesAreNamed() {
        List<ProjectQueryExecutor.QueryResult> results = new ArrayList<>();
        results.add(result("platform", 1));
        for (int i = 0; i < 7; i++) results.add(result("empty" + i, 0));
        ObjectNode root = combine(results);
        assertEquals(7, root.path("projects_without_matches").path("count").asInt());
        assertEquals(5, root.path("projects_without_matches").path("examples").size());
        assertTrue(root.path("projects_without_matches").path("has_more").asBoolean());
    }

    @Test
    void withNoMatchAnywhereOneEmptyAnswerStaysWhole() {
        // It may carry suggestions (did-you-mean) that explain the empty result.
        ObjectNode root =
                combine(List.of(result("agency", 0), result("engine", 0), result("platform", 0)));
        assertEquals(1, root.path("projects").size(), root.toString());
        assertTrue(root.path("projects").path(0).has("data"), root.toString());
        assertEquals(
                3, root.path("projects_without_matches").path("count").asInt(), root.toString());
    }

    @Test
    void failuresAreStillCountedApart() {
        ObjectNode root =
                combine(
                        List.of(
                                result("platform", 1),
                                result("agency", 0),
                                new ProjectQueryExecutor.QueryResult(
                                        "broken", null, "index missing")));
        assertEquals(1, root.path("projects").size(), root.toString());
        assertEquals(1, root.path("skipped_projects").asInt(), root.toString());
        assertEquals(
                1, root.path("projects_without_matches").path("count").asInt(), root.toString());
    }
}

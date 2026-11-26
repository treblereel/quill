package org.treblereel.mcp.mcp.support;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

/**
 * Real use (casehub workspace, 2026-11-26): search_classes("*Race*") answered 44.6K characters, of
 * which 13.8K were 26 full warnings about projects where nothing matched (stale indexes, builds
 * required) and 1.7K about projects not searched. Those projects say only that the search may have
 * missed something there: their name and reason. Projects with results keep their warnings whole.
 */
class WorkspaceAnswerWarningsTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    private static ObjectNode warning(String project, String reason) {
        return JSON.createObjectNode()
                .put("project", project)
                .put("reason", reason)
                .put("message", "Compiled main classes are older than project build inputs")
                .put(
                        "recommended_action",
                        "Decide whether to run the project's Maven compile command")
                .put("project_root", "/workspace/" + project);
    }

    @Test
    void warningsOfProjectsWithoutResultsShrinkToNameAndReason() {
        ObjectNode answer = JSON.createObjectNode();
        answer.putArray("projects").addObject().put("project", "engine").putObject("data");
        answer.putArray("project_warnings")
                .add(warning("engine", "classes_stale"))
                .add(warning("aml", "build_required"))
                .add(warning("ledger", "classes_stale"));
        answer.putArray("unavailable_projects").add(warning("docs", "unsupported_project"));

        ProjectAvailabilityResponses.compactUnrelatedWarnings(answer);

        assertEquals(1, answer.path("project_warnings").size(), answer.toString());
        assertEquals("engine", answer.path("project_warnings").get(0).path("project").asText());
        assertEquals(
                "[\"aml: build_required\",\"ledger: classes_stale\"]",
                answer.path("projects_with_warnings_and_no_results").toString());
        assertEquals(
                "[\"docs: unsupported_project\"]", answer.path("unavailable_projects").toString());
    }

    @Test
    void anAnswerWithoutResultsKeepsItsWarningsWhole() {
        ObjectNode answer = JSON.createObjectNode();
        answer.putArray("projects");
        answer.putArray("project_warnings").add(warning("aml", "build_required"));

        ProjectAvailabilityResponses.compactUnrelatedWarnings(answer);

        assertEquals(
                "build_required", answer.path("project_warnings").get(0).path("reason").asText());
        assertFalse(answer.has("projects_with_warnings_and_no_results"));
    }
}

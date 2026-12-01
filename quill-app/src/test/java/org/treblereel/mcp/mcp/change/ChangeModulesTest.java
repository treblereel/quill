package org.treblereel.mcp.mcp.change;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.treblereel.mcp.model.ModuleClasspathRecord;

/**
 * Real use (caseflows, 2026-11): change_session blocked nearly every answer on modules the change
 * does not touch: a failed test from the last build of another module, or test classes older than
 * their sources in desiredstate/core and cognition/jpa, which stayed so for weeks. A change
 * concerns its targets' modules, the modules that depend on them, and the modules whose tests use
 * them; only those block it.
 */
class ChangeModulesTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    private static ModuleClasspathRecord edge(String from, String to, int distance) {
        return new ModuleClasspathRecord(
                from, to, distance, distance == 0 ? "self" : "project_dependency");
    }

    @Test
    void aChangeConcernsItsModulesTheirDependentsAndTheModulesOfTestsUsingThem() {
        var classpath =
                List.of(
                        edge("api", "api", 0),
                        edge("core", "api", 1),
                        edge("app", "core", 1),
                        edge("app", "api", 2),
                        edge("tools", "tools", 0));

        Set<String> modules = ChangeModules.of(Set.of("api"), classpath, Set.of("it-tests"));

        assertEquals(Set.of("api", "core", "app", "it-tests"), modules);
    }

    private static ObjectNode problem(String module, String category) {
        ObjectNode problem = JSON.createObjectNode().put("category", category);
        if (module != null) problem.put("module", module);
        return problem;
    }

    @Test
    void problemsOutsideTheChangesModulesDoNotBlockIt() {
        ObjectNode diagnostics =
                JSON.createObjectNode().put("build_status", "failed").put("total", 2);
        diagnostics
                .putArray("problems")
                .add(problem("tools", "test_failure"))
                .add(problem("tools", "compilation"));

        ChangeModules.scopeDiagnostics(diagnostics, Set.of("api", "core"));

        assertEquals(0, diagnostics.path("total").asInt(), diagnostics.toString());
        assertEquals("failed_outside_change", diagnostics.path("build_status").asText());
        assertEquals(2, diagnostics.path("outside_change").path("problems").asInt());
        assertEquals("[\"tools\"]", diagnostics.path("outside_change").path("modules").toString());
    }

    /** A problem in a module of the change, or one no module can be told for, still blocks. */
    @Test
    void problemsInTheChangesModulesOrWithoutAModuleStillBlock() {
        ObjectNode diagnostics =
                JSON.createObjectNode().put("build_status", "failed").put("total", 3);
        diagnostics
                .putArray("problems")
                .add(problem("core", "compilation"))
                .add(problem(null, "test_failure"))
                .add(problem("tools", "compilation"));

        ChangeModules.scopeDiagnostics(diagnostics, Set.of("api", "core"));

        assertEquals(2, diagnostics.path("total").asInt(), diagnostics.toString());
        assertEquals("failed", diagnostics.path("build_status").asText());
        assertEquals(2, diagnostics.path("problems").size());
    }

    /** Diagnostics cut by a page cannot be told apart: they stay as they are. */
    @Test
    void aTruncatedListOfProblemsIsLeftAlone() {
        ObjectNode diagnostics =
                JSON.createObjectNode()
                        .put("build_status", "failed")
                        .put("total", 40)
                        .put("has_more", true);
        diagnostics.putArray("problems").add(problem("tools", "compilation"));

        ChangeModules.scopeDiagnostics(diagnostics, Set.of("api"));

        assertEquals(40, diagnostics.path("total").asInt());
        assertEquals("failed", diagnostics.path("build_status").asText());
    }

    @Test
    void staleTestOutputsOutsideTheChangesModulesLeaveTheAffectedTestsComplete() {
        ObjectNode impact =
                JSON.createObjectNode()
                        .put("answer_complete", false)
                        .put("traversal_truncated", false);
        ObjectNode coverage = impact.putObject("test_index_coverage").put("status", "partial");
        coverage.putArray("indexed_modules").add("api").add("tools");
        coverage.putArray("stale_modules").add("tools");
        coverage.putArray("missing_modules");
        coverage.putArray("missing_classpath_modules");

        ChangeModules.scopeCoverage(impact, Set.of("api", "core"));

        assertTrue(impact.path("answer_complete").asBoolean(), impact.toString());
        assertEquals(
                "[\"tools\"]",
                impact.path("test_index_coverage").path("outside_change_modules").toString());

        coverage.withArray("missing_modules").add("core");
        impact.put("answer_complete", false);
        ChangeModules.scopeCoverage(impact, Set.of("api", "core"));
        assertFalse(impact.path("answer_complete").asBoolean(), impact.toString());
    }
}

package org.treblereel.mcp.mcp.change;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import org.treblereel.mcp.core.Json;
import org.treblereel.mcp.db.ReadQueryContext;
import org.treblereel.mcp.model.ModuleClasspathRecord;

/**
 * The modules a change concerns: its targets' modules, the modules that see them on their classpath
 * at any distance, and the modules whose tests use the targets (test-scoped dependencies may be
 * absent from the classpath graph). Real use (caseflows, 2026-11): change_session blocked nearly
 * every answer on other modules: a failed test of another module in the last build, or test classes
 * older than their sources in modules nobody touched for weeks. Only problems and coverage gaps in
 * these modules block a change; the rest is stated as outside it. Anything that cannot be placed in
 * a module still blocks.
 */
final class ChangeModules {

    private ChangeModules() {}

    /** The change's modules, or null when no target's module is known. */
    static Set<String> of(ReadQueryContext reader, JsonNode context) {
        Set<String> targets = new TreeSet<>();
        for (JsonNode target : context.path("contexts")) {
            String module = target.path("resolution").path("module").asText("");
            if (!module.isEmpty()) targets.add(module);
        }
        if (targets.isEmpty()) return null;
        Set<String> testModules = new TreeSet<>();
        for (JsonNode test : context.path("impacted_tests").path("tests")) {
            String type = test.path("class").asText("");
            if (type.isEmpty()) continue;
            reader.symbols
                    .findClassByName(type)
                    .map(cls -> cls.module() == null ? "." : cls.module())
                    .ifPresent(testModules::add);
        }
        return of(targets, reader.index.findAllModuleClasspath(), testModules);
    }

    static Set<String> of(
            Set<String> targets,
            Collection<ModuleClasspathRecord> classpath,
            Set<String> testModules) {
        Set<String> modules = new TreeSet<>(targets);
        for (ModuleClasspathRecord entry : classpath)
            if (entry.distance() > 0 && targets.contains(entry.visibleModule()))
                modules.add(entry.applicationModule());
        modules.addAll(testModules);
        return modules;
    }

    /**
     * Keeps the problems of the change's modules and those without a module; the others are counted
     * under outside_change. A list cut by a page is left whole.
     */
    static void scopeDiagnostics(ObjectNode diagnostics, Set<String> modules) {
        if (modules == null || diagnostics.path("has_more").asBoolean()) return;
        if (!(diagnostics.path("problems") instanceof ArrayNode problems) || problems.isEmpty())
            return;
        List<JsonNode> kept = new ArrayList<>();
        Set<String> outside = new TreeSet<>();
        int moved = 0;
        for (JsonNode problem : problems) {
            String module = problem.path("module").asText("");
            if (module.isEmpty() || modules.contains(module)) kept.add(problem);
            else {
                outside.add(module);
                moved++;
            }
        }
        if (moved == 0) return;
        problems.removeAll();
        kept.forEach(problems::add);
        diagnostics.put("total", Math.max(0, diagnostics.path("total").asInt() - moved));
        if (kept.isEmpty() && diagnostics.path("build_status").asText().equals("failed"))
            diagnostics.put("build_status", "failed_outside_change");
        ObjectNode note = diagnostics.putObject("outside_change");
        note.put("problems", moved);
        note.set("modules", Json.MAPPER.valueToTree(outside));
        note.put("blocking", false);
    }

    /**
     * The affected tests are complete when the test outputs of the change's modules are indexed and
     * current; gaps in other modules are listed under outside_change_modules.
     */
    static void scopeCoverage(ObjectNode impact, Set<String> modules) {
        if (modules == null || !(impact.path("test_index_coverage") instanceof ObjectNode coverage))
            return;
        if (coverage.path("status").asText().equals("none")
                || impact.path("traversal_truncated").asBoolean()) return;
        Set<String> gaps = new TreeSet<>();
        for (String field :
                List.of("stale_modules", "missing_modules", "missing_classpath_modules"))
            coverage.path(field).forEach(module -> gaps.add(module.asText()));
        if (gaps.isEmpty()) return;
        boolean inside = gaps.stream().anyMatch(modules::contains);
        Set<String> outside = new TreeSet<>(gaps);
        outside.removeAll(modules);
        if (!outside.isEmpty())
            coverage.set("outside_change_modules", Json.MAPPER.valueToTree(outside));
        if (!inside) {
            impact.put("answer_complete", true);
            coverage.put("complete_for_change", true);
        }
    }
}

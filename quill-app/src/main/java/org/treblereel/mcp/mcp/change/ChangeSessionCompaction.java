package org.treblereel.mcp.mcp.change;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

/**
 * Removes what a change_session answer states twice. Real use (caseflows and casehub, 2026-11): 38
 * answers averaged 9K characters, up to 24K; the largest parts were a dependency's file path that
 * its class and module give, every member of each target with its full signature, and a list of
 * indexed test modules beside a limitation repeating the stale ones.
 */
final class ChangeSessionCompaction {

    static final int SNAPSHOT_MEMBERS = 6;
    private static final String STALE_OUTPUTS =
            "Compiled test outputs are older than test sources for modules:";

    private ChangeSessionCompaction() {}

    static void apply(ObjectNode answer) {
        JsonNode plan = answer.path("plan");
        if (plan.path("dependency_review") instanceof ArrayNode review)
            review.forEach(ChangeSessionCompaction::dropConventionalFile);
        if (plan.path("test_plan") instanceof ObjectNode testPlan) compactTestPlan(testPlan);
        JsonNode snapshot =
                answer.path("directive").path("primary_action").path("evidence_snapshot");
        if (snapshot instanceof ArrayNode targets)
            targets.forEach(ChangeSessionCompaction::capMembers);
        else if (snapshot.path("targets") instanceof ArrayNode targets)
            targets.forEach(ChangeSessionCompaction::capMembers);
    }

    /** The file of a class at module/src/main|test/java/package/Class.java goes without saying. */
    private static void dropConventionalFile(JsonNode row) {
        if (!(row instanceof ObjectNode object)) return;
        String type = object.path("class").asText(""), file = object.path("file").asText("");
        if (type.isEmpty() || file.isEmpty()) return;
        String module = object.path("module").asText(".");
        String prefix = module.equals(".") || module.isEmpty() ? "" : module + "/";
        String path = type.replaceFirst("\\$.*", "").replace('.', '/') + ".java";
        if (file.equals(prefix + "src/main/java/" + path)
                || file.equals(prefix + "src/test/java/" + path)) object.remove("file");
    }

    private static void compactTestPlan(ObjectNode testPlan) {
        if (testPlan.path("test_index_coverage") instanceof ObjectNode coverage
                && coverage.path("indexed_modules") instanceof ArrayNode indexed) {
            if (!coverage.has("indexed_modules_count"))
                coverage.put("indexed_modules_count", indexed.size());
            coverage.remove("indexed_modules");
            coverage.remove("indexed_modules_has_more");
        }
        if (testPlan.path("test_index_coverage").path("stale_modules").isArray()
                && testPlan.path("limitations") instanceof ArrayNode limitations)
            for (int i = limitations.size() - 1; i >= 0; i--)
                if (limitations.get(i).asText().startsWith(STALE_OUTPUTS)) limitations.remove(i);
    }

    /** The first members of a target, with their count and where the rest are. */
    private static void capMembers(JsonNode target) {
        if (!(target instanceof ObjectNode object)
                || !(object.path("member_contracts") instanceof ArrayNode members)
                || members.size() <= SNAPSHOT_MEMBERS) return;
        int total = members.size();
        while (members.size() > SNAPSHOT_MEMBERS) members.remove(members.size() - 1);
        object.put("member_contracts_total", total);
        object.put("more_members_from", "get_symbol_details for " + object.path("class").asText());
    }
}

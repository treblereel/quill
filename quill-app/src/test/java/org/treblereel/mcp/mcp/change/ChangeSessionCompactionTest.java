package org.treblereel.mcp.mcp.change;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

/**
 * Real use (caseflows and casehub, 2026-11): 38 change_session answers averaged 9K characters, up
 * to 24K. The largest parts restated what the rest already says: a dependency's file path its class
 * and module give (1.6K), every member of each target with its full signature (1.3K), and a list of
 * indexed test modules (5 shown of 562) beside a limitation repeating the stale modules.
 */
class ChangeSessionCompactionTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void aDependencysConventionalFileGoesAndAnyOtherStays() {
        ObjectNode answer = JSON.createObjectNode();
        ArrayNode review = answer.putObject("plan").putArray("dependency_review");
        review.addObject()
                .put("class", "io.x.FooTest")
                .put("module", "app/shared")
                .put("file", "app/shared/src/test/java/io/x/FooTest.java")
                .put("usage_kind", "constructor_call");
        review.addObject()
                .put("class", "io.x.Bar")
                .put("module", ".")
                .put("file", "src/main/java/io/x/Bar.java");
        review.addObject()
                .put("class", "io.x.Gen")
                .put("module", "app")
                .put("file", "app/target/generated-sources/io/x/Gen.java");

        ChangeSessionCompaction.apply(answer);

        assertFalse(review.get(0).has("file"), review.toString());
        assertEquals("constructor_call", review.get(0).path("usage_kind").asText());
        assertFalse(review.get(1).has("file"), review.toString());
        assertEquals(
                "app/target/generated-sources/io/x/Gen.java", review.get(2).path("file").asText());
    }

    @Test
    void theTestPlanCountsIndexedModulesAndStatesStaleOnesOnce() {
        ObjectNode answer = JSON.createObjectNode();
        ObjectNode testPlan = answer.putObject("plan").putObject("test_plan");
        ObjectNode coverage = testPlan.putObject("test_index_coverage");
        coverage.putArray("indexed_modules").add("api").add("core");
        coverage.put("indexed_modules_count", 562).put("indexed_modules_has_more", true);
        coverage.putArray("stale_modules").add("cognition/jpa");
        testPlan.putArray("limitations")
                .add("Compiled test outputs are older than test sources for modules: cognition/jpa")
                .add("Git co-change evidence is unavailable");

        ChangeSessionCompaction.apply(answer);

        assertFalse(coverage.has("indexed_modules"), coverage.toString());
        assertFalse(coverage.has("indexed_modules_has_more"), coverage.toString());
        assertEquals(562, coverage.path("indexed_modules_count").asInt());
        assertEquals(
                "[\"Git co-change evidence is unavailable\"]",
                testPlan.path("limitations").toString());
    }

    @Test
    void aSnapshotStatesSixMembersOfATargetAndWhereTheRestAre() {
        ObjectNode answer = JSON.createObjectNode();
        ObjectNode target =
                answer.putObject("directive")
                        .putObject("primary_action")
                        .putArray("evidence_snapshot")
                        .addObject()
                        .put("class", "io.x.AppSchema");
        ArrayNode members = target.putArray("member_contracts");
        for (int i = 0; i < 9; i++) members.addObject().put("kind", "method").put("name", "m" + i);

        ChangeSessionCompaction.apply(answer);

        assertEquals(6, members.size(), target.toString());
        assertEquals(9, target.path("member_contracts_total").asInt());
        assertTrue(target.path("more_members_from").asText().contains("get_symbol_details"));
    }
}

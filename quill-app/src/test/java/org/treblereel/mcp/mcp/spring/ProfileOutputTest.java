package org.treblereel.mcp.mcp.spring;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import java.nio.file.Path;
import org.jdbi.v3.core.Jdbi;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.treblereel.mcp.mcp.JavaEvidenceFixture;
import org.treblereel.mcp.mcp.TestReads;
import org.treblereel.mcp.mcp.query.StructureToolQueries;

/** Spring candidate activity under a tool's profiles argument. */
class ProfileOutputTest {
    @TempDir Path root;

    /** p.Controller injects p.Holder; AuthConfig and LdapConfig produce it under auth and ldap. */
    static Jdbi controller(Path root, boolean withCustomCondition) throws Exception {
        var db =
                JavaEvidenceFixture.index(
                        root,
                        "package p; interface Holder {} class Controller { Controller(Holder holder) {} } "
                                + "class AuthConfig { Holder holder() { return null; } } class LdapConfig { Holder holder() { return null; } } "
                                + "class DefaultConfig { Holder holder() { return null; } }");
        db.useHandle(
                handle -> {
                    handle.execute(
                            "INSERT INTO beans(class_id, kind, scope, qualifiers, bean_types, framework) SELECT id, 'CLASS', 'singleton', '[]', '[\"p.Controller\"]', 'spring' FROM classes WHERE class_name = 'p.Controller'");
                    String[][] producers =
                            withCustomCondition
                                    ? new String[][] {
                                        {"p.AuthConfig", "[\"auth\"]"},
                                        {"p.LdapConfig", "[\"ldap\"]"},
                                        {"p.DefaultConfig", null}
                                    }
                                    : new String[][] {
                                        {"p.AuthConfig", "[\"auth\"]"},
                                        {"p.LdapConfig", "[\"ldap\"]"}
                                    };
                    for (String[] row : producers)
                        handle.execute(
                                "INSERT INTO beans(class_id, kind, scope, qualifiers, bean_types, declaring_class_id, member_name, profiles, framework) "
                                        + "SELECT id, 'BEAN_METHOD', 'singleton', '[]', '[\"p.Holder\"]', id, 'holder', ?, 'spring' FROM classes WHERE class_name = ?",
                                row[1],
                                row[0]);
                    if (withCustomCondition)
                        handle.execute(
                                "INSERT INTO class_annotations(class_id, annotation_name, direct, annotation_values) SELECT id, "
                                        + "'com.acme.condition.ConditionalOnMissingProfile', 1, '{\"value\":[\"auth\",\"ldap\"]}' FROM classes WHERE class_name = 'p.DefaultConfig'");
                    String candidates =
                            handle.createQuery(
                                            "SELECT '[' || group_concat('{\"beanId\":' || b.id || ',\"disposition\":\"ELIGIBLE\",\"reason\":\"CONTEXT_CANDIDATE\"}') || ']' FROM beans b WHERE b.member_name = 'holder'")
                                    .mapTo(String.class)
                                    .one();
                    handle.execute(
                            "INSERT INTO injection_points(bean_id, kind, target_type, qualifiers, field_name, resolution_status, resolution_strategy, "
                                    + "resolution_reason, resolution_confidence, resolution_candidates) SELECT b.id, 'CONSTRUCTOR_PARAM', 'p.Holder', '[]', '<init>', "
                                    + "'AMBIGUOUS', 'STATIC_SPRING', 'MULTIPLE_CONTEXT_CANDIDATES', 'MEDIUM', ? FROM beans b JOIN classes c ON c.id = b.class_id "
                                    + "WHERE c.class_name = 'p.Controller' AND b.kind = 'CLASS'",
                            candidates);
                });
        return db;
    }

    private static JsonNode points(Jdbi db, String profiles) throws Exception {
        return TestReads.read(
                db,
                scope ->
                        new StructureToolQueries()
                                .getInjectionPoints(scope, "p.Controller", profiles));
    }

    @Test
    void noProfilesNoChange() throws Exception {
        var db = controller(root, true);
        JsonNode plain =
                TestReads.read(
                        db,
                        scope ->
                                new StructureToolQueries()
                                        .getInjectionPoints(scope, "p.Controller"));
        assertEquals(plain, points(db, null));
        assertEquals(plain, points(db, " "));
    }

    @Test
    void oneActiveResolves() throws Exception {
        var db = controller(root, false);
        JsonNode answer = points(db, "auth");
        JsonNode point = answer.path("injection_points").path(0);
        assertEquals("resolved", point.path("resolution").asText(), answer.toString());
        assertEquals("p.AuthConfig#holder", point.path("resolved_to").asText(), answer.toString());
        assertEquals("[\"auth\"]", point.path("resolved_for_profiles").toString());
        assertEquals("[\"auth\"]", answer.path("active_profiles").toString());
        boolean sawInactive = false;
        for (JsonNode candidate : point.path("resolution_trace").path("candidates")) {
            assertTrue(candidate.has("active"), candidate.toString());
            if (!candidate.path("active").asBoolean(true))
                sawInactive = candidate.path("because").asText().contains("ldap");
        }
        assertTrue(sawInactive, answer.toString());
    }

    @Test
    void dependsKeepsAmbiguous() throws Exception {
        var db = controller(root, true);
        JsonNode answer = points(db, "auth");
        JsonNode point = answer.path("injection_points").path(0);
        assertEquals("ambiguous", point.path("resolution").asText(), answer.toString());
        assertTrue(point.path("resolved_to").isNull(), answer.toString());
        boolean depends = false;
        for (JsonNode candidate : point.path("resolution_trace").path("candidates"))
            depends |=
                    "depends".equals(candidate.path("active").asText())
                            && candidate
                                    .path("depends_on")
                                    .asText()
                                    .contains("ConditionalOnMissingProfile");
        assertTrue(depends, answer.toString());
    }
}

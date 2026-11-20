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
        assertEquals("p.AuthConfig", point.path("resolved_to").asText(), answer.toString());
        assertEquals("holder", point.path("resolved_member").asText(), answer.toString());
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

    private static JsonNode beans(Jdbi db, String module, String profiles) throws Exception {
        return TestReads.read(
                db,
                scope ->
                        new StructureToolQueries()
                                .getBeans(
                                        scope,
                                        "p.Holder",
                                        null,
                                        null,
                                        null,
                                        null,
                                        module,
                                        null,
                                        "application",
                                        50,
                                        0,
                                        profiles));
    }

    private static JsonNode row(JsonNode answer, String cls) {
        for (JsonNode row : answer.path("beans"))
            if (cls.equals(row.path("class").asText())) return row;
        throw new AssertionError(cls + " not in " + answer);
    }

    @Test
    void listBeansMarksActivity() throws Exception {
        var db = controller(root, false);
        JsonNode answer = beans(db, ".", "auth");
        assertTrue(row(answer, "p.AuthConfig").path("active").asBoolean(), answer.toString());
        assertFalse(row(answer, "p.LdapConfig").path("active").asBoolean(true), answer.toString());
        assertEquals("[\"auth\"]", answer.path("active_profiles").toString());
        JsonNode plain = beans(db, ".", null);
        assertFalse(row(plain, "p.AuthConfig").has("active"), plain.toString());
    }

    @Test
    void listBeansAcrossApplicationsDiffers() throws Exception {
        java.util.Map<String, String> files =
                new java.util.LinkedHashMap<>(ConditionEvaluatorTest.stubs());
        files.put(
                "src/main/java/p/Config.java",
                ConditionEvaluatorTest.IMPORTS
                        + "@Configuration class Config { @Bean @ConditionalOnProperty(name=\"app.mode\", havingValue=\"web\") Holder web(){return null;} }");
        files.put("src/main/resources/application.properties", "app.mode=web\n");
        var db = JavaEvidenceFixture.index(root, files);
        db.useHandle(
                h -> {
                    h.execute("UPDATE classes SET module = 'core' WHERE class_name = 'p.Config'");
                    h.execute(
                            "UPDATE configuration_definitions SET module = 'app1' WHERE key = 'app.mode'");
                    h.execute(
                            "INSERT INTO module_classpath VALUES ('app1','core',1,'project_dependency'), ('app2','core',1,'project_dependency')");
                });
        ConditionEvaluatorTest.bean(db, "p.Config", "web", null);
        JsonNode answer = beans(db, null, "x");
        JsonNode byModule = row(answer, "p.Config").path("active_by_module");
        assertTrue(byModule.path("app1").path("active").asBoolean(), answer.toString());
        assertFalse(byModule.path("app2").path("active").asBoolean(true), answer.toString());
    }

    @Test
    void contextBeanMarksActivity() throws Exception {
        var db =
                JavaEvidenceFixture.index(
                        root,
                        "package p; interface Holder {} class AuthHolder implements Holder {}");
        db.useHandle(
                h ->
                        h.execute(
                                "INSERT INTO beans(class_id, kind, scope, qualifiers, bean_types, profiles, framework) "
                                        + "SELECT id, 'CLASS', 'singleton', '[]', '[\"p.Holder\"]', '[\"auth\"]', 'spring' FROM classes WHERE class_name = 'p.AuthHolder'"));
        JsonNode answer =
                TestReads.read(
                        db,
                        scope -> {
                            var context =
                                    new org.treblereel.mcp.mcp.change.ContextQueries()
                                            .getContext(
                                                    scope,
                                                    java.util.List.of("p.AuthHolder"),
                                                    false,
                                                    10);
                            ProfileAnnotations.contextBeans(
                                    scope, context, ActiveProfiles.fromArgument("auth"));
                            return context;
                        });
        JsonNode bean = answer.path("contexts").path(0).path("symbol").path("bean");
        assertTrue(bean.path("active").asBoolean(), answer.toString());
    }

    @Test
    void anUnknownCandidateBlocksResolution() throws Exception {
        var db = controller(root, false);
        db.useHandle(
                h ->
                        h.execute(
                                "UPDATE injection_points SET resolution_candidates = substr(resolution_candidates, 1, length(resolution_candidates) - 1) || ',{\"beanId\":999,\"disposition\":\"ELIGIBLE\",\"reason\":\"CONTEXT_CANDIDATE\"}]'"));
        JsonNode point = points(db, "auth").path("injection_points").path(0);
        assertEquals("ambiguous", point.path("resolution").asText(), point.toString());
    }

    @Test
    void aResolvedPointWhoseBeanIsInactiveSaysSo() throws Exception {
        var db = controller(root, false);
        db.useHandle(
                h ->
                        h.execute(
                                "UPDATE injection_points SET resolution_status = 'RESOLVED', resolution_reason = 'UNIQUE_ELIGIBLE_CANDIDATE', resolution_confidence = 'HIGH', "
                                        + "resolved_bean_id = (SELECT b.id FROM beans b JOIN classes c ON c.id = b.class_id WHERE c.class_name = 'p.LdapConfig')"));
        JsonNode point = points(db, "auth").path("injection_points").path(0);
        assertEquals("p.LdapConfig", point.path("resolved_to").asText(), point.toString());
        assertFalse(point.path("resolved_bean_active").asBoolean(true), point.toString());
    }
}

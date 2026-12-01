package org.treblereel.mcp.mcp.prefetch;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.file.Path;
import org.jdbi.v3.core.Jdbi;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.treblereel.mcp.mcp.JavaEvidenceFixture;
import org.treblereel.mcp.mcp.TestReads;

/**
 * Apollo 2026-11-24: "the userInfoHolder parameter of the constructor of ReleaseController"
 * (AQ-006, AQ-012, AQ-013) got a class fact, while Cryostat's "PermissionMapper#config" got the
 * injection point. Constructor injection is how Spring beans usually take dependencies.
 */
class ConstructorParameterPrefetchTest {
    @TempDir Path root;

    private Jdbi index() throws Exception {
        Jdbi db =
                JavaEvidenceFixture.index(
                        root,
                        "package p; interface Holder {} "
                                + "class Web { private final Holder holder; Web(Holder userHolder) { this.holder = userHolder; } }");
        db.useHandle(
                h -> {
                    h.execute("UPDATE classes SET source_set = 'main', module = 'app'");
                    for (String bean : new String[] {"p.Holder", "p.Web"})
                        h.execute(
                                "INSERT INTO beans(class_id, kind, scope, qualifiers, bean_types, framework) SELECT id, 'CLASS', 'singleton', "
                                        + "'[\"@Default\"]', json_array(class_name), 'spring' FROM classes WHERE class_name = ?",
                                bean);
                    h.execute(
                            "INSERT INTO injection_points(bean_id, kind, target_type, qualifiers, field_name, resolved_bean_id, resolution_status, "
                                    + "resolution_strategy, resolution_reason, resolution_confidence) SELECT o.id, 'CONSTRUCTOR_PARAM', 'p.Holder', '[\"@Default\"]', '<init>', "
                                    + "t.id, 'RESOLVED', 'STATIC_SPRING', 'UNIQUE_ELIGIBLE_CANDIDATE', 'HIGH' FROM beans o JOIN classes oc ON oc.id = o.class_id, "
                                    + "beans t JOIN classes tc ON tc.id = t.class_id WHERE oc.class_name = 'p.Web' AND tc.class_name = 'p.Holder'");
                });
        return db;
    }

    @Test
    void aConstructorParameterNamedInWordsGetsItsInjectionPoint() throws Exception {
        Jdbi db = index();
        for (String prompt :
                new String[] {
                    "What is injected into the userHolder parameter of the constructor of p.Web?",
                    "What is injected into parameter userHolder of the constructor of p.Web?"
                }) {
            var pack = TestReads.read(db, scope -> PrefetchContext.collect(scope, root, prompt));
            var fact = pack.path("facts").path(0);
            assertEquals("injection_point", fact.path("kind").asText(), pack.toString());
            assertEquals(
                    "p.Holder",
                    fact.path("injection_point").path("required_type").asText(),
                    pack.toString());
        }
    }
}

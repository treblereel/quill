package org.treblereel.mcp.mcp.prefetch;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.treblereel.mcp.mcp.JavaEvidenceFixture;
import org.treblereel.mcp.mcp.TestReads;
import org.treblereel.mcp.mcp.prefetch.SpringCandidateSelection.Candidate;

/**
 * Apollo AQ-013 (Codex, 2026-11-26): the injection point fact said "ambiguous" and listed four
 * candidates; in two of three sessions Codex unzipped spring-beans sources to learn how Spring
 * picks among them (DefaultListableBeanFactory#determineAutowireCandidate). Spring 6.2 changed that
 * order: the field or parameter name is checked before @Primary, and @Fallback exists.
 */
class SpringCandidateSelectionTest {
    @TempDir Path root;

    private static Candidate bean(String label, String name) {
        return new Candidate(label, List.of(name), List.of(), false, false, false, true);
    }

    @Test
    void sinceSpring62TheNameWinsUnlessAnotherCandidateIsPrimary() {
        List<Candidate> plain = List.of(bean("A#holder", "holder"), bean("B#other", "other"));
        List<String> lines =
                SpringCandidateSelection.lines(Set.of("7.0.9"), "holder", true, List.of(), plain);
        assertTrue(lines.get(0).startsWith("rule (Spring 7.0.9, "), lines.toString());
        assertTrue(
                lines.get(1).contains("name holder equals the bean name of A#holder"),
                lines.toString());
        assertEquals("outcome: A#holder, by the name", lines.get(2));

        List<Candidate> primary =
                List.of(
                        bean("A#holder", "holder"),
                        new Candidate(
                                "B#other", List.of("other"), List.of(), true, false, false, true));
        assertEquals(
                "outcome: B#other, the single @Primary",
                SpringCandidateSelection.lines(Set.of("6.2.1"), "holder", true, List.of(), primary)
                        .get(2));
    }

    @Test
    void beforeSpring62PriorityComesBeforeTheNameAndFallbackDoesNotExist() {
        List<String> lines =
                SpringCandidateSelection.lines(
                        Set.of("6.1.14"),
                        "holder",
                        false,
                        List.of(),
                        List.of(bean("A#holder", "holder"), bean("B#other", "other")));
        assertTrue(lines.get(0).startsWith("rule (Spring 6.1.14, "), lines.toString());
        assertTrue(!lines.get(0).contains("@Fallback"), lines.toString());
        assertTrue(
                lines.get(0).indexOf("@Priority")
                        < lines.get(0).indexOf("equals the field or parameter name"),
                lines.toString());
        assertEquals("outcome: A#holder, by the name", lines.get(2));
    }

    @Test
    void whenNoStepPicksOneRegistrationMustLeaveASingleCandidate() {
        List<String> lines =
                SpringCandidateSelection.lines(
                        Set.of(),
                        "userInfoHolder",
                        true,
                        List.of(),
                        List.of(
                                bean("A#springHolder", "springHolder"),
                                bean("B#defaultHolder", "defaultHolder")));
        assertTrue(lines.get(0).contains("version not found"), lines.toString());
        assertTrue(
                lines.get(1)
                        .contains(
                                "name userInfoHolder equals no candidate's bean name (springHolder, defaultHolder)"),
                lines.toString());
        assertTrue(lines.get(1).contains("no @Qualifier on the point: all 2 candidates stay"));
        assertTrue(
                lines.get(2).startsWith("outcome: no step picks one")
                        && lines.get(2).contains("NoUniqueBeanDefinitionException"),
                lines.toString());
    }

    @Test
    void aPointQualifierKeepsTheCandidatesWithThatQualifierOrBeanName() {
        List<String> lines =
                SpringCandidateSelection.lines(
                        Set.of("7.0.9"),
                        "holder",
                        false,
                        List.of("@Qualifier(\"special\")"),
                        List.of(
                                new Candidate(
                                        "A#a",
                                        List.of("a"),
                                        List.of("@Qualifier(\"special\")"),
                                        false,
                                        false,
                                        false,
                                        true),
                                bean("B#special", "special"),
                                bean("C#holder", "holder")));
        assertTrue(
                lines.get(1)
                        .contains(
                                "@Qualifier(\"special\") on the point keeps 2 of 3: A#a, B#special"),
                lines.toString());
        assertTrue(lines.get(1).contains("equals no candidate's bean name (a, special)"));
    }

    @Test
    void anAmbiguousSpringInjectionPointFactStatesTheSelection() throws Exception {
        var db =
                JavaEvidenceFixture.index(
                        root,
                        "package p; interface Holder {} class Web { Web(Holder userHolder) {} } "
                                + "class AuthConfig { Holder authHolder() { return null; } } "
                                + "class LdapConfig { Holder ldapHolder() { return null; } }");
        db.useHandle(
                h -> {
                    h.execute("UPDATE classes SET source_set = 'main', module = 'app'");
                    h.execute(
                            "INSERT INTO beans(class_id, kind, scope, qualifiers, bean_types, framework) SELECT id, 'CLASS', 'singleton', "
                                    + "'[\"@Default\"]', '[\"p.Web\"]', 'spring' FROM classes WHERE class_name = 'p.Web'");
                    for (String[] row :
                            new String[][] {
                                {"p.AuthConfig", "authHolder"}, {"p.LdapConfig", "ldapHolder"}
                            })
                        h.execute(
                                "INSERT INTO beans(class_id, kind, scope, qualifiers, bean_types, declaring_class_id, member_name, framework) "
                                        + "SELECT id, 'PRODUCER_METHOD', 'singleton', ?, '[\"p.Holder\"]', id, ?, 'spring' FROM classes WHERE class_name = ?",
                                "[\"@Default\",\"@Qualifier(\\\"" + row[1] + "\\\")\"]",
                                row[1],
                                row[0]);
                    String candidates =
                            h.createQuery(
                                            "SELECT '[' || group_concat('{\"beanId\":' || id || ',\"disposition\":\"ELIGIBLE\",\"reason\":\"CONTEXT_CANDIDATE\"}') || ']' FROM beans WHERE kind = 'PRODUCER_METHOD'")
                                    .mapTo(String.class)
                                    .one();
                    h.execute(
                            "INSERT INTO injection_points(bean_id, kind, target_type, qualifiers, field_name, resolution_status, resolution_strategy, "
                                    + "resolution_reason, resolution_confidence, resolution_candidates) SELECT b.id, 'CONSTRUCTOR_PARAM', 'p.Holder', '[\"@Default\"]', '<init>', "
                                    + "'AMBIGUOUS', 'STATIC_SPRING', 'MULTIPLE_CONTEXT_CANDIDATES', 'MEDIUM', ? FROM beans b JOIN classes c ON c.id = b.class_id "
                                    + "WHERE c.class_name = 'p.Web'",
                            candidates);
                });
        var pack =
                TestReads.read(
                        db,
                        scope ->
                                PrefetchContext.collect(
                                        scope,
                                        root,
                                        "How do @Primary and @Qualifier decide the userHolder parameter of the constructor of p.Web?"));
        var fact = pack.path("facts").path(0);
        String selection = fact.path("spring_selection").toString();
        assertTrue(
                selection.contains(
                        "name userHolder equals no candidate's bean name (authHolder, ldapHolder)"),
                pack.toString());
        assertTrue(selection.contains("outcome: no step picks one"), selection);
    }
}

package org.treblereel.mcp.mcp.prefetch;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.treblereel.mcp.db.IndexFixture;
import org.treblereel.mcp.db.IndexWriter;
import org.treblereel.mcp.db.QuillDatabase;
import org.treblereel.mcp.mcp.TestReads;
import org.treblereel.mcp.model.ClassRecord;

/**
 * V54 CQ-012: asked to account for annotation member values and @Nonbinding, Claude searched ~/.m2
 * for the qualifier's jar.
 */
class QualifierOriginTest {
    @TempDir Path root;

    @Test
    void aQualifierWithValuesStatesWhichMembersTakePartInMatching() throws Exception {
        var db = QuillDatabase.create(root.resolve("q.db"));
        IndexWriter.writeIncremental(
                db,
                new IndexFixture()
                        .classes(
                                List.of(
                                        new ClassRecord(
                                                0,
                                                "x.Consumer",
                                                "CLASS",
                                                "java.lang.Object",
                                                List.of(),
                                                "Consumer.java",
                                                1,
                                                true,
                                                10),
                                        new ClassRecord(
                                                0,
                                                "x.Tag",
                                                "ANNOTATION",
                                                null,
                                                List.of("java.lang.annotation.Annotation"),
                                                "Tag.java",
                                                1,
                                                false,
                                                10)))
                        .metadata(Map.of("index_id", "q"))
                        .snapshot());
        db.useHandle(
                handle ->
                        handle.execute(
                                "INSERT INTO class_members(class_id,kind,name,signature,descriptor,type_name,parameter_types,modifiers,annotations) VALUES "
                                        + "(2,'METHOD','value','value():java.lang.String','()Ljava/lang/String;','java.lang.String','[]','public abstract','[]'),"
                                        + "(2,'METHOD','note','note():java.lang.String','()Ljava/lang/String;','java.lang.String','[]','public abstract','[\"jakarta.enterprise.util.Nonbinding\"]')"));
        var point =
                new ObjectMapper()
                        .readTree(
                                "{\"field\":\"f\",\"qualifiers\":[\"@x.Tag(value = \\\"a\\\")\"]}");
        List<String> lines =
                TestReads.read(db, reader -> QualifierOrigin.lines(reader, "x.Consumer", point));
        assertTrue(
                lines.contains("@x.Tag members: value compared; note ignored (@Nonbinding)"),
                lines.toString());
    }

    /**
     * Cryostat full-20261118 CQ-012: the packet spelled @io.smallrye.common.annotation.Identifier
     * in every qualifier list, yet all Codex answers wrote @Identifier(...) and explained only the
     * value. The type match comes first in CDI and nothing stated it.
     */
    @Test
    void theQualifierTypeMatchIsStatedByFullyQualifiedName() throws Exception {
        var db = QuillDatabase.create(root.resolve("t.db"));
        IndexWriter.writeIncremental(
                db,
                new IndexFixture()
                        .classes(
                                List.of(
                                        new ClassRecord(
                                                0,
                                                "x.Consumer",
                                                "CLASS",
                                                "java.lang.Object",
                                                List.of(),
                                                "Consumer.java",
                                                1,
                                                true,
                                                10)))
                        .metadata(Map.of("index_id", "t"))
                        .snapshot());
        var point =
                new ObjectMapper()
                        .readTree(
                                """
                {"field":"f","qualifiers":["@x.Tag(value = \\"a\\")"],"resolution_trace":{"candidates":[
                  {"class":"x.A","qualifiers":["@x.Tag(value = \\"a\\")","@Any"]},
                  {"class":"x.B","qualifiers":["@y.Tag(value = \\"a\\")","@Any"]}]}}
                """);
        List<String> lines =
                TestReads.read(db, reader -> QualifierOrigin.lines(reader, "x.Consumer", point));
        assertTrue(
                lines.contains(
                        "@x.Tag type: the same fully qualified annotation type on 1 of 2 candidates (x.A); "
                                + "another type with the same simple name does not match: x.B (@y.Tag)"),
                lines.toString());
    }

    /**
     * Apollo AQ-013 (Codex, 2026-11-26): "implied @Qualifier(\"springSecurityUserInfoHolder\")" on
     * a Spring candidate is Quill's notation; Spring has no implied qualifier. In each of three
     * sessions Codex read QualifierAnnotationAutowireCandidateResolver from the spring-beans
     * sources to learn what a bean name does: it matches a point's @Qualifier value when the bean
     * has no qualifier of that type (checkQualifier). How the field or parameter name chooses among
     * candidates is spring_selection's.
     */
    @Test
    void aSpringCandidatesBeanNameIsStatedAsWhatSpringDoesWithIt() throws Exception {
        var db =
                org.treblereel.mcp.mcp.JavaEvidenceFixture.index(
                        root,
                        "package x; interface Holder {} class Consumer { Holder holder; } "
                                + "class Config { Holder a() { return null; } Holder b() { return null; } }");
        db.useHandle(
                handle -> {
                    handle.execute(
                            "UPDATE class_members SET annotations = ? WHERE name = 'a'",
                            "[\"org.springframework.beans.factory.annotation.Qualifier\",\"org.springframework.context.annotation.Bean\"]");
                    handle.execute(
                            "UPDATE class_members SET annotations = ? WHERE name = 'b'",
                            "[\"org.springframework.context.annotation.Bean\"]");
                    for (String[] row :
                            new String[][] {
                                {
                                    "a",
                                    "[\"@Qualifier(\\\"special\\\")\",\"@Default\",\"@Qualifier(\\\"a\\\")\"]"
                                },
                                {"b", "[\"@Default\",\"@Qualifier(\\\"b\\\")\"]"}
                            })
                        handle.execute(
                                "INSERT INTO beans(class_id, kind, scope, qualifiers, bean_types, declaring_class_id, member_name, framework) "
                                        + "SELECT id, 'PRODUCER_METHOD', 'singleton', ?, '[\"x.Holder\"]', id, ?, 'spring' FROM classes WHERE class_name = 'x.Config'",
                                row[1],
                                row[0]);
                });
        List<Integer> ids =
                db.withHandle(
                        h ->
                                h.createQuery("SELECT id FROM beans ORDER BY member_name")
                                        .mapTo(Integer.class)
                                        .list());
        var point =
                new ObjectMapper()
                        .readTree(
                                "{\"field\":\"holder\",\"qualifiers\":[],\"resolution_strategy\":\"STATIC_SPRING\","
                                        + "\"resolution_trace\":{\"candidates\":[{\"bean_id\":"
                                        + ids.get(0)
                                        + "},{\"bean_id\":"
                                        + ids.get(1)
                                        + "}]}}");
        List<String> lines =
                TestReads.read(db, reader -> QualifierOrigin.lines(reader, "x.Consumer", point));
        assertEquals(
                List.of(
                        "x.Consumer#holder: declared none",
                        "x.Config#a (BEAN_METHOD): declared @Qualifier(\"special\"); bean name a; annotations @Qualifier, @Bean",
                        "x.Config#b (BEAN_METHOD): declared none; bean name b; annotations @Bean",
                        "Spring has no implied qualifiers: a bean name or alias matches a point's @Qualifier value only when the bean "
                                + "has no qualifier of that type (QualifierAnnotationAutowireCandidateResolver#checkQualifier)"),
                lines);
    }
}

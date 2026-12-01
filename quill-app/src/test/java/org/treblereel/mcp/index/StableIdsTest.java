package org.treblereel.mcp.index;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import javax.tools.ToolProvider;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.treblereel.mcp.db.QuillDatabase;
import org.treblereel.mcp.model.BeanRecord;
import org.treblereel.mcp.model.InjectionPointRecord;

/**
 * Incremental preparation (2026-11-23): class ids ran 1..N in scan order on every run, so one added
 * class rewrote 123 of ~470 rows of an 8-class fixture.
 */
class StableIdsTest {

    @TempDir Path root;

    @Test
    void aNewClassSortedFirstLeavesExistingIdsAlone() {
        var ids =
                StableIds.of(
                        Map.of(StableIds.classKey("b.B"), 1, StableIds.classKey("c.C"), 2),
                        Map.of(),
                        Map.of());
        assertEquals(3, ids.classId("a.A"));
        assertEquals(1, ids.classId("b.B"));
        assertEquals(2, ids.classId("c.C"));
    }

    @Test
    void aRemovedClassIdIsNotReused() {
        var ids =
                StableIds.of(
                        Map.of(
                                StableIds.classKey("a.A"),
                                1,
                                StableIds.classKey("b.B"),
                                2,
                                StableIds.classKey("c.C"),
                                3),
                        Map.of(),
                        Map.of());
        assertEquals(1, ids.classId("a.A"));
        assertEquals(3, ids.classId("c.C"));
        assertEquals(4, ids.classId("d.D"), "b.B's id 2 stays unused");
    }

    @Test
    void freshPreparationNumbersFromOne() {
        var ids = StableIds.none();
        assertEquals(1, ids.classId("z.Z"));
        assertEquals(2, ids.classId("a.A"));
    }

    @Test
    void twoSameTypeConstructorParametersKeepTheirIds() {
        var db = QuillDatabase.create(root.resolve("base.db"));
        org.treblereel.mcp.db.IndexWriter.writeIncremental(
                db,
                new org.treblereel.mcp.db.IndexFixture()
                        .classes(
                                List.of(
                                        new org.treblereel.mcp.model.ClassRecord(
                                                0,
                                                "x.Consumer",
                                                "CLASS",
                                                "java.lang.Object",
                                                List.of(),
                                                "Consumer.java",
                                                1,
                                                true,
                                                10),
                                        new org.treblereel.mcp.model.ClassRecord(
                                                0,
                                                "x.Service",
                                                "CLASS",
                                                "java.lang.Object",
                                                List.of(),
                                                "Service.java",
                                                1,
                                                true,
                                                10)))
                        .beans(List.of(bean(5, 1, "x.Consumer"), bean(6, 2, "x.Service")))
                        .injectionPoints(List.of(point(31, 5), point(32, 5)))
                        .metadata(Map.of("index_id", "base"))
                        .snapshot());

        var ids = StableIds.read(root.resolve("base.db"));
        var numbered =
                ids.number(
                        new ProjectInitializer.PersistedResolution(
                                List.of(bean(1, 1, "x.Consumer"), bean(2, 2, "x.Service")),
                                List.of(point(1, 1), point(2, 1)),
                                List.of()),
                        Map.of(
                                1,
                                StableIds.classKey("x.Consumer"),
                                2,
                                StableIds.classKey("x.Service")));

        assertEquals(List.of(5, 6), numbered.beans().stream().map(BeanRecord::id).toList());
        assertEquals(
                List.of(31, 32),
                numbered.injectionPoints().stream().map(InjectionPointRecord::id).toList());
        assertEquals(
                List.of(5, 5),
                numbered.injectionPoints().stream().map(InjectionPointRecord::beanId).toList());
    }

    private static BeanRecord bean(int id, int classId, String type) {
        return new BeanRecord(
                id,
                classId,
                "CLASS",
                "singleton",
                List.of(),
                List.of(),
                false,
                false,
                null,
                List.of(),
                null,
                null,
                List.of(type),
                "spring");
    }

    private static InjectionPointRecord point(int id, int beanId) {
        return InjectionPointRecord.staticAnalysis(
                id,
                beanId,
                "CONSTRUCTOR_PARAM",
                "x.Service",
                List.of(),
                "<init>",
                null,
                false,
                InjectionPointRecord.STATIC_SPRING);
    }

    @Test
    void anAddedClassSortedFirstKeepsTheIdsOfTheIndexedClasses() throws Exception {
        Files.writeString(
                root.resolve("pom.xml"),
                "<project><modelVersion>4.0.0</modelVersion><groupId>p</groupId>"
                        + "<artifactId>stable</artifactId><version>1</version></project>");
        Path classes = Files.createDirectories(root.resolve("target/classes"));
        Files.writeString(root.resolve("target/quill-classpath.txt"), "");
        compile(classes, "m/Middle.java", "package m; public class Middle {}");
        compile(classes, "z/Last.java", "package z; public class Last {}");
        assertTrue(ProjectInitializer.initializeDetailed(root, true).successful());
        Map<String, Integer> before = classIds();

        Map<String, Integer> filesBefore = fileIds();
        compile(classes, "a/First.java", "package a; public class First {}");
        Path base = ProjectIndexStore.findBestAvailableDb(root);
        var result = ProjectInitializer.initializeLockedDetailed(root, true, false, base);
        assertTrue(result.successful(), result.diagnostic());
        Map<String, Integer> after = classIds();

        assertEquals(before.get("m.Middle"), after.get("m.Middle"), after.toString());
        assertEquals(before.get("z.Last"), after.get("z.Last"), after.toString());
        Map<String, Integer> filesAfter = fileIds();
        filesBefore.forEach((path, id) -> assertEquals(id, filesAfter.get(path), path));
    }

    private Map<String, Integer> fileIds() {
        Path db = ProjectIndexStore.findBestAvailableDb(root);
        return QuillDatabase.open(db)
                .withHandle(
                        h ->
                                h
                                        .createQuery("SELECT project_path, id FROM files")
                                        .map((rs, ctx) -> Map.entry(rs.getString(1), rs.getInt(2)))
                                        .list()
                                        .stream()
                                        .collect(
                                                java.util.stream.Collectors.toMap(
                                                        Map.Entry::getKey, Map.Entry::getValue)));
    }

    @Test
    void aTestSourceClassKeepsItsIdOnAnUnchangedUpdate() throws Exception {
        Files.writeString(
                root.resolve("pom.xml"),
                "<project><modelVersion>4.0.0</modelVersion><groupId>p</groupId>"
                        + "<artifactId>stable</artifactId><version>1</version></project>");
        Path classes = Files.createDirectories(root.resolve("target/classes"));
        Path testClasses = Files.createDirectories(root.resolve("target/test-classes"));
        Files.writeString(root.resolve("target/quill-classpath.txt"), "");
        compile(classes, "m/Middle.java", "package m; public class Middle {}");
        compile(
                testClasses,
                "src/test/java",
                "a/AProbeTest.java",
                "package a; public class AProbeTest {}");
        assertTrue(ProjectInitializer.initializeDetailed(root, true).successful());
        Map<String, Integer> before = classIds();

        Path base = ProjectIndexStore.findBestAvailableDb(root);
        var result = ProjectInitializer.initializeLockedDetailed(root, true, false, base);
        assertTrue(result.successful(), result.diagnostic());

        assertEquals(before, classIds());
    }

    private void compile(Path classes, String path, String source) throws Exception {
        compile(classes, "src/main/java", path, source);
    }

    private void compile(Path classes, String sourceRoot, String path, String source)
            throws Exception {
        Path file = root.resolve(sourceRoot).resolve(path);
        Files.createDirectories(file.getParent());
        Files.writeString(file, source);
        assertEquals(
                0,
                ToolProvider.getSystemJavaCompiler()
                        .run(null, null, null, "-d", classes.toString(), file.toString()));
    }

    private Map<String, Integer> classIds() {
        Path db = ProjectIndexStore.findBestAvailableDb(root);
        return QuillDatabase.open(db)
                .withHandle(
                        h ->
                                h
                                        .createQuery("SELECT class_name, id FROM classes")
                                        .map((rs, ctx) -> Map.entry(rs.getString(1), rs.getInt(2)))
                                        .list()
                                        .stream()
                                        .collect(
                                                java.util.stream.Collectors.toMap(
                                                        Map.Entry::getKey, Map.Entry::getValue)));
    }
}

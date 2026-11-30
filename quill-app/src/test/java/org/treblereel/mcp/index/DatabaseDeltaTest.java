package org.treblereel.mcp.index;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import javax.tools.ToolProvider;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.treblereel.mcp.db.QuillDatabase;

/**
 * Prototype B of incremental preparation: an update starts from the previous database and rewrites
 * only the rows of changed classes plus the global facts. Every update must equal a fresh index.
 */
class DatabaseDeltaTest {

    private static final Path COMPARE =
            Path.of("../benchmarks/harness/incremental/compare_index.py").toAbsolutePath();

    @TempDir Path root;
    @TempDir Path snapshots;
    private Path classes;

    @BeforeEach
    void project() throws Exception {
        Files.writeString(
                root.resolve("pom.xml"),
                "<project><modelVersion>4.0.0</modelVersion><groupId>p</groupId>"
                        + "<artifactId>delta</artifactId><version>1</version></project>");
        classes = Files.createDirectories(root.resolve("target/classes"));
        Files.writeString(root.resolve("target/quill-classpath.txt"), "");
        compile(
                "a/Caller.java",
                "package a; public class Caller { int run() { return new b.Callee().value()"
                        + " + new x.Late().value(); } }",
                "b/Callee.java",
                "package b; public class Callee { public int value() { return 1; } }",
                "c/Alone.java",
                "package c; public class Alone { String name() { return \"alone\"; } }",
                "x/Late.java",
                "package x; public class Late { public int value() { return 3; } }");
        // x.Late is referenced by a.Caller but not part of the first index.
        Files.delete(classes.resolve("x/Late.class"));
        Files.move(root.resolve("src/main/java/x/Late.java"), snapshots.resolve("Late.java"));
        assertTrue(ProjectInitializer.initializeDetailed(root, true).successful());
    }

    @Test
    void anUpdateWithNothingChangedCopiesTheBaseAndEqualsAFreshIndex() throws Exception {
        assertEquals("unchanged_inputs", update());
        assertEqualToFresh();
    }

    @Test
    void anUnchangedUpdateNeedsNeitherTheDependencyIndexNorHowItWasLoaded() throws Exception {
        Path jar = root.resolve("lib/dependency.jar");
        Files.createDirectories(jar.getParent());
        try (var out = new java.util.jar.JarOutputStream(Files.newOutputStream(jar))) {
            out.putNextEntry(new java.util.jar.JarEntry("c/Alone.class"));
            out.write(Files.readAllBytes(classes.resolve("c/Alone.class")));
            out.closeEntry();
        }
        Files.writeString(root.resolve("target/quill-classpath.txt"), jar.toString());
        // The first index reads the jar itself; the update would find it in the cache.
        assertTrue(ProjectInitializer.initializeDetailed(root, true).successful());
        org.treblereel.mcp.core.DependencyIndexer.awaitPendingCacheWrites();

        assertEquals("unchanged_inputs", update());
        assertFalse(
                metadata("stage_timings_ms").contains("dependency_cache_read"),
                metadata("stage_timings_ms"));
        // The fresh index finds the jars in the cache; the recorded detail must not differ.
        assertEqualToFresh();
    }

    @Test
    void anIndexKeepsItsContentHashesForTheNextProcess() {
        // A CLI update is a new process: without the saved hashes it rehashes every input tree.
        assertTrue(Files.isRegularFile(root.resolve(".quill/content-hashes.cache")));
    }

    @Test
    void endpointsOfUnchangedClassesSurviveAClassDelta() throws Exception {
        String retention =
                "@java.lang.annotation.Retention(java.lang.annotation.RetentionPolicy.RUNTIME)";
        compile(
                "jakarta/ws/rs/Path.java",
                "package jakarta.ws.rs; "
                        + retention
                        + " public @interface Path { String value(); }",
                "jakarta/ws/rs/GET.java",
                "package jakarta.ws.rs; " + retention + " public @interface GET {}",
                "r/Base.java",
                "package r; public class Base { @jakarta.ws.rs.GET @jakarta.ws.rs.Path(\"up\")"
                        + " public String up() { return \"up\"; } }",
                "r/Resource.java",
                "package r; @jakarta.ws.rs.Path(\"/r\") public class Resource extends Base {"
                        + " @jakarta.ws.rs.GET @jakarta.ws.rs.Path(\"x\") public String x() {"
                        + " return \"x\"; } }");
        assertTrue(ProjectInitializer.initializeDetailed(root, true).successful());
        compile(
                "b/Callee.java",
                "package b; public class Callee { public int value() { return 2; } }");

        assertEquals("class_delta", update());
        assertTrue(metadata("framework_endpoints_detail").contains("r.Resource"));
        assertEqualToFresh();
    }

    @Test
    void testOutputsGoingStaleAreRecordedWithoutReanalysis() throws Exception {
        Path testSource = root.resolve("src/test/java/t/CalleeTest.java");
        Files.createDirectories(testSource.getParent());
        Files.writeString(
                testSource, "package t; public class CalleeTest { int run() { return 1; } }");
        Path testClasses = Files.createDirectories(root.resolve("target/test-classes"));
        assertEquals(
                0,
                javax.tools.ToolProvider.getSystemJavaCompiler()
                        .run(
                                null,
                                null,
                                null,
                                "-d",
                                testClasses.toString(),
                                testSource.toString()));
        assertTrue(ProjectInitializer.initializeDetailed(root, true).successful());
        assertEquals("[]", metadata("stale_test_output_modules"));
        // The test source is now newer than its classes: stale, though nothing indexed changed.
        Files.setLastModifiedTime(
                testSource,
                java.nio.file.attribute.FileTime.fromMillis(System.currentTimeMillis() + 60_000));

        assertEquals("unchanged_inputs", update());
        assertEquals("[\".\"]", metadata("stale_test_output_modules"));
        assertEqualToFresh();
    }

    /**
     * A type outside the index used only inside a method body is still a reference of the class:
     * casehub-pages used com.networknt.schema.JsonSchema as a local variable and no index said so.
     */
    @Test
    void aTypeOutsideTheIndexUsedInAMethodBodyIsAnExternalReference() {
        assertEquals(1, lateCodeReferences());
    }

    @Test
    void bodyReferencesOfUnchangedClassesSurviveAClassDelta() throws Exception {
        compile(
                "b/Callee.java",
                "package b; public class Callee { public int value() { return 2; } }");
        assertEquals("class_delta", update());
        assertEquals(1, lateCodeReferences());
        assertEqualToFresh();
    }

    private long lateCodeReferences() {
        return count(
                "SELECT COUNT(*) FROM class_external_deps e JOIN classes c ON c.id = e.class_id"
                        + " WHERE c.class_name = 'a.Caller' AND e.external_type = 'x.Late'"
                        + " AND e.usage_kind = 'CODE'");
    }

    @Test
    void aChangedMethodBodyRewritesOnlyThatClass() throws Exception {
        compile(
                "b/Callee.java",
                "package b; public class Callee { public int value() { return 2; } }");
        assertEquals("class_delta", update());
        assertEqualToFresh();
    }

    @Test
    void anAddedClassRecomputesTheClassesThatAlreadyReferencedIt() throws Exception {
        Files.copy(snapshots.resolve("Late.java"), root.resolve("src/main/java/x/Late.java"));
        compileExisting("x/Late.java");
        assertEquals("class_delta", update());
        assertTrue(
                count(
                                "SELECT COUNT(*) FROM method_calls m JOIN classes t ON t.id ="
                                        + " m.to_class_id WHERE t.class_name = 'x.Late'")
                        > 0,
                "a.Caller's call to the new class must be indexed");
        assertEqualToFresh();
    }

    @Test
    void aRemovedClassDropsItsRowsAndItsCallers() throws Exception {
        Files.delete(classes.resolve("b/Callee.class"));
        Files.delete(root.resolve("src/main/java/b/Callee.java"));
        assertEquals("class_delta", update());
        assertEqualToFresh();
    }

    private String update() throws Exception {
        Path base = ProjectIndexStore.findBestAvailableDb(root);
        var result = ProjectInitializer.initializeLockedDetailed(root, true, false, base);
        assertTrue(result.successful(), result.diagnostic());
        Path updated = ProjectIndexStore.findBestAvailableDb(root);
        Files.copy(updated, snapshots.resolve("updated.db"));
        return QuillDatabase.open(updated)
                .withHandle(
                        h ->
                                h.createQuery(
                                                "SELECT value FROM metadata WHERE key ="
                                                        + " 'database_write_mode'")
                                        .mapTo(String.class)
                                        .one());
    }

    private void assertEqualToFresh() throws Exception {
        Assumptions.assumeTrue(Files.isRegularFile(COMPARE), "compare_index.py not found");
        assertTrue(ProjectInitializer.initializeDetailed(root, true).successful());
        Path fresh = ProjectIndexStore.findBestAvailableDb(root);
        Process process;
        try {
            process =
                    new ProcessBuilder(
                                    "python3.14",
                                    COMPARE.toString(),
                                    snapshots.resolve("updated.db").toString(),
                                    fresh.toString())
                            .redirectErrorStream(true)
                            .start();
        } catch (java.io.IOException missing) {
            Assumptions.abort("python3.14 is not available: " + missing.getMessage());
            return;
        }
        String output = new String(process.getInputStream().readAllBytes());
        assertTrue(process.waitFor(60, TimeUnit.SECONDS));
        assertEquals(0, process.exitValue(), output);
    }

    private String metadata(String key) {
        return QuillDatabase.open(ProjectIndexStore.findBestAvailableDb(root))
                .withHandle(
                        h ->
                                h.createQuery("SELECT value FROM metadata WHERE key = :key")
                                        .bind("key", key)
                                        .mapTo(String.class)
                                        .one());
    }

    private long count(String sql) {
        return QuillDatabase.open(ProjectIndexStore.findBestAvailableDb(root))
                .withHandle(h -> h.createQuery(sql).mapTo(Long.class).one());
    }

    private void compile(String... pathsAndSources) throws Exception {
        List<String> files = new ArrayList<>();
        for (int i = 0; i < pathsAndSources.length; i += 2) {
            Path file = root.resolve("src/main/java").resolve(pathsAndSources[i]);
            Files.createDirectories(file.getParent());
            Files.writeString(file, pathsAndSources[i + 1]);
            files.add(pathsAndSources[i]);
        }
        compileExisting(files.toArray(String[]::new));
    }

    private void compileExisting(String... paths) {
        List<String> args =
                new ArrayList<>(
                        List.of(
                                "-g",
                                "-d",
                                classes.toString(),
                                "-cp",
                                classes.toString(),
                                "-sourcepath",
                                root.resolve("src/main/java").toString()));
        for (String path : paths) args.add(root.resolve("src/main/java").resolve(path).toString());
        assertEquals(
                0,
                ToolProvider.getSystemJavaCompiler()
                        .run(null, null, null, args.toArray(String[]::new)));
    }
}

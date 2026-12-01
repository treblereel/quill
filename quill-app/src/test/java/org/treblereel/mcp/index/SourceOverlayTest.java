package org.treblereel.mcp.index;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.TimeUnit;
import javax.tools.ToolProvider;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.treblereel.mcp.core.Json;
import org.treblereel.mcp.core.SourceFileHashes;
import org.treblereel.mcp.db.QuillDatabase;

/**
 * Sources merged without a build are indexed from the classes Quill compiles itself; whatever it
 * cannot compile faithfully stays a change since the index.
 */
class SourceOverlayTest {

    private static final Path COMPARE =
            Path.of("../benchmarks/harness/incremental/compare_index.py").toAbsolutePath();
    private static final String A = "a/src/main/java/demo/a/A.java";
    private static final String OTHER = "a/src/main/java/demo/a/Other.java";
    private static final String B = "b/src/main/java/demo/b/B.java";

    @TempDir Path temp;
    @TempDir Path snapshots;
    private Path root;
    private long clock = System.currentTimeMillis() - 3_600_000;

    @BeforeEach
    void project() throws Exception {
        SourceOverlay.use(org.treblereel.mcp.mcp.semantic.JavaSemanticQueries.sourceCompiler());
        root = Files.createDirectories(temp.resolve("project")).toRealPath();
        Files.writeString(
                root.resolve("pom.xml"),
                "<project><modelVersion>4.0.0</modelVersion><groupId>p</groupId>"
                        + "<artifactId>parent</artifactId><version>1</version>"
                        + "<packaging>pom</packaging><modules><module>a</module>"
                        + "<module>b</module></modules></project>");
        for (String module : List.of("a", "b")) {
            Files.createDirectories(root.resolve(module + "/target/classes"));
            Files.writeString(
                    root.resolve(module + "/pom.xml"),
                    "<project><modelVersion>4.0.0</modelVersion><parent><groupId>p</groupId>"
                            + "<artifactId>parent</artifactId><version>1</version></parent>"
                            + "<artifactId>"
                            + module
                            + "</artifactId></project>");
            Files.writeString(root.resolve(module + "/target/quill-classpath.txt"), "");
        }
        write(A, "package demo.a; public class A { public int one() { return 1; } }");
        write(OTHER, "package demo.a; public class Other { int other() { return 7; } }");
        write(B, "package demo.b; public class B { int run() { return new demo.a.A().one(); } }");
        build("a");
        build("b");
        capture("a");
        capture("b");
        assertTrue(ProjectInitializer.initializeDetailed(root, true).successful());
        // Whatever is written from here on is written after the index was taken.
        clock = System.currentTimeMillis() + 3_600_000;
    }

    @Test
    void anEditThatKeepsItsModificationTimeIsNotTakenAsBuilt() throws Exception {
        Path file = root.resolve(A);
        FileTime before = Files.getLastModifiedTime(file);
        Files.writeString(file, "package demo.a; public class A { public int one() { return 1; } int quiet() { return 0; } }");
        Files.setLastModifiedTime(file, before);
        update();
        assertEquals(A, overlay().path("files").get(0).asText());
        assertEquals(1, count("SELECT count(*) FROM class_members WHERE name = 'quiet'"));
    }

    @Test
    void unbuiltSourceIsIndexedFromItsSourceAndEqualsABuiltIndex() throws Exception {
        byte[] stale = Files.readAllBytes(root.resolve("a/target/classes/demo/a/A.class"));
        write(A, "package demo.a; public class A { public int one() { return 1; } public int newOne() { return 2; } }");
        update();
        assertEquals(1, count("SELECT count(*) FROM class_members WHERE name = 'newOne'"));
        JsonNode overlay = overlay();
        assertEquals("demo.a.A", overlay.path("classes").get(0).asText());
        assertEquals(A, overlay.path("files").get(0).asText());
        assertEquals(0, overlay.path("fallback").size());
        assertArrayEquals(stale, Files.readAllBytes(root.resolve("a/target/classes/demo/a/A.class")));
        assertEquals(SourceFileHashes.hash(root.resolve(A)), hashes().path(A).asText());
        Files.copy(ProjectIndexStore.findBestAvailableDb(root), snapshots.resolve("overlay.db"));
        build("a");
        assertEqualToFresh();
    }

    @Test
    void unchangedClassesKeepTheBuildsBytes() throws Exception {
        String before = classHashes().path("demo.a.Other").asText();
        write(A, "package demo.a; public class A { public int one() { return 3; } }");
        update();
        assertEquals(before, classHashes().path("demo.a.Other").asText());
        assertNotEquals("", before);
    }

    /**
     * A class whose source did not change still changes when what it calls does: its bytes on disk
     * name a method that no longer exists, so the compile's own bytes are taken for it too.
     */
    @Test
    void anUnchangedCallerOfAChangedSignatureIsTakenFromTheCompile() throws Exception {
        write(OTHER, "package demo.a; public class Other { long other() { return new A().one(); } }");
        write(B, "package demo.b; public class B { int run() { return 4; } }");
        build("a");
        build("b");
        update();
        assertEquals(1, count("SELECT count(*) FROM method_calls WHERE to_method = 'one' AND to_descriptor = '()I'"));
        write(A, "package demo.a; public class A { public long one() { return 1; } }");
        update();
        assertEquals(0, count("SELECT count(*) FROM method_calls WHERE to_method = 'one' AND to_descriptor = '()I'"));
        assertEquals(1, count("SELECT count(*) FROM method_calls WHERE to_method = 'one' AND to_descriptor = '()J'"));
        JsonNode overlay = overlay();
        assertEquals(List.of(A), Json.MAPPER.convertValue(overlay.path("files"), List.class));
        assertEquals(List.of(OTHER), Json.MAPPER.convertValue(overlay.path("dependents"), List.class));
        Files.copy(ProjectIndexStore.findBestAvailableDb(root), snapshots.resolve("overlay.db"));
        build("a");
        assertEqualToFresh();
    }

    /**
     * caseflows (2026-11-29): Maven compiles with debug tables the capture does not record, so
     * 191 unchanged classes differed from the compile in nothing but those tables.
     */
    @Test
    void anUnchangedClassThatDiffersOnlyInDebugTablesKeepsTheBuildsBytes() throws Exception {
        Properties settings = settings("a");
        settings.setProperty("argument.count", "0");
        settings.remove("argument.0");
        store("a", settings);
        String before = classHashes().path("demo.a.Other").asText();
        write(A, "package demo.a; public class A { public int one() { return 3; } }");
        update();
        assertEquals(List.of(), Json.MAPPER.convertValue(overlay().path("dependents"), List.class));
        assertEquals(before, classHashes().path("demo.a.Other").asText());
    }

    /**
     * A module with no changed source still calls the old members of a changed module in its
     * bytes on disk: when a signature changed, the modules compiled against it are compiled too.
     */
    @Test
    void anUnchangedModuleCallingAChangedSignatureIsTakenFromTheCompile() throws Exception {
        write(B, "package demo.b; public class B { long run() { return new demo.a.A().one(); } }");
        build("a");
        build("b");
        update();
        write(A, "package demo.a; public class A { public long one() { return 1; } }");
        update();
        assertEquals(0, count("SELECT count(*) FROM method_calls WHERE to_method = 'one' AND to_descriptor = '()I'"));
        assertEquals(1, count("SELECT count(*) FROM method_calls WHERE to_method = 'one' AND to_descriptor = '()J'"));
        assertEquals(List.of(B), Json.MAPPER.convertValue(overlay().path("dependents"), List.class));
        Files.copy(ProjectIndexStore.findBestAvailableDb(root), snapshots.resolve("overlay.db"));
        build("a");
        build("b");
        assertEqualToFresh();
    }

    /** A change that leaves every signature as it was compiles no other module. */
    @Test
    void aChangeInsideAMethodBodyCompilesNoOtherModule() throws Exception {
        write(A, "package demo.a; public class A { public int one() { return 42; } }");
        update();
        assertEquals(List.of("a:main"), Json.MAPPER.convertValue(overlay().path("units"), List.class));
    }

    @Test
    void dependentModuleCompilesAgainstTheOverlay() throws Exception {
        write(A, "package demo.a; public class A { public int one() { return 1; } public int newOne() { return 2; } }");
        write(B, "package demo.b; public class B { int run() { return new demo.a.A().newOne(); } }");
        update();
        assertEquals(List.of("a:main", "b:main"), Json.MAPPER.convertValue(overlay().path("units"), List.class));
        assertEquals(
                1,
                count("SELECT count(*) FROM method_calls WHERE to_method = 'newOne'"));
    }

    /**
     * From package on, Maven hands a reactor module's jar to the modules after it, not its classes
     * directory (caseflows, 2026-11-30: eidos/model/langchain4j against model-runtime-1.0.jar).
     */
    @Test
    void dependentModuleCompilesAgainstTheOverlayOfAPackagedModule() throws Exception {
        Path jar = root.resolve("a/target/a-1.jar");
        Path classes = root.resolve("a/target/classes");
        try (var out = new java.util.jar.JarOutputStream(Files.newOutputStream(jar));
                var files = Files.walk(classes)) {
            for (Path file : files.filter(Files::isRegularFile).toList()) {
                out.putNextEntry(
                        new java.util.jar.JarEntry(classes.relativize(file).toString()));
                out.write(Files.readAllBytes(file));
                out.closeEntry();
            }
        }
        Properties settings = settings("b");
        settings.setProperty("compileClasspath.0", jar.toString());
        store("b", settings);

        write(A, "package demo.a; public class A { public int one() { return 1; } public int newOne() { return 2; } }");
        write(B, "package demo.b; public class B { int run() { return new demo.a.A().newOne(); } }");
        update();
        assertEquals(
                List.of("a:main", "b:main"),
                Json.MAPPER.convertValue(overlay().path("units"), List.class),
                overlay().toString());
        assertEquals(1, count("SELECT count(*) FROM method_calls WHERE to_method = 'newOne'"));
    }

    @Test
    void compileErrorFallsBackForTheSourceSet() throws Exception {
        String indexed = hashes().path(A).asText();
        write(A, "package demo.a; public class A { public int one() { return missing(); } }");
        write(OTHER, "package demo.a; public class Other { int changed() { return 8; } }");
        update();
        JsonNode overlay = overlay();
        assertEquals("compile_error", overlay.path("fallback").path(A).path("reason").asText());
        assertEquals("compile_error", overlay.path("fallback").path(OTHER).path("reason").asText());
        assertEquals(0, count("SELECT count(*) FROM class_members WHERE name = 'changed'"));
        assertEquals(indexed, hashes().path(A).asText());
        assertFalse(SourceOverlay.pending(root, metadataMap(), List.of(A, OTHER)));
        write(A, "package demo.a; public class A { public int one() { return 5; } }");
        assertTrue(SourceOverlay.pending(root, metadataMap(), List.of(A, OTHER)));
    }

    @Test
    void aSourceThatStopsCompilingIsAChangeSinceTheIndexAgain() throws Exception {
        write(A, "package demo.a; public class A { public int one() { return 2; } }");
        update();
        assertEquals(SourceFileHashes.hash(root.resolve(A)), hashes().path(A).asText());
        // The capture is gone; the file was indexed at this content.
        Files.delete(root.resolve("a/target/quill-java-main.properties"));
        update();
        JsonNode fallback = overlay().path("fallback").path(A);
        assertEquals("capture_unavailable", fallback.path("reason").asText());
        assertEquals("source_set_unknown", fallback.path("detail").asText());
        assertNotEquals(SourceFileHashes.hash(root.resolve(A)), hashes().path(A).asText());
        assertEquals(64, hashes().path(A).asText().length());
    }

    /**
     * caseflows (2026-11-29): 68 of 73 unbuilt sources had a build file changed since the capture,
     * mostly a new module or dependency. They are compiled with the captured settings and marked.
     */
    @Test
    void aChangedBuildFileCompilesWithTheCapturedSettingsAndIsMarked() throws Exception {
        Files.writeString(root.resolve("a/pom.xml"), Files.readString(root.resolve("a/pom.xml")) + "\n");
        write(A, "package demo.a; public class A { public int one() { return 2; } int later() { return 3; } }");
        write(B, "package demo.b; public class B { int run() { return 4; } int more() { return 5; } }");
        update();
        JsonNode overlay = overlay();
        assertEquals(0, overlay.path("fallback").size(), overlay.toString());
        assertEquals(List.of(A), Json.MAPPER.convertValue(overlay.path("stale_settings"), List.class));
        assertEquals(1, count("SELECT count(*) FROM class_members WHERE name = 'later'"));
        assertEquals(1, count("SELECT count(*) FROM class_members WHERE name = 'more'"));
    }

    @Test
    void aDependencyTheCapturedClasspathLacksFallsBack() throws Exception {
        Files.writeString(root.resolve("a/pom.xml"), Files.readString(root.resolve("a/pom.xml")) + "\n");
        write(A, "package demo.a; public class A { public int one() { return new added.Dependency().value(); } }");
        update();
        assertEquals("compile_error", overlay().path("fallback").path(A).path("reason").asText());
    }

    @Test
    void processorAnnotatedFileFallsBack() throws Exception {
        Path jar = processorJar();
        capture("a", jar);
        Files.writeString(root.resolve("a/target/quill-classpath.txt"), jar.toString());
        write(A, "package demo.a; public class A { @q.Gen public int one() { return 1; } int marked() { return 0; } }");
        write(OTHER, "package demo.a; public class Other { int changed() { return 8; } }");
        update();
        JsonNode overlay = overlay();
        assertEquals("processor_annotation", overlay.path("fallback").path(A).path("reason").asText());
        assertEquals(OTHER, overlay.path("files").get(0).asText());
        assertEquals(0, count("SELECT count(*) FROM class_members WHERE name = 'marked'"));
        assertEquals(1, count("SELECT count(*) FROM class_members WHERE name = 'changed'"));
    }

    @Test
    void kotlinAndGeneratedSourceSetsFallBack() throws Exception {
        Path kotlin = root.resolve("a/src/main/kotlin/demo/a/K.kt");
        Files.createDirectories(kotlin.getParent());
        Files.writeString(kotlin, "package demo.a\nclass K\n");
        Path generated = root.resolve("b/target/generated-sources/annotations/demo/b/Gen.java");
        Files.createDirectories(generated.getParent());
        Files.writeString(generated, "package demo.b; class Gen {}");
        Properties settings = settings("b");
        settings.setProperty("generatedSourcesDirectory", "target/generated-sources/annotations");
        store("b", settings);
        write(A, "package demo.a; public class A { public int one() { return 2; } }");
        write(B, "package demo.b; public class B { int run() { return 4; } }");
        update();
        JsonNode overlay = overlay();
        assertEquals("kotlin_sources", overlay.path("fallback").path(A).path("reason").asText());
        assertEquals("generated_classes", overlay.path("fallback").path(B).path("reason").asText());
    }

    @Test
    void removedSourceDropsItsClasses() throws Exception {
        assertEquals(1, count("SELECT count(*) FROM classes WHERE class_name = 'demo.a.Other'"));
        Files.delete(root.resolve(OTHER));
        update();
        assertEquals(0, count("SELECT count(*) FROM classes WHERE class_name = 'demo.a.Other'"));
        assertEquals(OTHER, overlay().path("removed").get(0).asText());
        update();
        assertEquals(0, count("SELECT count(*) FROM classes WHERE class_name = 'demo.a.Other'"));
    }

    @Test
    void rebuiltModuleDropsItsOverlayOnly() throws Exception {
        write(A, "package demo.a; public class A { public int one() { return 1; } public int newOne() { return 2; } }");
        write(B, "package demo.b; public class B { int run() { return 4; } int more() { return 5; } }");
        update();
        assertEquals(2, overlay().path("files").size());
        build("a");
        update();
        JsonNode overlay = overlay();
        assertEquals(List.of("b:main"), Json.MAPPER.convertValue(overlay.path("units"), List.class));
        assertEquals(List.of(B), Json.MAPPER.convertValue(overlay.path("files"), List.class));
        assertEquals(1, count("SELECT count(*) FROM class_members WHERE name = 'newOne'"));
        assertEquals(1, count("SELECT count(*) FROM class_members WHERE name = 'more'"));
    }

    @Test
    void secondRunReusesTheCompiledOutput() throws Exception {
        write(A, "package demo.a; public class A { public int one() { return 2; } }");
        update();
        Path compiled = root.resolve(".quill/source-overlay/a/main/classes/demo/a/A.class");
        FileTime written = Files.getLastModifiedTime(compiled);
        String key = Files.readString(root.resolve(".quill/source-overlay/a/main/key.sha256"));
        update();
        assertEquals(written, Files.getLastModifiedTime(compiled));
        assertEquals(key, Files.readString(root.resolve(".quill/source-overlay/a/main/key.sha256")));
        assertEquals(A, overlay().path("files").get(0).asText());
    }

    @Test
    void aBuiltProjectHasNoOverlay() throws Exception {
        update();
        assertNull(metadataMap().get(SourceOverlay.METADATA));
        write(A, "package demo.a; public class A { public int one() { return 2; } }");
        build("a");
        update();
        assertNull(metadataMap().get(SourceOverlay.METADATA));
    }

    @Test
    void aProjectWithoutCapturesKeepsTrustingItsBuild() throws Exception {
        Files.delete(root.resolve("a/target/quill-java-main.properties"));
        write(A, "package demo.a; public class A { public int one() { return 2; } public int built() { return 3; } }");
        build("a");
        update();
        assertNull(metadataMap().get(SourceOverlay.METADATA));
        assertEquals(SourceFileHashes.hash(root.resolve(A)), hashes().path(A).asText());
        assertEquals(1, count("SELECT count(*) FROM class_members WHERE name = 'built'"));
        write(A, "package demo.a; public class A { public int one() { return 4; } }");
        update();
        assertEquals("capture_unavailable", overlay().path("fallback").path(A).path("reason").asText());
    }

    @Test
    void withoutACompilerNothingIsTakenFromSources() throws Exception {
        SourceOverlay.use(null);
        write(A, "package demo.a; public class A { public int one() { return 2; } }");
        update();
        assertNull(metadataMap().get(SourceOverlay.METADATA));
    }

    @Test
    void coveredModulesAreThoseTakenFromSourceWithoutOpenChanges() throws Exception {
        write(A, "package demo.a; public class A { public int one() { return 2; } }");
        update();
        assertEquals(java.util.Set.of("a"), SourceOverlay.coveredModules(metadataMap(), List.of()));
        assertEquals(java.util.Set.of(), SourceOverlay.coveredModules(metadataMap(), List.of(OTHER)));
        assertEquals(java.util.Set.of("a"), SourceOverlay.coveredModules(metadataMap(), List.of(B)));
    }

    /** Nobody built the module with its changed build file, so it still asks for a build. */
    @Test
    void aModuleCompiledWithEarlierSettingsIsNotCovered() throws Exception {
        Files.writeString(root.resolve("a/pom.xml"), Files.readString(root.resolve("a/pom.xml")) + "\n");
        write(A, "package demo.a; public class A { public int one() { return 2; } }");
        write(B, "package demo.b; public class B { int run() { return 4; } }");
        update();
        assertEquals(java.util.Set.of("b"), SourceOverlay.coveredModules(metadataMap(), List.of()));
    }

    /** A drift nothing can be taken from must not wait for an index run that holds the lock. */
    @Test
    void aDriftWithNothingToCompileDoesNotWaitForTheIndexLock() throws Exception {
        var held = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        Thread holder = new Thread(() -> {
            try {
                ProjectIndexLock.withLock(root, () -> {
                    held.countDown();
                    try { release.await(); } catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
                    return null;
                });
            } catch (java.io.IOException failure) { throw new java.io.UncheckedIOException(failure); }
        });
        holder.start();
        try {
            assertTrue(held.await(5, java.util.concurrent.TimeUnit.SECONDS));
            org.junit.jupiter.api.Assertions.assertTimeoutPreemptively(
                    java.time.Duration.ofSeconds(5),
                    () -> assertFalse(ProjectUpdater.updateFromSources(root, List.of("README.md"))));
        } finally {
            release.countDown();
            holder.join();
        }
    }

    /** A worker that died or timed out once is asked again; a closed registry can kill it. */
    @Test
    void aWorkerThatFailsOnceIsAskedAgain() throws Exception {
        var real = org.treblereel.mcp.mcp.semantic.JavaSemanticQueries.sourceCompiler();
        int[] calls = {0};
        SourceOverlay.use(new SourceOverlay.Compiler() {
            public JsonNode request(Path root, Path anchor, java.util.Map<Path, Path> before) {
                return real.request(root, anchor, before);
            }
            public JsonNode compile(Path root, Path anchor, Path output, java.util.Map<Path, Path> before) {
                return calls[0]++ == 0
                        ? Json.MAPPER.createObjectNode().put("status", "timeout")
                        : real.compile(root, anchor, output, before);
            }
        });
        write(A, "package demo.a; public class A { public int one() { return 2; } }");
        update();
        assertEquals(List.of(A), Json.MAPPER.convertValue(overlay().path("files"), List.class));
    }

    /** A compiler that stays unavailable is not a verdict on the source: a later run tries again. */
    @Test
    void anUnavailableCompilerLeavesTheSourcePending() throws Exception {
        var real = org.treblereel.mcp.mcp.semantic.JavaSemanticQueries.sourceCompiler();
        SourceOverlay.use(new SourceOverlay.Compiler() {
            public JsonNode request(Path root, Path anchor, java.util.Map<Path, Path> before) {
                return real.request(root, anchor, before);
            }
            public JsonNode compile(Path root, Path anchor, Path output, java.util.Map<Path, Path> before) {
                return Json.MAPPER.createObjectNode().put("status", "worker_unavailable");
            }
        });
        write(A, "package demo.a; public class A { public int one() { return 2; } }");
        update();
        assertEquals("compile_unavailable", overlay().path("fallback").path(A).path("reason").asText());
        assertTrue(SourceOverlay.pending(root, metadataMap(), List.of(A)));
    }

    /** A second top-level class the new source no longer declares leaves the index. */
    @Test
    void aSecondTopLevelClassRemovedFromItsSourceLeavesTheIndex() throws Exception {
        write(A, "package demo.a; public class A { public int one() { return 1; } } class Extra {}");
        build("a");
        update();
        assertEquals(1, count("SELECT count(*) FROM classes WHERE class_name = 'demo.a.Extra'"));
        write(A, "package demo.a; public class A { public int one() { return 2; } }");
        update();
        assertEquals(0, count("SELECT count(*) FROM classes WHERE class_name = 'demo.a.Extra'"));
    }

    /** A jar replaced in place, as a SNAPSHOT is, compiles again. */
    @Test
    void aJarReplacedInPlaceCompilesAgain() throws Exception {
        Path jar = jar("dep.jar", "package q; public class Dep { public static int value() { return 1; } }");
        capture("a", jar);
        write(A, "package demo.a; public class A { public int one() { return q.Dep.value(); } }");
        update();
        assertEquals(List.of(A), Json.MAPPER.convertValue(overlay().path("files"), List.class));
        Files.delete(jar);
        jar("dep.jar", "package q; public class Other {}");
        update();
        assertEquals("compile_error", overlay().path("fallback").path(A).path("reason").asText());
    }

    /** A source set that does not compile is not compiled again until its inputs change. */
    @Test
    void aCompileErrorIsNotCompiledAgainForTheSameInputs() throws Exception {
        var real = org.treblereel.mcp.mcp.semantic.JavaSemanticQueries.sourceCompiler();
        int[] calls = {0};
        SourceOverlay.use(new SourceOverlay.Compiler() {
            public JsonNode request(Path root, Path anchor, java.util.Map<Path, Path> before) {
                return real.request(root, anchor, before);
            }
            public JsonNode compile(Path root, Path anchor, Path output, java.util.Map<Path, Path> before) {
                calls[0]++;
                return real.compile(root, anchor, output, before);
            }
        });
        write(A, "package demo.a; public class A { public int one() { return missing(); } }");
        update();
        update();
        assertEquals("compile_error", overlay().path("fallback").path(A).path("reason").asText());
        assertEquals(1, calls[0]);
    }

    /** A source set compiled against one that fell back would rest on that set's stale classes. */
    @Test
    void aSetCompiledAgainstOneThatFellBackFallsBack() throws Exception {
        write(A, "package demo.a; public class A { public int one() { return missing(); } }");
        write(B, "package demo.b; public class B { int run() { return 9; } }");
        update();
        assertEquals("upstream_fallback", overlay().path("fallback").path(B).path("reason").asText());
    }

    /** The overlay directory is Quill's own: a link in it is not followed. */
    @Test
    void aLinkInTheOverlayDirectoryIsNotFollowed() throws Exception {
        Path elsewhere = Files.createDirectories(temp.resolve("elsewhere"));
        Files.createDirectories(root.resolve(".quill/source-overlay"));
        Files.createSymbolicLink(root.resolve(".quill/source-overlay/a"), elsewhere);
        write(A, "package demo.a; public class A { public int one() { return 2; } }");
        update();
        assertEquals("unsafe_output", overlay().path("fallback").path(A).path("reason").asText());
        try (var files = Files.list(elsewhere)) {
            assertEquals(0, files.count());
        }
    }

    /** Lombok's field defaults change classes that carry no annotation at all. */
    @Test
    void lombokFieldDefaultsFallBack() throws Exception {
        Files.writeString(root.resolve("lombok.config"), "lombok.fieldDefaults.defaultPrivate = true\n");
        write(A, "package demo.a; public class A { public int one() { return 2; } }");
        update();
        assertEquals("processor_config", overlay().path("fallback").path(A).path("reason").asText());
    }

    /** An overlay that fails keeps the unbuilt sources as changes since the index. */
    @Test
    void aFailingOverlayKeepsTheSourcesChanged() throws Exception {
        SourceOverlay.use(new SourceOverlay.Compiler() {
            public JsonNode request(Path root, Path anchor, java.util.Map<Path, Path> before) {
                throw new IllegalStateException("broken capture reader");
            }
            public JsonNode compile(Path root, Path anchor, Path output, java.util.Map<Path, Path> before) {
                throw new IllegalStateException("broken capture reader");
            }
        });
        write(A, "package demo.a; public class A { public int one() { return 2; } }");
        update();
        assertEquals("overlay_failed", overlay().path("fallback").path(A).path("reason").asText());
        assertNotEquals(SourceFileHashes.hash(root.resolve(A)), hashes().path(A).asText());
    }

    private Path jar(String name, String source) throws Exception {
        Path sources = Files.createDirectories(temp.resolve("jar-src-" + System.nanoTime()));
        Path classes = Files.createDirectories(temp.resolve("jar-classes-" + System.nanoTime()));
        String type = source.replaceAll("(?s).*class (\\w+).*", "$1");
        Path file = Files.createDirectories(sources.resolve("q")).resolve(type + ".java");
        Files.writeString(file, source);
        assertEquals(0, ToolProvider.getSystemJavaCompiler().run(null, null, null, "-d", classes.toString(), file.toString()));
        Path jar = temp.resolve(name).toAbsolutePath();
        try (var out = new java.util.jar.JarOutputStream(Files.newOutputStream(jar))) {
            out.putNextEntry(new java.util.jar.JarEntry("q/" + type + ".class"));
            out.write(Files.readAllBytes(classes.resolve("q/" + type + ".class")));
            out.closeEntry();
        }
        return jar;
    }

    /** A change that only deletes a source still asks for a run: its classes are in the index. */
    @Test
    void aDeletionAloneIsPending() throws Exception {
        Files.delete(root.resolve(OTHER));
        assertTrue(SourceOverlay.pending(root, metadataMap(), List.of(OTHER)));
        update();
        assertEquals(0, count("SELECT count(*) FROM classes WHERE class_name = 'demo.a.Other'"));
        assertFalse(SourceOverlay.pending(root, metadataMap(), List.of(OTHER)));
    }

    private void update() throws Exception {
        Path base = ProjectIndexStore.findBestAvailableDb(root);
        var result = ProjectInitializer.initializeLockedDetailed(root, true, false, base);
        assertTrue(result.successful(), result.diagnostic());
    }

    private void assertEqualToFresh() throws Exception {
        Assumptions.assumeTrue(Files.isRegularFile(COMPARE), "compare_index.py not found");
        assertTrue(ProjectInitializer.initializeDetailed(root, true).successful());
        Process process;
        try {
            process =
                    new ProcessBuilder(
                                    "python3.14",
                                    COMPARE.toString(),
                                    snapshots.resolve("overlay.db").toString(),
                                    ProjectIndexStore.findBestAvailableDb(root).toString())
                            .redirectErrorStream(true)
                            .start();
        } catch (java.io.IOException missing) {
            Assumptions.abort("python3.14 is not available: " + missing.getMessage());
            return;
        }
        String output = new String(process.getInputStream().readAllBytes());
        assertTrue(process.waitFor(60, TimeUnit.SECONDS));
        // Every table equals the index of the real build. The metadata differs in what must:
        // the fingerprint of the outputs on disk and the record of the overlay itself.
        for (String line : output.lines().toList()) {
            if (line.startsWith("  A:") || line.startsWith("  B:"))
                assertTrue(line.contains("'state_fingerprint'") || line.contains("'source_overlay'"), output);
            else assertTrue(line.startsWith("metadata:"), output);
        }
        assertTrue(output.contains("'source_overlay'"), output);
    }

    /** Writes a source with a modification time after everything written so far. */
    private void write(String path, String text) throws Exception {
        Path file = root.resolve(path);
        Files.createDirectories(file.getParent());
        Files.writeString(file, text);
        Files.setLastModifiedTime(file, FileTime.from(Instant.ofEpochMilli(clock += 10_000)));
    }

    /** Compiles a module as a build would, its classes newer than its sources. */
    private void build(String module) throws Exception {
        Path classes = root.resolve(module + "/target/classes");
        List<String> args = new ArrayList<>(List.of("--release", "17", "-g", "-proc:none", "-d", classes.toString(), "-cp", root.resolve("a/target/classes").toString()));
        try (var files = Files.walk(root.resolve(module + "/src/main/java"))) {
            files.filter(file -> file.toString().endsWith(".java")).forEach(file -> args.add(file.toString()));
        }
        assertEquals(0, ToolProvider.getSystemJavaCompiler().run(null, null, null, args.toArray(String[]::new)));
        clock += 10_000;
        try (var files = Files.walk(classes)) {
            for (Path file : files.filter(Files::isRegularFile).toList())
                Files.setLastModifiedTime(file, FileTime.from(Instant.ofEpochMilli(clock)));
        }
    }

    private void capture(String module, Path... extraClasspath) throws Exception {
        Properties settings = new Properties();
        settings.setProperty("compilerSettingsProtocol", "1");
        settings.setProperty("evidence", "successful_mojo");
        settings.setProperty("sourceSet", "main");
        settings.setProperty("release", "17");
        settings.setProperty("jdkHome", System.getProperty("java.home"));
        Properties jdk = new Properties();
        try (var reader = Files.newBufferedReader(Path.of(System.getProperty("java.home"), "release"))) {
            jdk.load(reader);
        }
        settings.setProperty("jdkVersion", jdk.getProperty("JAVA_VERSION").replace("\"", ""));
        settings.setProperty("sourceRoot.count", "1");
        settings.setProperty("sourceRoot.0", root.resolve(module + "/src/main/java").toString());
        List<String> classpath = new ArrayList<>();
        if (module.equals("b")) classpath.add(root.resolve("a/target/classes").toString());
        for (Path extra : extraClasspath) classpath.add(extra.toString());
        settings.setProperty("compileClasspath.count", Integer.toString(classpath.size()));
        for (int i = 0; i < classpath.size(); i++) settings.setProperty("compileClasspath." + i, classpath.get(i));
        settings.setProperty("argument.count", "1");
        settings.setProperty("argument.0", "-g");
        settings.setProperty("buildInput.count", "1");
        settings.setProperty("buildInput.path.0", root.resolve(module + "/pom.xml").toString());
        settings.setProperty("buildInput.sha256.0", SourceFileHashes.hash(root.resolve(module + "/pom.xml")));
        store(module, settings);
    }

    private Properties settings(String module) throws Exception {
        Properties settings = new Properties();
        try (var reader = Files.newBufferedReader(root.resolve(module + "/target/quill-java-main.properties"))) {
            settings.load(reader);
        }
        return settings;
    }

    private void store(String module, Properties settings) throws Exception {
        try (var writer = Files.newBufferedWriter(root.resolve(module + "/target/quill-java-main.properties"))) {
            settings.store(writer, "fixture");
        }
    }

    /** A jar with a SOURCE-retention annotation and a processor service entry. */
    private Path processorJar() throws Exception {
        Path sources = Files.createDirectories(temp.resolve("processor-src/q"));
        Path classes = Files.createDirectories(temp.resolve("processor-classes"));
        Path source = Files.writeString(sources.resolve("Gen.java"),
                "package q; @java.lang.annotation.Retention(java.lang.annotation.RetentionPolicy.SOURCE) public @interface Gen {}");
        assertEquals(0, ToolProvider.getSystemJavaCompiler().run(null, null, null, "-d", classes.toString(), source.toString()));
        Path jar = temp.resolve("processor.jar").toAbsolutePath();
        try (var out = new java.util.jar.JarOutputStream(Files.newOutputStream(jar))) {
            out.putNextEntry(new java.util.jar.JarEntry("q/Gen.class"));
            out.write(Files.readAllBytes(classes.resolve("q/Gen.class")));
            out.closeEntry();
            out.putNextEntry(new java.util.jar.JarEntry("META-INF/services/javax.annotation.processing.Processor"));
            out.write("q.Processor\n".getBytes(java.nio.charset.StandardCharsets.UTF_8));
            out.closeEntry();
        }
        return jar.toRealPath();
    }

    private JsonNode overlay() throws Exception {
        return Json.MAPPER.readTree(metadataMap().getOrDefault(SourceOverlay.METADATA, "{}"));
    }

    private JsonNode hashes() throws Exception {
        return Json.MAPPER.readTree(metadataMap().get("source_input_hashes"));
    }

    private JsonNode classHashes() throws Exception {
        return Json.MAPPER.readTree(metadataMap().get(DatabaseDelta.CLASS_FILE_HASHES));
    }

    private java.util.Map<String, String> metadataMap() {
        return QuillDatabase.open(ProjectIndexStore.findBestAvailableDb(root))
                .withHandle(h -> new org.treblereel.mcp.db.IndexRepository(h).getMetadata());
    }

    private long count(String sql) {
        return QuillDatabase.open(ProjectIndexStore.findBestAvailableDb(root))
                .withHandle(h -> h.createQuery(sql).mapTo(Long.class).one());
    }
}

package org.treblereel.mcp.mcp.semantic;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import javax.tools.ToolProvider;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.treblereel.mcp.mcp.JavaEvidenceFixture;

class JavaSourceCompileTest {
    @TempDir Path temp;
    Path root, source, output;

    @BeforeEach
    void module() throws Exception {
        root = Files.createDirectories(temp.resolve("project")).toRealPath();
        Files.writeString(root.resolve("pom.xml"), "<project/>");
        source = root.resolve("src/main/java/demo/A.java");
        Files.createDirectories(source.getParent());
        Files.writeString(source, "package demo; public class A { int one() { return 1; } }");
        Files.createDirectories(root.resolve("target/classes"));
        JavaEvidenceFixture.writeCompilerSettings(root);
        output = root.resolve(".quill/source-overlay/_root/main/classes");
    }

    @Test
    void compilesTheAnchorsModuleIntoTheOutputDirectory() throws Exception {
        List<String> before = listing(root.resolve("target"));
        JsonNode result = JavaSemanticQueries.compile(root, source, output, Map.of());
        assertEquals("ok", result.path("status").asText(), result.toString());
        assertEquals("demo.A", result.path("classes").get(0).path("name").asText());
        assertEquals(source.toString(), result.path("classes").get(0).path("source").asText());
        assertTrue(Files.exists(output.resolve("demo/A.class")));
        assertEquals(before, listing(root.resolve("target")));
        assertEquals("main", result.path("source_set").asText());
        assertEquals(64, result.path("inputs_sha256").asText().length());
    }

    /**
     * caseflows (2026-11-29): Maven and Gradle compile with -g by default and the capture does not
     * say so; without local variable tables an anonymous constructor read differently.
     */
    @Test
    void compilesWithFullDebugTablesWhenTheCaptureNamesNone() throws Exception {
        Files.writeString(source, "package demo; public class A { int one(int value) { int doubled = value * 2; return doubled; } }");
        JsonNode result = JavaSemanticQueries.compile(root, source, output, Map.of());
        assertEquals("ok", result.path("status").asText(), result.toString());
        String[] found = {null};
        new org.objectweb.asm.ClassReader(Files.readAllBytes(output.resolve("demo/A.class"))).accept(
                new org.objectweb.asm.ClassVisitor(org.objectweb.asm.Opcodes.ASM9) {
                    @Override
                    public org.objectweb.asm.MethodVisitor visitMethod(int access, String name, String descriptor, String signature, String[] exceptions) {
                        return new org.objectweb.asm.MethodVisitor(org.objectweb.asm.Opcodes.ASM9) {
                            @Override
                            public void visitLocalVariable(String local, String type, String generic,
                                    org.objectweb.asm.Label start, org.objectweb.asm.Label end, int index) {
                                if (local.equals("doubled")) found[0] = local;
                            }
                        };
                    }
                }, 0);
        assertEquals("doubled", found[0]);
    }

    @Test
    void reportsErrorsWithoutClasses() throws Exception {
        Files.writeString(source, "package demo; public class A { int one() { return missing(); } }");
        JsonNode result = JavaSemanticQueries.compile(root, source, output, Map.of());
        assertEquals("errors", result.path("status").asText(), result.toString());
        assertEquals(source.toString(), result.path("error_files").get(0).asText());
        assertEquals(0, result.path("classes").size());
    }

    @Test
    void reportsCaptureProblemsUnchanged() throws Exception {
        Files.delete(root.resolve("target/quill-java-main.properties"));
        JsonNode result = JavaSemanticQueries.compile(root, source, output, Map.of());
        assertEquals("source_set_unknown", result.path("status").asText());
        assertFalse(Files.exists(output));
    }

    @Test
    void inputsHashChangesWithASourceEdit() throws Exception {
        String first = JavaSemanticQueries.compileRequest(root, source, Map.of()).path("inputs_sha256").asText();
        assertEquals(first, JavaSemanticQueries.compileRequest(root, source, Map.of()).path("inputs_sha256").asText());
        Files.writeString(source, "package demo; public class A { int two() { return 2; } }");
        assertNotEquals(first, JavaSemanticQueries.compileRequest(root, source, Map.of()).path("inputs_sha256").asText());
    }

    @Test
    void overlayDirectoryPrecedesItsClasspathEntry() throws Exception {
        Path stale = Files.createDirectories(temp.resolve("dep/target/classes")).toRealPath();
        Path fresh = Files.createDirectories(temp.resolve("dep-overlay")).toRealPath();
        compileDep(stale, "package dep; public class Dep {}");
        compileDep(fresh, "package dep; public class Dep { public static int added() { return 1; } }");
        Path capture = root.resolve("target/quill-java-main.properties");
        var settings = new Properties();
        try (var reader = Files.newBufferedReader(capture)) { settings.load(reader); }
        settings.setProperty("compileClasspath.count", "1");
        settings.setProperty("compileClasspath.0", stale.toString());
        try (var writer = Files.newBufferedWriter(capture)) { settings.store(writer, "fixture"); }
        Files.writeString(source, "package demo; public class A { int one() { return dep.Dep.added(); } }");
        JsonNode without = JavaSemanticQueries.compile(root, source, output, Map.of());
        assertEquals("errors", without.path("status").asText(), without.toString());
        JsonNode with = JavaSemanticQueries.compile(root, source, output, Map.of(stale, fresh));
        assertEquals("ok", with.path("status").asText(), with.toString());
        assertNotEquals(without.path("inputs_sha256").asText(), with.path("inputs_sha256").asText());
    }

    private void compileDep(Path classes, String text) throws Exception {
        Path file = Files.createDirectories(temp.resolve("dep-src-" + classes.getFileName()).resolve("dep")).resolve("Dep.java");
        Files.writeString(file, text);
        assertEquals(0, ToolProvider.getSystemJavaCompiler().run(null, null, null, "-d", classes.toString(), file.toString()));
    }

    private static List<String> listing(Path directory) throws Exception {
        try (var files = Files.walk(directory)) {
            return new ArrayList<>(files.map(Path::toString).sorted().toList());
        }
    }
}

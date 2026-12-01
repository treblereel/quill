package org.treblereel.mcp.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import javax.tools.ToolProvider;
import org.jboss.jandex.Index;
import org.jboss.jandex.Indexer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The class-reference graph between non-bean classes is built only when the caller keeps it. */
class ClassReferenceGraphTest {

    @TempDir Path root;

    @Test
    void cdiResolutionWithoutClassReferencesKeepsBeansAndInjectionPoints() throws Exception {
        Index index =
                index(
                        "jakarta.enterprise.context.Dependent",
                        """
                        package sample;
                        @jakarta.enterprise.context.Dependent class Service { @jakarta.inject.Inject Helper helper; }
                        @jakarta.enterprise.context.Dependent class Helper {}
                        class Plain { Other other; }
                        class Other {}
                        """);

        var full = BeanResolver.resolve(index, null, Map.of(), true);
        var lean = BeanResolver.resolve(index, null, Map.of(), false);

        assertTrue(full.dependencies().stream().anyMatch(d -> "CLASS_REFERENCE".equals(d.kind())));
        assertTrue(lean.dependencies().stream().noneMatch(d -> "CLASS_REFERENCE".equals(d.kind())));
        assertEquals(full.beans(), lean.beans());
        assertEquals(full.injectionPoints(), lean.injectionPoints());
        assertEquals(
                List.of("sample.Helper", "sample.Service"),
                lean.classNameToId().keySet().stream().sorted().toList());
    }

    @Test
    void springResolutionWithoutClassReferencesKeepsBeansAndInjectionPoints() throws Exception {
        Index index =
                index(
                        "org.springframework.stereotype.Component",
                        """
                        package sample;
                        @org.springframework.stereotype.Component class Service { Service(Helper helper) {} }
                        @org.springframework.stereotype.Component class Helper {}
                        class Plain { Other other; }
                        class Other {}
                        """);

        var full = SpringResolver.resolve(index, null, true);
        var lean = SpringResolver.resolve(index, null, false);

        assertTrue(full.dependencies().stream().anyMatch(d -> "CLASS_REFERENCE".equals(d.kind())));
        assertTrue(lean.dependencies().stream().noneMatch(d -> "CLASS_REFERENCE".equals(d.kind())));
        assertEquals(full.beans(), lean.beans());
        assertEquals(full.injectionPoints(), lean.injectionPoints());
        assertEquals(
                List.of("sample.Helper", "sample.Service"),
                lean.classNameToId().keySet().stream().sorted().toList());
    }

    private Index index(String beanAnnotation, String body) throws Exception {
        for (String name : List.of(beanAnnotation, "jakarta.inject.Inject")) {
            int dot = name.lastIndexOf('.');
            source(
                    name,
                    "package "
                            + name.substring(0, dot)
                            + "; @java.lang.annotation.Retention(java.lang.annotation.RetentionPolicy.RUNTIME)"
                            + " public @interface "
                            + name.substring(dot + 1)
                            + " {}");
        }
        source("sample.Facts", body);
        Path out = Files.createDirectories(root.resolve("classes"));
        List<String> args = new ArrayList<>(List.of("-d", out.toString()));
        try (var files = Files.walk(root.resolve("src"))) {
            files.filter(p -> p.toString().endsWith(".java"))
                    .map(Path::toString)
                    .forEach(args::add);
        }
        assertEquals(
                0,
                ToolProvider.getSystemJavaCompiler()
                        .run(null, null, null, args.toArray(String[]::new)));
        Indexer indexer = new Indexer();
        try (var files = Files.walk(out)) {
            for (Path p : files.filter(p -> p.toString().endsWith(".class")).toList())
                try (var in = Files.newInputStream(p)) {
                    indexer.index(in);
                }
        }
        return indexer.complete();
    }

    private void source(String name, String text) throws Exception {
        Path p = root.resolve("src/" + name.replace('.', '/') + ".java");
        Files.createDirectories(p.getParent());
        Files.writeString(p, text);
    }
}

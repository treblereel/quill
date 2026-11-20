package org.treblereel.mcp.mcp.spring;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jdbi.v3.core.Jdbi;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.treblereel.mcp.mcp.JavaEvidenceFixture;
import org.treblereel.mcp.mcp.TestReads;
import org.treblereel.mcp.mcp.spring.SpringPropertyValues.Kind;
import org.treblereel.mcp.mcp.spring.SpringPropertyValues.Lookup;

class SpringPropertyValuesTest {
    @TempDir Path root;

    private Jdbi index(Map<String, String> resources) throws Exception {
        Map<String, String> files = new LinkedHashMap<>();
        files.put("src/main/java/p/Fixture.java", "package p; class Fixture {}");
        resources.forEach((name, text) -> files.put("src/main/resources/" + name, text));
        return JavaEvidenceFixture.index(root, files);
    }

    private static Lookup value(Jdbi db, String key, String... profiles) throws Exception {
        return TestReads.read(
                db, scope -> SpringPropertyValues.value(scope, ".", key, List.of(profiles)));
    }

    @Test
    void baseValue() throws Exception {
        var db = index(Map.of("application.properties", "app.mode=web\n"));
        assertEquals(new Lookup(Kind.PRESENT, "web", null), value(db, "app.mode"));
    }

    @Test
    void profileFileOverridesBase() throws Exception {
        var db =
                index(
                        Map.of(
                                "application.properties", "app.mode=web\n",
                                "application-auth.properties", "app.mode=auth\n"));
        assertEquals("auth", value(db, "app.mode", "auth").value());
        assertEquals("web", value(db, "app.mode").value());
    }

    @Test
    void laterProfileWins() throws Exception {
        var db =
                index(
                        Map.of(
                                "application-a.properties", "app.mode=a\n",
                                "application-b.properties", "app.mode=b\n"));
        assertEquals("b", value(db, "app.mode", "a", "b").value());
        assertEquals("a", value(db, "app.mode", "b", "a").value());
    }

    @Test
    void absent() throws Exception {
        var db = index(Map.of("application.properties", "app.mode=web\n"));
        assertEquals(Kind.ABSENT, value(db, "app.other").kind());
    }

    @Test
    void placeholderDepends() throws Exception {
        var db = index(Map.of("application.properties", "app.mode=${APP_MODE:web}\n"));
        Lookup lookup = value(db, "app.mode");
        assertEquals(Kind.DEPENDS, lookup.kind());
        assertTrue(lookup.dependsOn().contains("APP_MODE"), lookup.toString());
    }

    @Test
    void yamlScalar() throws Exception {
        var db = index(Map.of("application.yml", "app:\n  mode: web\n"));
        assertEquals(new Lookup(Kind.PRESENT, "web", null), value(db, "app.mode"));
    }

    @Test
    void yamlProfileDocumentDepends() throws Exception {
        var db =
                index(
                        Map.of(
                                "application.yml",
                                "app:\n  other: x\n---\nspring:\n  config:\n    activate:\n      on-profile: auth\napp:\n  mode: auth\n"));
        Lookup lookup = value(db, "app.mode");
        assertEquals(Kind.DEPENDS, lookup.kind(), lookup.toString());
        assertTrue(lookup.dependsOn().contains("application.yml"), lookup.toString());
    }

    @Test
    void propertiesProfileDocumentDepends() throws Exception {
        var db =
                index(
                        Map.of(
                                "application.properties",
                                "a.enabled=false\n#---\nspring.config.activate.on-profile=dev\na.enabled=true\n"));
        Lookup lookup = value(db, "a.enabled");
        assertEquals(Kind.DEPENDS, lookup.kind(), lookup.toString());
    }

    @Test
    void nestedYamlGroupIsReadable() throws Exception {
        var db =
                index(
                        Map.of(
                                "application.yml",
                                "spring:\n  profiles:\n    group:\n      github: mysql\n"));
        assertEquals(
                new Lookup(Kind.PRESENT, "mysql", null), value(db, "spring.profiles.group.github"));
    }
}

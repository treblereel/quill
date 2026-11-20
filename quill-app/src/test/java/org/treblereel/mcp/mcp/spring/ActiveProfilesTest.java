package org.treblereel.mcp.mcp.spring;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.treblereel.mcp.mcp.JavaEvidenceFixture;
import org.treblereel.mcp.mcp.TestReads;

class ActiveProfilesTest {
    @TempDir Path root;

    private static final List<String> APOLLO =
            List.of("apollo-portal", "apollo-adminservice", "apollo-configservice");

    @Test
    void moduleScopedClauses() {
        var profiles =
                ActiveProfiles.fromPrompt(
                        "Profile: apollo-portal runs with spring.profiles.active=github,auth (github also activates the mysql profile group); apollo-adminservice and apollo-configservice run with github.",
                        APOLLO);
        assertEquals(List.of("github", "auth"), profiles.declared("apollo-portal"));
        assertEquals(List.of(), profiles.declared("apollo-adminservice"));
        assertFalse(profiles.isEmpty());
    }

    @Test
    void globalClause() {
        var profiles = ActiveProfiles.fromPrompt("Run with spring.profiles.active=dev", APOLLO);
        assertEquals(List.of("dev"), profiles.declared("apollo-portal"));
        assertEquals(List.of("dev"), profiles.declared("anything"));
    }

    @Test
    void moduleOverridesGlobal() {
        var profiles =
                ActiveProfiles.fromPrompt(
                        "Use spring.profiles.active=a everywhere; m1 uses spring.profiles.active=b.",
                        List.of("m1", "m2"));
        assertEquals(List.of("b"), profiles.declared("m1"));
        assertEquals(List.of("a"), profiles.declared("m2"));
    }

    @Test
    void freeTextIgnored() {
        assertTrue(ActiveProfiles.fromPrompt("the github profile is active", APOLLO).isEmpty());
        assertTrue(ActiveProfiles.fromPrompt(null, APOLLO).isEmpty());
    }

    @Test
    void argument() {
        assertEquals(
                List.of("github", "auth"),
                ActiveProfiles.fromArgument("github, auth").declared("any"));
        assertTrue(ActiveProfiles.fromArgument(" ").isEmpty());
        assertTrue(ActiveProfiles.fromArgument(null).isEmpty());
    }

    @Test
    void groupsExpand() throws Exception {
        var db =
                JavaEvidenceFixture.index(
                        root,
                        Map.of(
                                "src/main/java/p/Fixture.java",
                                "package p; class Fixture {}",
                                "src/main/resources/application.properties",
                                "spring.profiles.group.github=mysql\nspring.profiles.group.mysql=jdbc\n"));
        var expanded =
                TestReads.read(
                        db, scope -> ActiveProfiles.fromArgument("github").expanded(scope, "."));
        assertEquals(List.of("github", "mysql", "jdbc"), expanded);
    }

    @Test
    void groupsExpandInPlace() throws Exception {
        var db =
                JavaEvidenceFixture.index(
                        root,
                        Map.of(
                                "src/main/java/p/Fixture.java", "package p; class Fixture {}",
                                "src/main/resources/application.properties",
                                        "spring.profiles.group.github=mysql\n"));
        var expanded =
                TestReads.read(
                        db,
                        scope -> ActiveProfiles.fromArgument("github,auth").expanded(scope, "."));
        assertEquals(List.of("github", "mysql", "auth"), expanded);
    }

    @Test
    void spacesAndDotsInTheList() {
        assertEquals(
                List.of("github", "auth"),
                ActiveProfiles.fromPrompt("Run with spring.profiles.active=github, auth", APOLLO)
                        .declared("x"));
        assertEquals(
                List.of("dev.local"),
                ActiveProfiles.fromPrompt("Run with spring.profiles.active=dev.local.", APOLLO)
                        .declared("x"));
    }

    @Test
    void aVersionDotDoesNotSplitTheClause() {
        var profiles =
                ActiveProfiles.fromPrompt(
                        "apollo-portal (v3.2. build) uses spring.profiles.active=x", APOLLO);
        assertEquals(List.of("x"), profiles.declared("apollo-portal"));
        assertEquals(List.of(), profiles.declared("apollo-adminservice"));
    }

    @Test
    void includedProfilesAreActive() throws Exception {
        var db =
                JavaEvidenceFixture.index(
                        root,
                        Map.of(
                                "src/main/java/p/Fixture.java", "package p; class Fixture {}",
                                "src/main/resources/application.properties",
                                        "spring.profiles.include=common\n"));
        var expanded =
                TestReads.read(
                        db, scope -> ActiveProfiles.fromArgument("dev").expanded(scope, "."));
        assertTrue(expanded.containsAll(List.of("dev", "common")), expanded.toString());
    }

    @Test
    void anUnreadableGroupIsReported() throws Exception {
        var db =
                JavaEvidenceFixture.index(
                        root,
                        Map.of(
                                "src/main/java/p/Fixture.java",
                                "package p; class Fixture {}",
                                "src/main/resources/application.yml",
                                "spring:\n  profiles:\n    group:\n      github:\n        - mysql\n"));
        var expansion =
                TestReads.read(
                        db, scope -> ActiveProfiles.fromArgument("github").expand(scope, "."));
        assertNotNull(expansion.unsettled(), expansion.toString());
    }
}

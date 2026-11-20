package org.treblereel.mcp.mcp.query;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.jdbi.v3.core.Jdbi;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.treblereel.mcp.mcp.JavaEvidenceFixture;
import org.treblereel.mcp.mcp.TestReads;
import org.treblereel.mcp.mcp.change.ContextQueries;

/** Method line ranges in the outputs agents read source after (MethodLines). */
class MethodLineRangesOutputTest {
    @TempDir Path root;

    private static final String CALLS =
            "package p; class Fixture {\n Fixture(){ super(); }\n int a(){return b();}\n int b(){\n return 1;\n }\n int field;\n}";

    private JsonNode members(Jdbi db) throws Exception {
        JsonNode context =
                TestReads.read(
                        db,
                        scope ->
                                new ContextQueries()
                                        .getContext(scope, List.of("p.Fixture"), true, 10));
        JsonNode members = context.path("contexts").path(0).path("symbol").path("members");
        assertTrue(members.isArray() && !members.isEmpty(), context.toString());
        return members;
    }

    private static JsonNode member(JsonNode members, String name) {
        for (JsonNode member : members)
            if (name.equals(member.path("name").asText())) return member;
        throw new AssertionError(name + " not in " + members);
    }

    @Test
    void membersCarryMethodLineRanges() throws Exception {
        var db = JavaEvidenceFixture.index(root, CALLS);
        JsonNode members = members(db);
        assertEquals("4-6", member(members, "b").path("lines").asText(), members.toString());
        assertEquals("3-3", member(members, "a").path("lines").asText());
        assertEquals("2-2", member(members, "Fixture").path("lines").asText());
        assertFalse(member(members, "field").has("lines"));

        Files.writeString(root.resolve("src/main/java/p/Fixture.java"), CALLS + "\n// edited\n");
        for (JsonNode member : members(db)) assertFalse(member.has("lines"), member.toString());
    }

    private static final String USER =
            "package p; class User {\n int use(Fixture f){\n return f.b();\n }\n}";

    private JsonNode userRow(Jdbi db) throws Exception {
        JsonNode answer =
                TestReads.read(
                        db,
                        scope ->
                                new UsageToolQueries()
                                        .findUsages(scope, "p.Fixture", null, null, 50, 0));
        for (JsonNode row : answer.path("usages"))
            if ("p.User".equals(row.path("class").asText())) return row;
        throw new AssertionError("no p.User row in " + answer);
    }

    @Test
    void usageRowsNameTheirEnclosingMethods() throws Exception {
        var db =
                JavaEvidenceFixture.index(
                        root,
                        Map.of(
                                "src/main/java/p/Fixture.java",
                                CALLS,
                                "src/main/java/p/User.java",
                                USER));
        JsonNode row = userRow(db);
        JsonNode enclosing = row.path("enclosing_methods");
        assertEquals(1, enclosing.size(), row.toString());
        assertEquals("use", enclosing.path(0).path("name").asText());
        assertEquals("2-4", enclosing.path(0).path("lines").asText());
        assertFalse(enclosing.path(0).has("descriptor"), row.toString());
    }

    @Test
    void usageRowsOmitEnclosingMethodsForAStaleFile() throws Exception {
        var db =
                JavaEvidenceFixture.index(
                        root,
                        Map.of(
                                "src/main/java/p/Fixture.java",
                                CALLS,
                                "src/main/java/p/User.java",
                                USER));
        Files.writeString(root.resolve("src/main/java/p/User.java"), USER + "\n// edited\n");
        JsonNode row = userRow(db);
        assertFalse(row.has("enclosing_methods"), row.toString());
    }

    private JsonNode symbol(Jdbi db, String cls) throws Exception {
        JsonNode context =
                TestReads.read(
                        db,
                        scope -> new ContextQueries().getContext(scope, List.of(cls), false, 10));
        return context.path("contexts").path(0).path("symbol");
    }

    @Test
    void aNestedClassContextHasItsLines() throws Exception {
        var db =
                JavaEvidenceFixture.index(
                        root,
                        "package p; class Fixture {\n int run(){return 1;}\n static class In {\n int run(){return 2;}\n }\n}");
        assertEquals(
                "3-5",
                symbol(db, "p.Fixture$In").path("lines").asText(),
                symbol(db, "p.Fixture$In").toString());
        assertFalse(symbol(db, "p.Fixture").has("lines"));
    }

    private JsonNode row(Jdbi db, String caller) throws Exception {
        JsonNode answer =
                TestReads.read(
                        db,
                        scope ->
                                new UsageToolQueries()
                                        .findUsages(scope, "p.Fixture", null, null, 50, 0));
        for (JsonNode row : answer.path("usages"))
            if (caller.equals(row.path("class").asText())) return row;
        throw new AssertionError("no " + caller + " row in " + answer);
    }

    @Test
    void anAnonymousCallerRowNamesTheNamedMethodItIsWrittenIn() throws Exception {
        var db =
                JavaEvidenceFixture.index(
                        root,
                        Map.of(
                                "src/main/java/p/Fixture.java",
                                CALLS,
                                "src/main/java/p/User.java",
                                "package p; class User {\n Runnable make(Fixture f){\n return new Runnable() {\n public void run(){ f.b(); }\n };\n }\n}"));
        JsonNode row = row(db, "p.User$1");
        JsonNode enclosing = row.path("enclosing_methods");
        assertEquals(1, enclosing.size(), row.toString());
        assertEquals("p.User", enclosing.path(0).path("class").asText(), row.toString());
        assertEquals("make", enclosing.path(0).path("name").asText());
        assertEquals("2-6", enclosing.path(0).path("lines").asText());
    }

    @Test
    void aNestedCallerRowHasItsClassLines() throws Exception {
        var db =
                JavaEvidenceFixture.index(
                        root,
                        Map.of(
                                "src/main/java/p/Fixture.java",
                                CALLS,
                                "src/main/java/p/Helper.java",
                                "package p; class Helper {\n static class In {\n int go(Fixture f){\n return f.b();\n }\n }\n}"));
        JsonNode row = row(db, "p.Helper$In");
        assertEquals("2-6", row.path("class_lines").asText(), row.toString());
        assertEquals("go", row.path("enclosing_methods").path(0).path("name").asText());
        assertFalse(row.path("enclosing_methods").path(0).has("class"), row.toString());
    }

    @Test
    void lifecycleEvidenceFromALambdaNamesItsMethod() throws Exception {
        var db =
                JavaEvidenceFixture.index(
                        root,
                        "package p; class Fixture {\n int count;\n void start(){\n Runnable r = () -> count++;\n r.run();\n }\n}");
        JsonNode answer =
                TestReads.read(
                        db, scope -> new StateLifecycleQueries().trace(scope, "p.Fixture", 20));
        JsonNode lambda = null;
        for (String section : List.of("field_writes", "field_reads"))
            for (JsonNode item : answer.path(section))
                if (item.path("method").asText().startsWith("lambda$")) lambda = item;
        assertNotNull(lambda, answer.toString());
        assertEquals(
                "start", lambda.path("enclosing_method").path("name").asText(), lambda.toString());
        assertEquals("3-6", lambda.path("enclosing_method").path("lines").asText());
    }

    @Test
    void anAnonymousCallerOutsideAnyMethodKeepsItsOwnMethodRange() throws Exception {
        var db =
                JavaEvidenceFixture.index(
                        root,
                        Map.of(
                                "src/main/java/p/Fixture.java",
                                CALLS,
                                "src/main/java/p/User.java",
                                "package p; class User {\n static Fixture f = new Fixture();\n static final Runnable R = new Runnable() {\n public void run() {\n f.b();\n }\n };\n}"));
        JsonNode row = row(db, "p.User$1");
        JsonNode enclosing = row.path("enclosing_methods");
        assertEquals(1, enclosing.size(), row.toString());
        assertEquals("run", enclosing.path(0).path("name").asText(), row.toString());
        assertEquals("4-6", enclosing.path(0).path("lines").asText());
        assertFalse(enclosing.path(0).has("class"), row.toString());
    }
}

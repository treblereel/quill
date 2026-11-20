package org.treblereel.mcp.mcp.query;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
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
}

package org.treblereel.mcp.mcp.tools;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Files;
import java.nio.file.Path;
import org.jdbi.v3.core.Jdbi;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.treblereel.mcp.mcp.JavaEvidenceFixture;
import org.treblereel.mcp.mcp.TestReads;
import org.treblereel.mcp.mcp.query.CallHierarchyQueries;

/** Method line ranges on get_call_hierarchy output, after the tool's compaction. */
class CallHierarchyLinesTest {
    @TempDir Path root;

    private static final String CALLS =
            "package p; class Fixture {\n int a(){return b();}\n int b(){\n return 1;\n }\n}";

    private JsonNode outbound(Jdbi db, String method) throws Exception {
        String text =
                TestReads.read(
                                db,
                                reader ->
                                        CallHierarchyCompaction.compactAnswer(
                                                new CallHierarchyQueries()
                                                        .getCallHierarchy(
                                                                reader,
                                                                "p.Fixture",
                                                                method,
                                                                null,
                                                                "outbound",
                                                                false,
                                                                1,
                                                                "all",
                                                                20,
                                                                0)))
                        .toString();
        return new ObjectMapper().readTree(text);
    }

    @Test
    void callHierarchyTargetLocationHasTheMethodRange() throws Exception {
        var db = JavaEvidenceFixture.index(root, CALLS);
        JsonNode answer = outbound(db, "a");
        JsonNode location = answer.path("location");
        assertEquals(2, location.path("line").asInt(), answer.toString());
        assertEquals(2, location.path("end_line").asInt());
        assertEquals("java_syntax", location.path("basis").asText());

        Files.writeString(root.resolve("src/main/java/p/Fixture.java"), CALLS + "\n// edited\n");
        JsonNode stale = outbound(db, "a").path("location");
        assertTrue(stale.path("line").isNull(), stale.toString());
        assertEquals("unknown", stale.path("basis").asText());
    }

    @Test
    void callHierarchyEdgeEndpointsCarryNoLineRanges() throws Exception {
        // Ranges on every edge endpoint cost more output than the reads they saved.
        var db = JavaEvidenceFixture.index(root, CALLS);
        JsonNode answer = outbound(db, "a");
        JsonNode edge = answer.path("calls").path(0);
        assertFalse(edge.path("callee").has("lines"), answer.toString());
        assertFalse(edge.path("caller").has("lines"), answer.toString());
    }

    @Test
    void aLambdaCallerEndpointNamesTheMethodItIsWrittenIn() throws Exception {
        var db =
                JavaEvidenceFixture.index(
                        root,
                        "package p; class Fixture {\n int a(){\n Runnable r = () -> b();\n r.run();\n return 0;\n }\n int b(){ return 1; }\n}");
        String text =
                TestReads.read(
                                db,
                                reader ->
                                        CallHierarchyCompaction.compactAnswer(
                                                new CallHierarchyQueries()
                                                        .getCallHierarchy(
                                                                reader,
                                                                "p.Fixture",
                                                                "b",
                                                                null,
                                                                "inbound",
                                                                false,
                                                                1,
                                                                "all",
                                                                20,
                                                                0)))
                        .toString();
        JsonNode caller = null;
        for (JsonNode edge : new ObjectMapper().readTree(text).path("calls"))
            if (edge.path("caller").path("method").asText().startsWith("lambda$"))
                caller = edge.path("caller");
        assertNotNull(caller, text);
        assertEquals("a", caller.path("enclosing_method").path("name").asText(), text);
        assertEquals("2-6", caller.path("enclosing_method").path("lines").asText(), text);
    }
}

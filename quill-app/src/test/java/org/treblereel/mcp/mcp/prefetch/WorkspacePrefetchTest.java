package org.treblereel.mcp.mcp.prefetch;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import java.util.TreeSet;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.treblereel.mcp.mcp.JavaEvidenceFixture;
import org.treblereel.mcp.workspace.WorkspaceRepositoryStateStore;

/**
 * Real use 2026-11-22/23: casehub, a workspace of 33 projects, never got a prefetch packet at its
 * root. The root hook reads the indexes of the projects that hold the classes a prompt names.
 */
class WorkspacePrefetchTest {
    @TempDir Path root;

    @Test
    void factsComeFromTheProjectsThatHoldTheNamedClasses() throws Exception {
        project("alpha", "package p; class Alpha {int value;}");
        project("beta", "package q; class Beta {int value;}");
        Files.createDirectories(WorkspaceRepositoryStateStore.path(root).getParent());
        Files.writeString(
                WorkspaceRepositoryStateStore.path(root),
                "{\"repositories\":[{\"name\":\"alpha\",\"relativePath\":\"alpha\"},"
                        + "{\"name\":\"beta\",\"relativePath\":\"beta\"}]}");

        JsonNode beta = packet(hook("one", "Explain Beta"));
        assertEquals("ready", beta.path("status").asText(), beta.toString());
        assertEquals(Set.of("beta"), projects(beta), beta.toString());
        assertEquals("quill.prefetch", beta.path("producer").asText());

        JsonNode both = packet(hook("two", "How do Alpha and Beta differ?"));
        assertEquals(Set.of("alpha", "beta"), projects(both), both.toString());

        assertEquals("", hook("three", "fix the failing test"), "no named class, no packet");
    }

    private void project(String name, String source) throws Exception {
        Path dir = Files.createDirectories(root.resolve(name));
        JavaEvidenceFixture.index(dir, source);
        Files.createDirectories(dir.resolve(".quill"));
        Files.copy(dir.resolve("index.db"), dir.resolve(".quill/fixture.db"));
        Files.writeString(dir.resolve(".quill/refs.json"), "{\"@worktree\":\"fixture\"}");
    }

    private static Set<String> projects(JsonNode packet) {
        Set<String> names = new TreeSet<>();
        packet.path("facts").forEach(fact -> names.add(fact.path("project").asText()));
        return names;
    }

    private static JsonNode packet(String output) throws Exception {
        var mapper = new ObjectMapper();
        return mapper.readTree(
                mapper.readTree(output)
                        .path("hookSpecificOutput")
                        .path("additionalContext")
                        .asText());
    }

    private String hook(String session, String prompt) throws Exception {
        var json =
                new ObjectMapper()
                        .createObjectNode()
                        .put("hook_event_name", "UserPromptSubmit")
                        .put("session_id", session)
                        .put("prompt", prompt)
                        .put("cwd", root.toString());
        var input = System.in;
        var output = System.out;
        var bytes = new ByteArrayOutputStream();
        try {
            System.setIn(
                    new ByteArrayInputStream(json.toString().getBytes(StandardCharsets.UTF_8)));
            System.setOut(new PrintStream(bytes, true, StandardCharsets.UTF_8));
            assertEquals(
                    0,
                    new picocli.CommandLine(new org.treblereel.mcp.command.PrefetchCommand())
                            .execute("--workspace", root.toString()));
        } finally {
            System.setIn(input);
            System.setOut(output);
        }
        return bytes.toString(StandardCharsets.UTF_8);
    }
}

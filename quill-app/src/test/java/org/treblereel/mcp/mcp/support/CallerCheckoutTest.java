package org.treblereel.mcp.mcp.support;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.treblereel.mcp.core.Json;

/** A path from a linked worktree is answered from the indexed checkout, and only from there. */
class CallerCheckoutTest {
    private static final String A = "src/main/java/demo/A.java";

    @TempDir Path temp;
    private Path main;

    @BeforeEach
    void repository() throws Exception {
        main = Files.createDirectories(temp.resolve("main")).toRealPath();
        Files.createDirectories(main.resolve(A).getParent());
        Files.writeString(main.resolve(A), "package demo; class A {}\n");
        git(main, "init", "-q");
        git(main, "add", ".");
        git(main, "-c", "user.name=Fixture", "-c", "user.email=fixture@example.test", "commit", "-q", "-m", "first");
    }

    /** change_session(checkout=...) names the checkout holding the edits; mapping it would drop them. */
    @Test
    void theCheckoutArgumentIsNotMapped() throws Exception {
        Path worktree = worktree(temp.resolve("scratch/edits"));
        var call = CallerCheckout.resolve(List.of(main), Map.of("checkout", worktree.toString(), "change", "edit A"));
        assertEquals(worktree.toString(), call.arguments().get("checkout"));
        assertEquals(CallerCheckout.Origin.NONE, call.origin());
    }

    @Test
    void worktreePathMapsToTheIndexedCheckout() throws Exception {
        Path outside = worktree(temp.resolve("scratch/task"));
        Path inside = worktree(main.resolve(".claude/worktrees/task"));
        for (Path worktree : List.of(outside, inside)) {
            var call = CallerCheckout.resolve(List.of(main), Map.of("target", worktree.resolve(A).toString()));
            assertEquals(CallerCheckout.Origin.WORKTREE, call.origin());
            assertEquals(main.resolve(A).toString(), call.arguments().get("target"));
            assertEquals(worktree, call.worktree());
            assertEquals(main, call.served());
        }
    }

    @Test
    void separateCloneIsOutside() throws Exception {
        Path clone = temp.resolve("clone");
        git(temp, "clone", "-q", main.toString(), clone.toString());
        var arguments = Map.<String, Object>of("target", clone.resolve(A).toString());
        var call = CallerCheckout.resolve(List.of(main), arguments);
        assertEquals(CallerCheckout.Origin.OUTSIDE, call.origin());
        assertEquals(arguments, call.arguments());
    }

    @Test
    void forgedPointerIsOutside() throws Exception {
        Path real = worktree(temp.resolve("scratch/real"));
        Path forged = Files.createDirectories(temp.resolve("forged/src/main/java/demo")).resolve("A.java");
        Files.writeString(forged, "package demo; class A { int forged; }\n");
        Files.writeString(temp.resolve("forged/.git"), Files.readString(real.resolve(".git")));
        var call = CallerCheckout.resolve(List.of(main), Map.of("target", forged.toString()));
        assertEquals(CallerCheckout.Origin.OUTSIDE, call.origin());
        assertEquals(forged.toString(), call.arguments().get("target"));
    }

    @Test
    void submoduleIsOutside() throws Exception {
        Path module = Files.createDirectories(temp.resolve("super/sub/src"));
        Files.createDirectories(temp.resolve("super/.git/modules/sub"));
        Files.writeString(temp.resolve("super/sub/.git"), "gitdir: ../.git/modules/sub\n");
        var call = CallerCheckout.resolve(List.of(main), Map.of("target", module.resolve("X.java").toString()));
        assertEquals(CallerCheckout.Origin.OUTSIDE, call.origin());
    }

    @Test
    void mainPathAndClassNameKeepTheirOrigin() {
        assertEquals(CallerCheckout.Origin.MAIN,
                CallerCheckout.resolve(List.of(main), Map.of("target", main.resolve(A).toString())).origin());
        assertEquals(CallerCheckout.Origin.NONE,
                CallerCheckout.resolve(List.of(main), Map.of("target", "demo.A", "limit", 5)).origin());
        assertEquals(CallerCheckout.Origin.NONE, CallerCheckout.resolve(List.of(main), Map.of()).origin());
    }

    @Test
    void listArgumentsAreMapped() throws Exception {
        Path worktree = worktree(temp.resolve("scratch/list"));
        var call = CallerCheckout.resolve(List.of(main),
                Map.of("targets", List.of(worktree.resolve(A).toString(), "demo.B")));
        assertEquals(List.of(main.resolve(A).toString(), "demo.B"), call.arguments().get("targets"));
    }

    @Test
    void aProjectBelowTheRepositoryRootIsMappedIntoTheWorktree() throws Exception {
        Path project = main.resolve("src");
        Path worktree = worktree(temp.resolve("scratch/nested"));
        var call = CallerCheckout.resolve(List.of(project), Map.of("target", worktree.resolve(A).toString()));
        assertEquals(project, call.served());
        assertEquals(worktree.resolve("src"), call.counterpart());
    }

    @Test
    void editedTargetYieldsCallerDiffers() throws Exception {
        Path worktree = worktree(temp.resolve("scratch/edit"));
        Files.writeString(worktree.resolve(A), "package demo; class A { int edited; }\n");
        ObjectNode payload = payload();
        CallerCheckout.annotate(call(worktree), payload, "abc1234");
        var meta = payload.path("_meta");
        assertEquals(main.toString(), meta.path("served_checkout").asText());
        assertEquals(worktree.toString(), meta.path("caller_checkout").asText());
        assertEquals(1, meta.path("caller_differs").path("count").asInt());
        assertEquals(A, meta.path("caller_differs").path("files").get(0).asText());
        assertEquals(
                "Facts describe " + main + " at abc1234; 1 file(s) this response serves differ in " + worktree + ".",
                meta.path("caller_note").asText());
    }

    /**
     * get_context names its files in {@code source}, at times with a line after a colon; an edit in
     * the worktree went unreported (caseflows clone, 2026-11-30).
     */
    @Test
    void anEditedFileNamedAsASourceYieldsCallerDiffers() throws Exception {
        Path worktree = worktree(temp.resolve("scratch/source"));
        Files.writeString(worktree.resolve(A), "package demo; class A { int edited; }\n");
        for (String named : List.of(A, A + ":12")) {
            ObjectNode payload = Json.MAPPER.createObjectNode();
            payload.putArray("contexts")
                    .addObject()
                    .putObject("resolution")
                    .put("source", named);
            payload.putObject("_meta");
            CallerCheckout.annotate(call(worktree), payload, "abc1234");
            JsonNode differs = payload.path("_meta").path("caller_differs");
            assertEquals(1, differs.path("count").asInt(), named + " " + payload);
            assertEquals(A, differs.path("files").get(0).asText());
        }
    }

    @Test
    void uneditedTargetYieldsNoWarning() throws Exception {
        Path worktree = worktree(temp.resolve("scratch/same"));
        ObjectNode payload = payload();
        CallerCheckout.annotate(call(worktree), payload, "abc1234");
        assertEquals(worktree.toString(), payload.path("_meta").path("caller_checkout").asText());
        assertFalse(payload.path("_meta").has("caller_differs"));
        assertFalse(payload.path("_meta").has("caller_note"));
    }

    @Test
    void fileMissingInTheWorktreeDiffers() throws Exception {
        Path worktree = worktree(temp.resolve("scratch/missing"));
        Files.delete(worktree.resolve(A));
        ObjectNode payload = payload();
        CallerCheckout.annotate(call(worktree), payload, null);
        assertEquals(1, payload.path("_meta").path("caller_differs").path("count").asInt());
        assertTrue(payload.path("_meta").path("caller_note").asText().contains("at the indexed commit;"));
    }

    @Test
    void moreThanFiftyFilesIsUnknown() throws Exception {
        Path worktree = worktree(temp.resolve("scratch/many"));
        ObjectNode payload = Json.MAPPER.createObjectNode();
        var items = payload.putArray("items");
        for (int i = 0; i <= CallerCheckout.MAX_FILES; i++) {
            Files.writeString(main.resolve("F" + i + ".txt"), "x");
            items.addObject().put("source_file", "F" + i + ".txt");
        }
        CallerCheckout.annotate(call(worktree), payload, "abc1234");
        assertEquals("unknown", payload.path("_meta").path("caller_differs").path("count").asText());
        assertFalse(payload.path("_meta").has("caller_note"));
    }

    @Test
    void aCallFromTheMainCheckoutIsNotAnnotated() {
        ObjectNode payload = payload();
        CallerCheckout.annotate(
                CallerCheckout.resolve(List.of(main), Map.of("target", main.resolve(A).toString())), payload, "abc");
        assertFalse(payload.path("_meta").has("served_checkout"));
        assertNull(CallerCheckout.resolve(List.of(main), Map.of("target", "demo.A")).worktree());
    }

    private CallerCheckout.Call call(Path worktree) {
        return CallerCheckout.resolve(List.of(main), Map.of("target", worktree.resolve(A).toString()));
    }

    private static ObjectNode payload() {
        ObjectNode payload = Json.MAPPER.createObjectNode();
        payload.putObject("class").put("source_file", A);
        payload.putObject("_meta").put("index_id", "x");
        return payload;
    }

    private Path worktree(Path directory) throws Exception {
        Files.createDirectories(directory.getParent());
        git(main, "worktree", "add", "-q", "--detach", directory.toString());
        return directory.toRealPath();
    }

    private static void git(Path directory, String... arguments) throws Exception {
        var command = new java.util.ArrayList<String>(List.of("git"));
        command.addAll(List.of(arguments));
        Process process = new ProcessBuilder(command).directory(directory.toFile()).redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes());
        assertEquals(0, process.waitFor(), output);
    }
}

package org.treblereel.mcp.mcp.prefetch;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.treblereel.mcp.mcp.JavaEvidenceFixture;

class PrefetchLifecycleTest {
    @TempDir Path root;

    String hook(String event, String session) throws Exception {
        return hook(event, session, "Explain Fixture");
    }

    String hook(String event, String session, String prompt) throws Exception {
        var json =
                new ObjectMapper()
                        .createObjectNode()
                        .put("hook_event_name", event)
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
                            .execute("--project", root.toString()));
        } finally {
            System.setIn(input);
            System.setOut(output);
        }
        return bytes.toString(StandardCharsets.UTF_8);
    }

    @Test
    void sameSessionSuppressesFactsResetAndNewSessionDeliverAgainWithoutMcpInitialization()
            throws Exception {
        var db = JavaEvidenceFixture.index(root, "package p; class Fixture {int value;}");

        Files.createDirectories(root.resolve(".quill"));
        Files.copy(root.resolve("index.db"), root.resolve(".quill/fixture.db"));
        Files.writeString(root.resolve(".quill/refs.json"), "{\"@worktree\":\"fixture\"}");
        assertNotNull(org.treblereel.mcp.index.ProjectIndexStore.findBestAvailableDb(root));
        var mapper = new ObjectMapper();
        var context =
                mapper.readTree(
                        mapper.readTree(hook("UserPromptSubmit", "one"))
                                .path("hookSpecificOutput")
                                .path("additionalContext")
                                .asText());
        assertEquals("quill.prefetch", context.path("producer").asText());
        assertEquals("ready", context.path("status").asText());
        assertFalse(
                context.path("instructions").asText().contains("get_context"),
                "A whole packet points to no rest");
        assertFalse(
                context.path("instructions").asText().contains("do not prove deployed values"),
                "No configuration fact");
        assertFalse(
                context.path("instructions").asText().contains("dependency jars do not add to"),
                "No framework contract");
        assertEquals("", hook("UserPromptSubmit", "one"));
        assertTrue(hook("UserPromptSubmit", "two").contains("additionalContext"));
        assertEquals("", hook("SessionStart", "one"));
        assertTrue(hook("UserPromptSubmit", "one").contains("additionalContext"));
    }

    /**
     * Real use (2026-11-21): `.quill/prefetch` kept only {"_index_id":""} per session, so nothing
     * told whether an agent got a packet. With the debug capture on, each hook run leaves a line.
     */
    @Test
    void eachHookRunIsRecordedWhenTheDebugCaptureIsOn() throws Exception {
        JavaEvidenceFixture.index(root, "package p; class Fixture {int value;}");
        Files.createDirectories(root.resolve(".quill/debug/sessions"));
        Files.copy(root.resolve("index.db"), root.resolve(".quill/fixture.db"));
        Files.writeString(root.resolve(".quill/refs.json"), "{\"@worktree\":\"fixture\"}");
        String prompt = "Explain Fixture please";
        assertTrue(hook("UserPromptSubmit", "one", prompt).contains("additionalContext"));
        assertEquals("", hook("UserPromptSubmit", "one", prompt));
        assertEquals("", hook("SessionStart", "one"));

        var mapper = new ObjectMapper();
        var lines =
                Files.readAllLines(root.resolve(".quill/debug/prefetch.jsonl")).stream()
                        .map(
                                line -> {
                                    try {
                                        return mapper.readTree(line);
                                    } catch (IOException invalid) {
                                        throw new UncheckedIOException(invalid);
                                    }
                                })
                        .toList();
        assertEquals(3, lines.size(), lines.toString());
        var delivered = lines.get(0);
        assertEquals("UserPromptSubmit", delivered.path("event").asText());
        assertEquals("one", delivered.path("session").asText());
        assertEquals("delivered", delivered.path("outcome").asText(), delivered.toString());
        assertEquals("ready", delivered.path("status").asText());
        assertTrue(delivered.path("facts").asInt() >= 1, delivered.toString());
        assertTrue(delivered.path("fact_kinds").isArray(), delivered.toString());
        assertTrue(delivered.path("chars").asInt() > 0);
        assertEquals(prompt.length(), delivered.path("prompt_chars").asInt());
        assertFalse(delivered.toString().contains(prompt), "The prompt text is not recorded");
        assertTrue(delivered.path("duration_ms").isNumber());
        // Real use (caseflows, 2026-11-26): 40 of 53 packets answered words like "of" and "from"
        // read as configuration keys, which only the agents' transcripts showed. What a run
        // matched is recorded, also when the session already has it.
        assertEquals("[\"CLASS:p.Fixture\"]", delivered.path("matched").toString());
        assertTrue(delivered.path("collect_ms").isNumber(), delivered.toString());
        assertFalse(delivered.path("version").asText().isEmpty(), delivered.toString());
        assertFalse(delivered.has("stage"), "A finished run names no stage");
        assertEquals("nothing_new", lines.get(1).path("outcome").asText(), lines.get(1).toString());
        assertEquals("[\"CLASS:p.Fixture\"]", lines.get(1).path("matched").toString());
        assertEquals(
                "session_reset", lines.get(2).path("outcome").asText(), lines.get(2).toString());
    }

    /**
     * Real use (caseflows, 2026-11): the client cancelled 18 hook runs at its 30 second limit and
     * none left a line, since the process died before writing one. A terminated run records the
     * stage it reached, once.
     */
    @Test
    void aRunTheClientTerminatesLeavesOneLineWithTheStageItReached() throws Exception {
        Files.createDirectories(root.resolve(".quill/debug/sessions"));
        var run = org.treblereel.mcp.diagnostics.PrefetchLog.Run.begin(root);
        run.record().put("event", "UserPromptSubmit").put("stage", "collect");

        run.terminated();
        run.finish();

        var lines = Files.readAllLines(root.resolve(".quill/debug/prefetch.jsonl"));
        assertEquals(1, lines.size(), lines.toString());
        var line = new ObjectMapper().readTree(lines.get(0));
        assertEquals("terminated", line.path("outcome").asText());
        assertEquals("collect", line.path("stage").asText());
    }

    @Test
    void withoutTheDebugCaptureNothingIsRecorded() throws Exception {
        JavaEvidenceFixture.index(root, "package p; class Fixture {int value;}");
        Files.createDirectories(root.resolve(".quill"));
        Files.copy(root.resolve("index.db"), root.resolve(".quill/fixture.db"));
        Files.writeString(root.resolve(".quill/refs.json"), "{\"@worktree\":\"fixture\"}");
        hook("UserPromptSubmit", "one");
        assertFalse(Files.exists(root.resolve(".quill/debug/prefetch.jsonl")));
    }

    /**
     * Real use (2026-11-22): after a Quill upgrade every prompt hit the previous schema's index and
     * was recorded as an error until the server rebuilt it. That is the expected state after any
     * upgrade, so it is a skip with its reason, like no_index.
     */
    @Test
    void anIndexOfAnotherSchemaIsSkippedNotAnError() throws Exception {
        JavaEvidenceFixture.index(root, "package p; class Fixture {int value;}");
        Files.createDirectories(root.resolve(".quill/debug/sessions"));
        Files.copy(root.resolve("index.db"), root.resolve(".quill/fixture.db"));
        Files.writeString(root.resolve(".quill/refs.json"), "{\"@worktree\":\"fixture\"}");
        try (var connection =
                        java.sql.DriverManager.getConnection(
                                "jdbc:sqlite:" + root.resolve(".quill/fixture.db"));
                var statement = connection.createStatement()) {
            statement.execute(
                    "PRAGMA user_version = " + (org.treblereel.mcp.db.IndexSchema.VERSION - 1));
        }

        assertEquals("", hook("UserPromptSubmit", "one", "Explain Fixture please"));

        var line =
                new ObjectMapper()
                        .readTree(
                                Files.readAllLines(root.resolve(".quill/debug/prefetch.jsonl"))
                                        .getLast());
        assertEquals("index_outdated", line.path("outcome").asText(), line.toString());
    }

    /**
     * Real use (2026-11-21): every caseflows prompt got a bare {"status":"index_stale"} while its
     * index lagged the commits after it, which is most of the time during active work. A target
     * whose own source is unchanged is still described, with the files its relations may miss.
     */
    @Test
    void aStaleIndexStillDescribesUnchangedTargetsAndNamesTheChangedFiles() throws Exception {
        var db = JavaEvidenceFixture.index(root, "package p; class Fixture {int value;}");
        try (var git = org.eclipse.jgit.api.Git.init().setDirectory(root.toFile()).call()) {
            git.add().addFilepattern("src").call();
            var indexed = git.commit().setMessage("indexed").setSign(false).call();
            db.useHandle(
                    handle -> {
                        handle.execute(
                                "DELETE FROM metadata WHERE key IN ('last_commit', 'project_root')");
                        handle.execute(
                                "INSERT INTO metadata(key, value) VALUES ('last_commit', ?), ('project_root', ?)",
                                indexed.getName(),
                                root.toString());
                    });
            Files.writeString(
                    root.resolve("src/main/java/p/Other.java"),
                    "package p; class Other extends Fixture {}");
            git.add().addFilepattern("src").call();
            git.commit().setMessage("after indexing").setSign(false).call();
        }
        Files.createDirectories(root.resolve(".quill"));
        Files.copy(root.resolve("index.db"), root.resolve(".quill/fixture.db"));
        Files.writeString(root.resolve(".quill/refs.json"), "{\"@worktree\":\"fixture\"}");

        var mapper = new ObjectMapper();
        var output = hook("UserPromptSubmit", "stale", "Explain Fixture");
        var data =
                mapper.readTree(
                        mapper.readTree(output)
                                .path("hookSpecificOutput")
                                .path("additionalContext")
                                .asText());
        assertEquals("stale", data.path("status").asText(), data.toString());
        assertFalse(data.path("facts").isEmpty(), data.toString());
        assertTrue(
                data.path("stale_scope")
                        .path("reasons")
                        .toString()
                        .contains("commit_changed_after_index"),
                data.toString());
        assertTrue(
                data.path("stale_scope")
                        .path("changed_files")
                        .toString()
                        .contains("src/main/java/p/Other.java"),
                data.toString());
        assertTrue(data.path("instructions").asText().contains("changed"), data.toString());

        // No target: a bare stale status helps nobody. The session is told once that commits
        // here were not compiled, and nothing after that.
        String untargeted = hook("UserPromptSubmit", "stale-nothing", "What does this project do?");
        assertTrue(untargeted.contains("unbuilt_changes"), untargeted);
        assertFalse(untargeted.contains("stale_scope"), untargeted);
        assertEquals("", hook("UserPromptSubmit", "stale-nothing", "And what else?"));
    }

    @Test
    void oversizedFactIsNeverMarkedDeliveredOrSilentlySuppressed() throws Exception {
        var db = JavaEvidenceFixture.index(root, "package p; class Fixture {}");
        db.useHandle(
                h ->
                        h.execute(
                                "UPDATE classes SET class_name=? WHERE class_name='p.Fixture'",
                                "p." + "x".repeat(12000) + ".Fixture"));

        Files.createDirectories(root.resolve(".quill"));
        Files.copy(root.resolve("index.db"), root.resolve(".quill/fixture.db"));
        Files.writeString(root.resolve(".quill/refs.json"), "{\"@worktree\":\"fixture\"}");
        var mapper = new ObjectMapper();
        for (int i = 0; i < 2; i++) {
            var data =
                    mapper.readTree(
                            mapper.readTree(hook("UserPromptSubmit", "oversized"))
                                    .path("hookSpecificOutput")
                                    .path("additionalContext")
                                    .asText());
            assertEquals("partial", data.path("status").asText(), data.toString());
            assertTrue(data.path("facts").isEmpty());
            assertEquals(
                    "prefetch_context_limit",
                    data.path("unavailable").get(0).path("status").asText());
            assertTrue(
                    data.path("instructions").asText().contains("completed Quill reads"),
                    data.toString());
            assertTrue(
                    data.path("instructions").asText().length() < 300,
                    "Every packet carries this text");
            assertTrue(
                    data.toString().getBytes(StandardCharsets.UTF_8).length
                            <= org.treblereel.mcp.mcp.prefetch.PrefetchContext.CONTEXT_LIMIT_BYTES);
            try (var files = Files.list(root.resolve(".quill/prefetch"))) {
                var state =
                        mapper.readTree(
                                files.filter(p -> p.toString().endsWith(".json"))
                                        .findFirst()
                                        .orElseThrow()
                                        .toFile());
                assertTrue(state.isEmpty(), state.toString());
            }
        }
    }

    /**
     * Apollo AQ-050 (Claude): the operation packet lost only its descriptor to the budget, and the
     * reset that followed dropped the anchor; the next untargeted step got the project overview
     * (4.3 KB, nothing about the operation) and the later steps nothing.
     */
    @Test
    void aTruncatedOperationPacketKeepsItsAnchorAndGetsNoProjectOverviewNext() throws Exception {
        // A handler body near the source limit plus its calls to long-named methods overflow the
        // budget.
        StringBuilder methods = new StringBuilder(), body = new StringBuilder();
        String longName = "aVeryLongMethodNameThatTakesRoomInThePacketAndInTheBody".repeat(2);
        for (int i = 0; i < 30; i++) {
            methods.append("static void ").append(longName).append(i).append("(){} ");
            body.append("K.").append(longName).append(i).append("(); ");
        }
        var db =
                JavaEvidenceFixture.index(
                        root,
                        "package p; class K {"
                                + methods
                                + "} class Fixture {int fetch(){"
                                + body
                                + "return 1;}}");
        EndpointPrefetchTest.routes(db, "GET");
        Files.createDirectories(root.resolve(".quill"));
        Files.copy(root.resolve("index.db"), root.resolve(".quill/fixture.db"));
        Files.writeString(root.resolve(".quill/refs.json"), "{\"@worktree\":\"fixture\"}");
        var first = hook("UserPromptSubmit", "long", "GET /warehouse/items/{key}");
        assertTrue(first.contains("context_truncated"), first);
        var next = hook("UserPromptSubmit", "long", "What configuration does it use?");
        assertFalse(next.contains("\\\"kind\\\":\\\"project\\\""), next);
        assertEquals("", next, "the operation packet was delivered once; the step repeats nothing");
        var mapper = new ObjectMapper();
        try (var files = Files.list(root.resolve(".quill/prefetch"))) {
            var state =
                    mapper.readTree(
                            files.filter(p -> p.toString().endsWith(".json"))
                                    .findFirst()
                                    .orElseThrow()
                                    .toFile());
            assertEquals(
                    "GET /warehouse/items/{key}",
                    state.path("_endpoint").asText(),
                    state.toString());
        }
        // Not acknowledged, the packet comes again when the prompt names the route again.
        assertTrue(
                hook("UserPromptSubmit", "long", "GET /warehouse/items/{key}")
                        .contains("endpoint_anchor"));
    }

    @Test
    void operationAnchorSurvivesFollowUpsButNotResetOrAnExplicitUnknownRoute() throws Exception {
        var db =
                JavaEvidenceFixture.index(
                        root, "package p; class Fixture {int fetch(){return 1;}}");
        EndpointPrefetchTest.routes(db, "GET");
        Files.createDirectories(root.resolve(".quill"));
        Files.copy(root.resolve("index.db"), root.resolve(".quill/fixture.db"));
        Files.writeString(root.resolve(".quill/refs.json"), "{\"@worktree\":\"fixture\"}");
        assertTrue(
                hook("UserPromptSubmit", "route", "GET /warehouse/items/{key}")
                        .contains("endpoint_anchor"));
        assertEquals("", hook("UserPromptSubmit", "route", "What configuration does it use?"));
        var mapper = new ObjectMapper();
        try (var files = Files.list(root.resolve(".quill/prefetch"))) {
            var state =
                    mapper.readTree(
                            files.filter(p -> p.toString().endsWith(".json"))
                                    .findFirst()
                                    .orElseThrow()
                                    .toFile());
            assertEquals("GET /warehouse/items/{key}", state.path("_endpoint").asText());
        }
        var missing = hook("UserPromptSubmit", "route", "GET /missing");
        assertTrue(missing.contains("endpoint_not_found"));
        assertFalse(missing.contains("completed Quill reads"));
        assertEquals("", hook("UserPromptSubmit", "route", "What configuration does it use?"));
        assertEquals("", hook("SessionStart", "route"));
        // A reset drops the anchor; the new session's first untargeted prompt only gets the project
        // shape.
        var restarted = hook("UserPromptSubmit", "route", "Continue");
        assertFalse(restarted.contains("endpoint_anchor"));
        assertTrue(restarted.contains("\\\"kind\\\":\\\"project\\\""), restarted);
        assertEquals("", hook("UserPromptSubmit", "route", "Continue"));
    }

    /**
     * Real use (caseflows, 2026-11-22..26): 26 of 53 packets were "stale", since an active
     * project's index always lags some commit, and the instructions tell the agent to re-read what
     * a stale packet says. A change that neither names a packet's target nor is named in its facts
     * leaves them as indexed: the packet stays ready and says what it compared. A build file can
     * change any of them.
     */
    @Test
    void changesThatDoNotTouchThePacketsFactsLeaveItReady() throws Exception {
        var db = JavaEvidenceFixture.index(root, "package p; class Fixture {int value;}");
        var mapper = new ObjectMapper();
        try (var git = org.eclipse.jgit.api.Git.init().setDirectory(root.toFile()).call()) {
            git.add().addFilepattern("src").call();
            var indexed = git.commit().setMessage("indexed").setSign(false).call();
            db.useHandle(
                    handle -> {
                        handle.execute(
                                "DELETE FROM metadata WHERE key IN ('last_commit', 'project_root')");
                        handle.execute(
                                "INSERT INTO metadata(key, value) VALUES ('last_commit', ?), ('project_root', ?)",
                                indexed.getName(),
                                root.toString());
                    });
            Files.writeString(
                    root.resolve("src/main/java/p/Unrelated.java"),
                    "package p; class Unrelated {}");
            git.add().addFilepattern("src").call();
            git.commit().setMessage("after indexing").setSign(false).call();
            Files.createDirectories(root.resolve(".quill"));
            Files.copy(root.resolve("index.db"), root.resolve(".quill/fixture.db"));
            Files.writeString(root.resolve(".quill/refs.json"), "{\"@worktree\":\"fixture\"}");

            var data =
                    mapper.readTree(
                            mapper.readTree(hook("UserPromptSubmit", "ready", "Explain Fixture"))
                                    .path("hookSpecificOutput")
                                    .path("additionalContext")
                                    .asText());
            assertEquals("ready", data.path("status").asText(), data.toString());
            assertFalse(data.has("stale_scope"), data.toString());
            assertEquals(
                    1, data.path("changes_since_index").path("files").asInt(), data.toString());
            assertFalse(data.path("instructions").asText().contains("changed"), data.toString());

            Files.writeString(root.resolve("pom.xml"), "<project/>");
            git.add().addFilepattern("pom.xml").call();
            git.commit().setMessage("build file").setSign(false).call();
            var rebuilt =
                    mapper.readTree(
                            mapper.readTree(hook("UserPromptSubmit", "build", "Explain Fixture"))
                                    .path("hookSpecificOutput")
                                    .path("additionalContext")
                                    .asText());
            assertEquals("stale", rebuilt.path("status").asText(), rebuilt.toString());
        }
    }

    /**
     * caseflows (2026-11-27): an agent built its work in a worktree and merged it, so the main
     * checkout held commits nobody had compiled there, and the index stayed six commits behind for
     * hours. A session is told once which modules hold such commits and the command that compiles
     * them, and again when another merge changes them.
     */
    @Test
    void commitsNotCompiledHereAreToldOncePerMerge() throws Exception {
        Files.writeString(
                root.resolve("pom.xml"),
                "<project><modelVersion>4.0.0</modelVersion><groupId>g</groupId><artifactId>app</artifactId><version>1</version></project>");
        var db = JavaEvidenceFixture.index(root, "package p; class Fixture {int value;}");
        var mapper = new ObjectMapper();
        try (var git = org.eclipse.jgit.api.Git.init().setDirectory(root.toFile()).call()) {
            git.add().addFilepattern("src").addFilepattern("pom.xml").call();
            var indexed = git.commit().setMessage("indexed").setSign(false).call();
            db.useHandle(
                    handle -> {
                        handle.execute(
                                "DELETE FROM metadata WHERE key IN ('last_commit', 'project_root')");
                        handle.execute(
                                "INSERT INTO metadata(key, value) VALUES ('last_commit', ?), ('project_root', ?)",
                                indexed.getName(),
                                root.toString());
                    });
            Files.createDirectories(root.resolve(".quill"));
            Files.copy(root.resolve("index.db"), root.resolve(".quill/fixture.db"));
            Files.writeString(root.resolve(".quill/refs.json"), "{\"@worktree\":\"fixture\"}");

            assertFalse(
                    hook("UserPromptSubmit", "merge", "Explain Fixture").contains("unbuilt_changes"),
                    "nothing was committed since the index");

            Files.writeString(
                    root.resolve("src/main/java/p/Merged.java"), "package p; class Merged {}");
            git.add().addFilepattern("src").call();
            git.commit().setMessage("merged from a worktree").setSign(false).call();
            JsonNode first = unbuilt(mapper, hook("UserPromptSubmit", "merge", "ok"));
            assertEquals(1, first.path("files").asInt(), first.toString());
            assertEquals("[\".\"]", first.path("modules").toString(), first.toString());
            assertTrue(first.path("compile").asText().contains("test-compile"), first.toString());

            assertFalse(
                    hook("UserPromptSubmit", "merge", "go on").contains("unbuilt_changes"),
                    "told once");

            Files.writeString(
                    root.resolve("src/main/java/p/Another.java"), "package p; class Another {}");
            git.add().addFilepattern("src").call();
            git.commit().setMessage("another merge").setSign(false).call();
            assertEquals(
                    2, unbuilt(mapper, hook("UserPromptSubmit", "merge", "next")).path("files").asInt());
        }
    }

    private static JsonNode unbuilt(ObjectMapper mapper, String output) throws Exception {
        for (JsonNode fact :
                mapper.readTree(
                                mapper.readTree(output)
                                        .path("hookSpecificOutput")
                                        .path("additionalContext")
                                        .asText())
                        .path("facts"))
            if (fact.path("kind").asText().equals("unbuilt_changes")) return fact;
        throw new AssertionError("no unbuilt_changes fact in " + output);
    }

    /**
     * Real use (caseflows, 2026-11-22..26): prompts like "barrier и quorum timeout" or a project
     * named caseflows got configuration packets for the keys "timeout" and "caseflows". A key of
     * one segment is a common word; a prompt names it as a key only by quoting it.
     */
    @Test
    void aOneSegmentKeyAnswersOnlyWhenThePromptQuotesIt() throws Exception {
        var db = JavaEvidenceFixture.index(root, "package p; class Fixture {int value;}");
        db.useHandle(
                handle ->
                        handle.execute(
                                "INSERT INTO configuration_definitions(key, kind, file, line, module, source_set, evidence) VALUES "
                                        + "('timeout', 'property', 'src/main/resources/application.properties', 1, '.', 'main', '{}'),"
                                        + "('orders.timeout', 'property', 'src/main/resources/application.properties', 2, '.', 'main', '{}')"));
        Files.createDirectories(root.resolve(".quill"));
        Files.copy(root.resolve("index.db"), root.resolve(".quill/fixture.db"));
        Files.writeString(root.resolve(".quill/refs.json"), "{\"@worktree\":\"fixture\"}");

        // A session's first prompt still gets the project's shape; no configuration fact.
        assertFalse(
                hook("UserPromptSubmit", "word", "barrier and quorum timeout")
                        .contains("find_configuration_references"));
        assertTrue(
                hook("UserPromptSubmit", "quoted", "where is `timeout` set?")
                        .contains("find_configuration_references"));
        assertTrue(
                hook("UserPromptSubmit", "dotted", "where is orders.timeout set?")
                        .contains("find_configuration_references"));
    }

    /** casehub (2026-11): a prompt that is a failed Maven log gets what failed, through the hook. */
    @Test
    void aPromptNamingAFailedMavenLogGetsItsFailure() throws Exception {
        JavaEvidenceFixture.index(root, "package p; class Fixture {int value;}");
        Files.createDirectories(root.resolve(".quill"));
        Files.copy(root.resolve("index.db"), root.resolve(".quill/fixture.db"));
        Files.writeString(root.resolve(".quill/refs.json"), "{\"@worktree\":\"fixture\"}");
        Path log = Files.createDirectories(root.resolve("build-reports")).resolve("21-maven-core.log");
        Files.writeString(
                log,
                "[INFO] Scanning for projects...\n[INFO] BUILD FAILURE\n"
                        + "[ERROR] Failed to execute goal org.apache.maven.plugins:maven-surefire-plugin:3.5.2:test (default-test) on project core: There are test failures.\n");

        String output = hook("UserPromptSubmit", "log", "[21/46] maven-core   FAILED: " + log);

        assertTrue(output.contains("build_log") && output.contains("test_failure"), output);
    }
}

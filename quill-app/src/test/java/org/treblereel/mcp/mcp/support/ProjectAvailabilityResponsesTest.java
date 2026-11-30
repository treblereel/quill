package org.treblereel.mcp.mcp.support;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.eclipse.jgit.api.Git;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.treblereel.mcp.mcp.project.BuildEventConsumer;
import org.treblereel.mcp.mcp.project.ProjectRegistry;
import org.treblereel.mcp.mcp.server.McpToolCatalog;
import org.treblereel.mcp.mcp.tools.QuillTools;
import org.treblereel.mcp.workspace.SingleProjectScope;

class ProjectAvailabilityResponsesTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    @TempDir Path root;

    @Test
    void aSummaryKeepsUnavailableProjectsAlreadyCompactedToLines() throws Exception {
        var root =
                (com.fasterxml.jackson.databind.node.ObjectNode)
                        JSON.readTree(
                                """
                                {"projects":[{"project":"alpha","data":{"total":1}}],
                                 "unavailable_projects":[{"project":"beta","status":"build_required","reason":"classes_missing"}]}
                                """);
        ProjectAvailabilityResponses.compactUnrelatedWarnings(root);

        ToolResponseSupport.queryEvidence(root, "search_classes", Map.of(), false, 0);

        assertEquals("beta: classes_missing", root.path("unavailable_projects").path(0).asText());
    }

    @Test
    void missingClassesRecommendOnlyTheModuleThatNeedsCompilation() throws Exception {
        mavenModules();
        try (var registry = registry()) {
            var result =
                    JSON.readTree(ProjectAvailabilityResponses.error(registry.resolve().issues()));
            assertEquals("classes_missing", result.path("reason").asText());
            assertEquals("build", result.path("action").asText());
            assertFalse(result.path("automatic_retry").asBoolean());
            assertFalse(result.has("retry_after_ms"));
            assertEquals(
                    List.of("service"),
                    JSON.convertValue(result.path("stale_modules"), List.class));
            assertCommand(
                    result,
                    List.of(
                            root.resolve("mvnw").toString(),
                            "-pl",
                            "service",
                            "-am",
                            "test-compile"));
        }
    }

    @Test
    void buildStatusIsCompactWithoutAnIndexAndItsDetailsRequestIsExecutable() throws Exception {
        mavenModules();
        try (var registry = registry()) {
            var tools = new QuillTools(registry);
            var summary =
                    tools.get_build_status(
                            Optional.empty(),
                            Optional.empty(),
                            Optional.empty(),
                            Optional.empty(),
                            Optional.empty(),
                            Optional.empty());
            assertEquals("classes_missing", summary.path("reason").asText());
            assertEquals("summary", summary.path("detail").asText());
            assertEquals(1, summary.path("stale_modules_count").asInt());
            assertFalse(summary.has("verification_plan"));
            assertFalse(summary.has("diagnostics"));
            var method =
                    QuillTools.class.getMethod(
                            "get_build_status",
                            Optional.class,
                            Optional.class,
                            Optional.class,
                            Optional.class,
                            Optional.class,
                            Optional.class);
            Map<String, Object> args =
                    JSON.convertValue(summary.at("/details_request/arguments"), Map.class);
            var full = JSON.readTree(McpToolCatalog.invokeMethod(tools, method, args).text());
            assertEquals("full", full.path("detail").asText());
            assertEquals("classes_missing", full.path("reason").asText());
            assertEquals("service", full.path("stale_modules").get(0).asText());
            assertCommand(
                    full,
                    List.of(
                            root.resolve("mvnw").toString(),
                            "-pl",
                            "service",
                            "-am",
                            "test-compile"));
        }
    }

    @Test
    void gradleBuildGuidanceUsesTheProjectRunnerAndTestClassesTask() throws Exception {
        Files.writeString(root.resolve("settings.gradle"), "rootProject.name='app'\n");
        Files.writeString(root.resolve("build.gradle"), "plugins { id 'java' }\n");
        Path source = root.resolve("src/main/java/Example.java");
        Files.createDirectories(source.getParent());
        Files.writeString(source, "class Example {}");
        Path wrapper = root.resolve("gradlew");
        Files.writeString(wrapper, "#!/bin/sh\nexit 0\n");
        assertTrue(wrapper.toFile().setExecutable(true));
        try (var registry = registry()) {
            var result =
                    JSON.readTree(ProjectAvailabilityResponses.error(registry.resolve().issues()));
            assertEquals("classes_missing", result.path("reason").asText());
            assertEquals("gradle", result.path("build_system").asText());
            assertCommand(result, List.of(wrapper.toString(), "testClasses"));
        }
    }

    @Test
    void failedBuildDiagnosticsAreAvailableWithoutAnIndex() throws Exception {
        mavenModules();
        Files.createDirectories(root.resolve("service/target/classes"));
        assertEquals(
                0,
                javax.tools.ToolProvider.getSystemJavaCompiler()
                        .run(
                                null,
                                null,
                                null,
                                "-d",
                                root.resolve("service/target/classes").toString(),
                                root.resolve("service/src/main/java/Example.java").toString()));
        Files.createDirectories(root.resolve(".quill"));
        Files.writeString(
                root.resolve(".quill/build-state.json"),
                """
                {"successful":false,"buildTool":"maven","finishedAt":123,
                 "diagnostics":[],"failureMessages":["Compilation failed"]}
                """);
        try (var registry = registry()) {
            var result =
                    JSON.readTree(ProjectAvailabilityResponses.error(registry.resolve().issues()));
            assertEquals("build_required", result.path("status").asText());
            assertEquals("build_required", result.path("error").asText());
            assertEquals("build_failed", result.path("reason").asText());
            assertEquals("last_build_failed", result.path("build_reason").asText());
            assertEquals("fix_build", result.path("action").asText());
            assertFalse(result.path("automatic_retry").asBoolean());
            assertEquals("failed", result.path("diagnostics").path("build_status").asText());
            var tools = new QuillTools(registry);
            var diagnostics =
                    tools.get_build_problems(
                            Optional.empty(),
                            Optional.empty(),
                            Optional.empty(),
                            Optional.empty(),
                            Optional.empty());
            assertEquals("failed", diagnostics.path("build_status").asText());
            assertTrue(diagnostics.path("total").asInt() > 0);
            var fileProblems =
                    tools.get_file_problems(
                            List.of("service/src/main/java/Example.java"),
                            Optional.empty(),
                            Optional.empty(),
                            Optional.empty(),
                            Optional.empty());
            assertEquals("failed", fileProblems.path("build_status").asText());
        }
    }

    @Test
    void diagnosticsDoNotWaitForAQueuedRefresh() throws Exception {
        mavenModules();
        var jobs = new java.util.ArrayDeque<Runnable>();
        var scope = new SingleProjectScope();
        scope.register(root);
        try (var registry = new ProjectRegistry(scope, new BuildEventConsumer(jobs::add))) {
            Path events = Files.createDirectories(root.resolve(".quill/build-events"));
            Files.writeString(
                    events.resolve("result.json"), event(false, System.currentTimeMillis()));
            assertEquals("refresh_pending", registry.resolve().issues().getFirst().code());
            var tools = new QuillTools(registry);
            var response =
                    tools.get_build_problems(
                            Optional.empty(),
                            Optional.empty(),
                            Optional.empty(),
                            Optional.empty(),
                            Optional.empty());
            assertEquals("unknown", response.path("build_status").asText());
            assertFalse(response.has("error"));
            var status =
                    tools.get_build_status(
                            Optional.empty(),
                            Optional.empty(),
                            Optional.empty(),
                            Optional.empty(),
                            Optional.empty(),
                            Optional.empty());
            assertEquals("refresh_pending", status.path("status").asText());
            assertEquals("build_events_queued", status.path("reason").asText());
            assertEquals(
                    "unknown", status.path("diagnostics_summary").path("build_status").asText());
            assertEquals(1, jobs.size());
        }
    }

    @Test
    void editsAfterBuildExplainWhyAnotherBuildIsNeededIncludingTestSources() throws Exception {
        mavenModules();
        try (var git = Git.init().setDirectory(root.toFile()).call()) {
            git.add().addFilepattern(".").call();
            git.commit()
                    .setSign(false)
                    .setMessage("fixture")
                    .setAuthor("Test", "test@example.com")
                    .call();
            long finished = System.currentTimeMillis() - 2000;
            Path test = root.resolve("service/src/test/java/ExampleTest.java");
            Files.createDirectories(test.getParent());
            Files.writeString(test, "class ExampleTest {}");
            Path events = Files.createDirectories(root.resolve(".quill/build-events"));
            Files.writeString(events.resolve("result.json"), event(true, finished));
            assertNull(new BuildEventConsumer().consume(root));
            assertFalse(Files.exists(events));
            try (var registry = registry()) {
                var result =
                        JSON.readTree(
                                ProjectAvailabilityResponses.error(registry.resolve().issues()));
                assertEquals("inputs_changed_after_build", result.path("reason").asText());
                assertEquals("build", result.path("action").asText());
                assertTrue(result.path("message").asText().contains("ExampleTest.java"));
                assertCommand(
                        result,
                        List.of(
                                root.resolve("mvnw").toString(),
                                "-pl",
                                "service",
                                "-am",
                                "test-compile"));
            }
        }
    }

    @Test
    void diagnosticsSupportMultipleProjectsAndRejectUnknownSelectors() throws Exception {
        Path first = Files.createDirectories(root.resolve("first"));
        Path second = Files.createDirectories(root.resolve("second"));
        Files.writeString(first.resolve("pom.xml"), "<project/>");
        Files.writeString(second.resolve("pom.xml"), "<project/>");
        try (var registry = new ProjectRegistry()) {
            registry.register(first);
            registry.register(second);
            var tools = new QuillTools(registry);
            var result =
                    tools.get_build_problems(
                            Optional.empty(),
                            Optional.empty(),
                            Optional.empty(),
                            Optional.empty(),
                            Optional.empty());
            assertEquals(2, result.path("projects").size());
            assertEquals(
                    "unknown",
                    result.path("projects").get(0).path("data").path("build_status").asText());
            var filtered =
                    tools.get_build_problems(
                            Optional.empty(),
                            Optional.empty(),
                            Optional.empty(),
                            Optional.empty(),
                            Optional.of("second"));
            assertEquals("unknown", filtered.path("build_status").asText());
            var unknown =
                    tools.get_build_problems(
                            Optional.empty(),
                            Optional.empty(),
                            Optional.empty(),
                            Optional.empty(),
                            Optional.of("absent"));
            assertTrue(unknown.path("error").asText().contains("not found"));
        }
    }

    @Test
    void refreshFailureNeverSuggestsWaitingWithoutAScheduledRetry() throws Exception {
        var issue =
                new ProjectRegistry.ProjectIssue(
                        "app",
                        root,
                        "index_refresh_failed",
                        "maven",
                        "Disk full",
                        "Inspect the refresh failure",
                        false);
        var result = JSON.readTree(ProjectAvailabilityResponses.error(issue));
        assertEquals("index_refresh_failed", result.path("reason").asText());
        assertEquals("inspect_error", result.path("action").asText());
        assertFalse(result.path("automatic_retry").asBoolean());
        assertFalse(result.has("retry_after_ms"));
        var workspace = JSON.createObjectNode();
        ProjectAvailabilityResponses.append(workspace, List.of(issue));
        assertEquals(
                result.path("reason"),
                workspace.path("unavailable_projects").get(0).path("reason"));
    }

    /**
     * caseflows (2026-11-27): every answer carried a build_required warning for 172 stale modules,
     * about classes no change touched as well, and agents read it as "Quill is not ready". An
     * answer the changes do not bear on does not carry the stale-classes warning; a failed build
     * is still told.
     */
    @Test
    void anAnswerTheChangesDoNotBearOnCarriesNoStaleClassesWarning() {
        var stale = buildRequired("classes_stale", ProjectRegistry.ReadinessReason.CLASSES_STALE);
        var failed = buildRequired("last_build_failed", ProjectRegistry.ReadinessReason.BUILD_FAILED);

        var unrelated = JSON.createObjectNode();
        unrelated.putObject("_meta").put("stale_scope", "unrelated_changes");
        ProjectAvailabilityResponses.append(unrelated, "project_warnings", List.of(stale));
        assertFalse(unrelated.has("project_warnings"), unrelated.toString());

        var related = JSON.createObjectNode();
        related.putObject("_meta").put("stale_scope", "repository");
        ProjectAvailabilityResponses.append(related, "project_warnings", List.of(stale));
        assertEquals(1, related.path("project_warnings").size());

        var broken = JSON.createObjectNode();
        broken.putObject("_meta").put("stale_scope", "unrelated_changes");
        ProjectAvailabilityResponses.append(broken, "project_warnings", List.of(stale, failed));
        assertEquals(1, broken.path("project_warnings").size(), broken.toString());
        assertEquals(
                "last_build_failed",
                broken.path("project_warnings").get(0).path("build_reason").asText());
    }

    /**
     * The stale-classes warning of an answer that names its changed modules points at them and at
     * the answer's command, instead of every module whose file times look stale.
     */
    @Test
    void theStaleClassesWarningNamesTheAnswersChangedModulesAndCommand() {
        var stale = buildRequired("classes_stale", ProjectRegistry.ReadinessReason.CLASSES_STALE);
        var answer = JSON.createObjectNode();
        var changes = answer.putObject("_meta").putObject("changes_since_index");
        changes.putArray("modules").add("eidos/api").add("eidos/agent-task");
        changes.put("compile", "mvn -pl eidos/api,eidos/agent-task -am test-compile");

        ProjectAvailabilityResponses.append(answer, "project_warnings", List.of(stale));

        var warning = answer.path("project_warnings").get(0);
        assertEquals(
                "[\"eidos/api\",\"eidos/agent-task\"]",
                warning.path("stale_modules").toString(),
                warning.toString());
        assertEquals(
                "Run the command in _meta.changes_since_index.compile, then retry the same query",
                warning.path("recommended_action").asText());
    }

    private ProjectRegistry.ProjectIssue buildRequired(
            String buildReason, ProjectRegistry.ReadinessReason reason) {
        return new ProjectRegistry.ProjectIssue(
                "app",
                root,
                "build_required",
                "maven",
                "Compiled main classes are older than project build inputs",
                "Run the quick_compile command",
                false,
                buildReason,
                List.of("service"),
                reason,
                null,
                null,
                null,
                true,
                null,
                null);
    }

    /**
     * V26 CQ-049: a verify_change warning restated the answer's own verification plan and
     * diagnostics, 1.6 KB.
     */
    @Test
    void aWarningDoesNotRestateThePlanAndDiagnosticsTheAnswerStates() throws Exception {
        var plan = JSON.createObjectNode().put("build_system", "maven");
        plan.putArray("commands").addObject().put("scope", "quick_compile");
        var diagnostics = JSON.createObjectNode().put("build_status", "failed").put("total", 3);
        var issue =
                new ProjectRegistry.ProjectIssue(
                        "app",
                        root,
                        "build_required",
                        "maven",
                        "Build failed",
                        "Fix the build",
                        false,
                        "build_failed",
                        List.of(),
                        ProjectRegistry.ReadinessReason.BUILD_FAILED,
                        null,
                        null,
                        null,
                        true,
                        plan,
                        diagnostics);
        var answer = JSON.createObjectNode();
        answer.set("verification_plan", plan.deepCopy());
        answer.set("diagnostics", diagnostics.deepCopy());
        ProjectAvailabilityResponses.append(answer, "project_warnings", List.of(issue));

        var warning = answer.path("project_warnings").get(0);
        assertFalse(warning.has("verification_plan"), warning.toString());
        assertFalse(warning.has("diagnostics"), warning.toString());
        assertEquals(
                "failed",
                warning.path("diagnostics_summary").path("build_status").asText(),
                warning.toString());

        var bare = JSON.createObjectNode();
        ProjectAvailabilityResponses.append(bare, "project_warnings", List.of(issue));
        assertTrue(
                bare.path("project_warnings").get(0).has("verification_plan"),
                "Nothing else states it here");
    }

    /**
     * V28 CQ-049: a change_session warning restated status, reason and action its
     * verification.build states.
     */
    @Test
    void aWarningTheVerifiedBuildAlreadyStatesBecomesAPointer() throws Exception {
        var issue =
                new ProjectRegistry.ProjectIssue(
                        "app",
                        root,
                        "build_required",
                        "maven",
                        "Compiled main classes are older than project build inputs",
                        "Run quick_compile",
                        false,
                        "classes_stale",
                        List.of("."));
        var answer = JSON.createObjectNode().put("detail", "summary");
        var build = answer.putObject("verification").putObject("build");
        build.put("status", "build_required").put("reason", "classes_stale").put("action", "build");
        ProjectAvailabilityResponses.append(answer, "project_warnings", List.of(issue));
        var warning = answer.path("project_warnings").get(0);
        assertEquals("/verification/build", warning.path("same_as").asText(), warning.toString());
        assertEquals("classes_stale", warning.path("reason").asText());
        assertFalse(warning.has("message"), warning.toString());

        var other = JSON.createObjectNode().put("detail", "summary");
        other.putObject("verification")
                .putObject("build")
                .put("status", "ready")
                .put("reason", "ready")
                .put("action", "none");
        ProjectAvailabilityResponses.append(other, "project_warnings", List.of(issue));
        assertTrue(
                other.path("project_warnings").get(0).has("message"),
                "A different reason is stated whole");
    }

    private void mavenModules() throws Exception {
        Files.writeString(
                root.resolve("pom.xml"),
                """
                <project><modelVersion>4.0.0</modelVersion><groupId>test</groupId><artifactId>parent</artifactId>
                <version>1</version><packaging>pom</packaging><modules><module>service</module></modules></project>
                """);
        Path module = Files.createDirectories(root.resolve("service"));
        Files.writeString(
                module.resolve("pom.xml"),
                """
                <project><modelVersion>4.0.0</modelVersion><parent><groupId>test</groupId><artifactId>parent</artifactId>
                <version>1</version></parent><artifactId>service</artifactId></project>
                """);
        Path source = module.resolve("src/main/java/Example.java");
        Files.createDirectories(source.getParent());
        Files.writeString(source, "class Example {}");
        Path wrapper = root.resolve("mvnw");
        Files.writeString(wrapper, "#!/bin/sh\nexit 0\n");
        assertTrue(wrapper.toFile().setExecutable(true));
    }

    private ProjectRegistry registry() {
        var registry = new ProjectRegistry();
        registry.register(root);
        return registry;
    }

    private void assertCommand(JsonNode response, List<String> expected) {
        var plan = response.path("verification_plan");
        assertEquals(root.toString(), plan.path("working_directory").asText());
        var command = plan.path("commands").get(0);
        assertEquals("quick_compile", command.path("scope").asText());
        assertFalse(command.path("executes_tests").asBoolean());
        assertEquals(expected, JSON.convertValue(command.path("argv"), List.class));
    }

    private static String event(boolean successful, long finished) {
        return "{\"version\":3,\"buildTool\":\"maven\",\"successful\":"
                + successful
                + ",\"finishedAt\":"
                + finished
                + ",\"captureScope\":\"exception_chain\",\"failureMessagesBase64\":[],\"diagnosticsBase64\":[]}";
    }
}

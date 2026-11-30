package org.treblereel.mcp.mcp.server;

import org.treblereel.mcp.workspace.WorkspaceProjectScope;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import io.modelcontextprotocol.server.McpServerFeatures.AsyncToolSpecification;
import io.modelcontextprotocol.spec.McpSchema;
import java.io.BufferedWriter;
import java.io.ByteArrayOutputStream;
import java.io.OutputStreamWriter;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.treblereel.mcp.diagnostics.DebugTrace;
import org.treblereel.mcp.diagnostics.UxTelemetry;
import reactor.core.Disposable;
import reactor.core.scheduler.Scheduler;
import reactor.core.scheduler.Schedulers;
import org.treblereel.mcp.mcp.project.ProjectRegistry;
import org.treblereel.mcp.mcp.tools.QuillTools;
import org.treblereel.mcp.mcp.support.ResponseCompaction;
import org.treblereel.mcp.mcp.tools.Tool;
import org.treblereel.mcp.mcp.tools.ToolArg;

class McpToolCatalogTest {

    @TempDir Path tempDir;

    private final Scheduler workers = Schedulers.newBoundedElastic(1, 4, "timeout-test");
    private final Scheduler responses = Schedulers.newSingle("timeout-response-test");

    @AfterEach
    void disposeSchedulers() {
        workers.dispose();
        responses.dispose();
        DebugTrace.configure(false, tempDir);
        UxTelemetry.configure(false, tempDir, "full");
    }

    /**
     * caseflows (2026-11-27): a refresh answered from the previous generation was retried until the
     * request deadline, 29 s, because the answer still said refresh_pending. After the grace it is
     * returned; an answer with no generation behind it keeps waiting.
     */
    @Test
    void anAnswerFromThePreviousGenerationEndsTheWaitAfterTheGrace() throws Exception {
        var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        JsonNode previous =
                mapper.readTree(
                        "{\"classes\":[{\"class\":\"a.B\"}],\"build\":{\"status\":\"refresh_pending\"},"
                                + "\"_meta\":{\"freshness_basis\":\"previous_prepared_generation\"}}");
        JsonNode nothing =
                mapper.readTree("{\"error_code\":\"REFRESH_PENDING\",\"retryable\":true}");
        JsonNode fresh =
                mapper.readTree(
                        "{\"classes\":[],\"_meta\":{\"freshness_basis\":\"prepared_input_observation\"}}");
        long grace = TimeUnit.SECONDS.toNanos(3);

        assertTrue(McpToolCatalog.keepWaiting(previous, grace - 1));
        assertFalse(McpToolCatalog.keepWaiting(previous, grace));
        assertTrue(McpToolCatalog.keepWaiting(nothing, grace * 5));
        assertFalse(McpToolCatalog.keepWaiting(fresh, 0));
    }

    /**
     * caseflows (2026-11-30, issue 18): change_session answered during a refresh in about a second,
     * but its summary keeps no freshness_basis and a repeated call drops _meta altogether, so the
     * request was asked again until the deadline and ended in INDEX_REFRESH_TIMEOUT.
     */
    @Test
    void aSummaryAnswerWithoutTheGenerationMarkerEndsTheWaitAfterTheGrace() throws Exception {
        var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        JsonNode first =
                mapper.readTree(
                        "{\"phase\":\"verification_required\",\"verification\":{\"blockers\":"
                                + "[{\"code\":\"INDEX_REFRESH_PENDING\"}],\"build\":{\"status\":"
                                + "\"refresh_pending\",\"freshness\":{\"stale_reasons\":"
                                + "[\"previous_generation\",\"refresh_pending\"]}}},"
                                + "\"_meta\":{\"answer_confidence\":\"low\"}}");
        JsonNode repeated =
                mapper.readTree(
                        "{\"phase\":\"verification_required\",\"verification\":{\"build\":"
                                + "{\"status\":\"refresh_pending\"}}}");
        long grace = TimeUnit.SECONDS.toNanos(3);

        assertTrue(McpToolCatalog.keepWaiting(first, grace - 1));
        assertFalse(McpToolCatalog.keepWaiting(first, grace));
        assertFalse(McpToolCatalog.keepWaiting(repeated, grace));
    }

    @Test
    void queryCatalogAdvertisesExplicitSafetyHintsAcrossProfiles() {
        for (String profile : List.of("full", "core", "code", "di", "git", "router")) {
            var catalog = McpToolCatalog.create(new QuillTools(new ProjectRegistry()), workers,
                    responses, Duration.ofSeconds(1), McpToolProfile.parse(profile));
            assertFalse(catalog.isEmpty());
            for (var specification : catalog) {
                var annotations = specification.tool().annotations();
                assertEquals(Boolean.TRUE, annotations.readOnlyHint(), specification.tool().name());
                assertEquals(Boolean.FALSE, annotations.destructiveHint());
                assertEquals(Boolean.FALSE, annotations.openWorldHint());
                assertNull(annotations.idempotentHint(), "Live evidence need not be identical");
            }
        }
        assertNull(specification(new BlockingTools(), Duration.ofSeconds(1)).tool().annotations(),
                "New tools must opt in to read-only rather than inherit an unsafe default");
    }

    @Test
    void initializeGuidanceNamesWorkflowAndToolDiscoveryWithoutBuildExecution() {
        String full = McpStdioServer.serverInstructions(McpToolProfile.full());
        assertTrue(full.substring(0, 512).contains("change_session"));
        assertTrue(full.contains("before editing"));
        assertTrue(full.contains("never runs builds or tests"));
        assertTrue(full.contains("tools, not resources"));
        String router = McpStdioServer.serverInstructions(McpToolProfile.parse("router"));
        assertTrue(router.contains("catalog discovery"));
        assertTrue(router.contains("execute_tool"));
        assertFalse(router.contains("search_tools"), "Shared instructions are appended to every tool description by some clients; discovery keywords belong to the local router description");
        assertFalse(McpStdioServer.serverInstructions(McpToolProfile.parse("di"))
                .contains("change_session"), "Do not direct clients to a tool absent from the profile");
    }

    @Test
    void startupInstructionsReportActualModeAndAvoidCatalogEnumeration() {
        String single = McpStdioServer.serverInstructions(McpToolProfile.full(), false);
        String workspace = McpStdioServer.serverInstructions(McpToolProfile.full(), true);
        assertTrue(single.substring(0, 512).contains("Server mode: single_project"));
        assertTrue(single.contains("without arguments, not view=compact"));
        assertTrue(workspace.substring(0, 512).contains("Server mode: workspace (--workspace)"));
        assertTrue(workspace.contains("get_overview view=compact"));
        assertTrue(single.contains("Known targets can be queried directly"));
        assertFalse(single.contains("Discover only get_overview"));
        assertTrue(single.contains("Follow retry_with"));
        assertTrue(single.contains("Read structuredContent even when text is empty"));
        assertTrue(McpStdioServer.serverInstructions(McpToolProfile.full())
                .contains("otherwise omit arguments"));
        assertTrue(McpStdioServer.serverInstructions(McpToolProfile.parse("router"), false)
                .contains("change_session(change, targets)"));
        assertTrue(McpStdioServer.serverInstructions(McpToolProfile.parse("router"), false).length() < 600,
                "Instructions load into every session");
    }

    @Test
    void toolDescriptionsReportActualModeEvenWithoutInitializeInstructions() throws Exception {
        org.treblereel.mcp.workspace.WorkspaceManifestStore.initialize(tempDir, 1);
        for (boolean workspace : List.of(false, true)) {
            ProjectRegistry registry = workspace
                    ? new ProjectRegistry(new WorkspaceProjectScope(tempDir)) : new ProjectRegistry();
            for (String profile : List.of("full", "router", "core", "di")) {
                var catalog = McpToolCatalog.create(new QuillTools(registry), workers, responses,
                        Duration.ofSeconds(1), McpToolProfile.parse(profile));
                var overview = catalog.stream().filter(t -> t.tool().name().equals("get_overview"))
                        .findFirst().orElseThrow().tool().description();
                assertTrue(overview.startsWith("Server mode: " + (workspace ? "workspace" : "single_project")));
                assertTrue(overview.contains(workspace ? "view=compact" : "without arguments, not view=compact"));
                assertTrue(overview.contains("known targets can be queried directly"));
                if (profile.equals("full")) assertCompactCatalog(catalog);
                for (var specification : catalog) {
                    if (Set.of("search_classes", "find_implementations", "find_annotated_symbols")
                            .contains(specification.tool().name())) {
                        assertFalse(specification.tool().description().startsWith("After get_overview: "));
                    }
                }
            }
        }
    }

    @Test
    void timedOutToolReturnsExplicitErrorAndInterruptsWorker() throws Exception {
        BlockingTools tools = new BlockingTools();
        AsyncToolSpecification specification = specification(tools, Duration.ofMillis(100));

        McpSchema.CallToolResult result = specification.callHandler()
                .apply(null, new McpSchema.CallToolRequest("block", Map.of(), Map.of()))
                .block(Duration.ofSeconds(2));

        assertTrue(Boolean.TRUE.equals(result.isError()));
        assertTrue(((McpSchema.TextContent) result.content().getFirst()).text()
                .contains("Tool timed out"));
        assertTrue(tools.interrupted.await(1, TimeUnit.SECONDS),
                "Timeout must interrupt the blocking worker");

        AsyncToolSpecification quick = specification(
                tools, Duration.ofSeconds(1), "quick");
        McpSchema.CallToolResult next = quick.callHandler()
                .apply(null, new McpSchema.CallToolRequest("quick", Map.of(), Map.of()))
                .block(Duration.ofSeconds(2));
        assertEquals("completed", ((McpSchema.TextContent) next.content().getFirst()).text(),
                "A timed-out call must release its worker slot");
    }

    @Test
    void cancellingClientSubscriptionInterruptsWorker() throws Exception {
        BlockingTools tools = new BlockingTools();
        AsyncToolSpecification specification = specification(tools, Duration.ofSeconds(30));
        Disposable request = specification.callHandler()
                .apply(null, new McpSchema.CallToolRequest("block", Map.of(), Map.of()))
                .subscribe();
        assertTrue(tools.started.await(1, TimeUnit.SECONDS));

        request.dispose();

        assertTrue(tools.interrupted.await(1, TimeUnit.SECONDS),
                "Disconnect/cancellation must interrupt the blocking worker");
    }

    @Test
    void requestTimeoutUsesPositiveSecondsAndSafeFallback() {
        Duration fallback = Duration.ofSeconds(30);

        assertEquals(Duration.ofSeconds(7),
                McpStdioServer.positiveDurationValue("7", fallback));
        assertEquals(fallback, McpStdioServer.positiveDurationValue("0", fallback));
        assertEquals(fallback, McpStdioServer.positiveDurationValue("invalid", fallback));
    }

    @Test
    void rejectsMissingRequiredArgumentWithoutInvokingTool() {
        ValidationTools tools = new ValidationTools();
        McpSchema.CallToolResult result = call(tools, "validate", Map.of("enabled", true));

        assertTrue(Boolean.TRUE.equals(result.isError()));
        assertTrue(text(result).contains("Missing required argument: target"));
        assertEquals(0, tools.invocations);
    }

    @Test
    void rejectsUnknownAndWronglyTypedArguments() {
        ValidationTools tools = new ValidationTools();

        McpSchema.CallToolResult unknown = call(tools, "validate",
                Map.of("target", "OrderService", "surprise", true));
        assertTrue(Boolean.TRUE.equals(unknown.isError()));
        assertTrue(text(unknown).contains("Unknown argument: surprise"));

        McpSchema.CallToolResult wrongBoolean = call(tools, "validate",
                Map.of("target", "OrderService", "enabled", "yes"));
        assertTrue(Boolean.TRUE.equals(wrongBoolean.isError()));
        assertTrue(text(wrongBoolean).contains("Expected boolean"));

        McpSchema.CallToolResult fractionalInteger = call(tools, "validate",
                Map.of("target", "OrderService", "limit", 2.5));
        assertTrue(Boolean.TRUE.equals(fractionalInteger.isError()));
        assertTrue(text(fractionalInteger).contains("Expected integer"));

        McpSchema.CallToolResult invalidTarget = call(tools, "validate",
                Map.of("target", "OtherService"));
        assertTrue(Boolean.TRUE.equals(invalidTarget.isError()));
        assertTrue(text(invalidTarget).contains("expected one of"));
        assertEquals(0, tools.invocations);
    }

    @Test
    void domainErrorIsMarkedAsMcpToolErrorAndNextRequestStillSucceeds() {
        ValidationTools tools = new ValidationTools();

        McpSchema.CallToolResult failed = call(tools, "validate",
                Map.of("target", "missing"));
        assertTrue(Boolean.TRUE.equals(failed.isError()));
        assertEquals("{\"error\":\"target not found\"}", text(failed));

        McpSchema.CallToolResult successful = call(tools, "validate",
                Map.of("target", "OrderService", "enabled", true, "limit", 10));
        assertTrue(!Boolean.TRUE.equals(successful.isError()));
        assertEquals("{\"target\":\"OrderService\"}", text(successful));
        assertEquals(2, tools.invocations);
    }

    @Test
    void unbuiltProjectIsReportedAsStructuredMcpError() throws Exception {
        Files.writeString(tempDir.resolve("pom.xml"), "<project/>");
        ProjectRegistry registry = new ProjectRegistry();
        registry.register(tempDir);
        AsyncToolSpecification overview = McpToolCatalog.create(
                        new QuillTools(registry), workers, responses, Duration.ofSeconds(2))
                .stream().filter(tool -> tool.tool().name().equals("get_overview"))
                .findFirst().orElseThrow();

        McpSchema.CallToolResult result = overview.callHandler()
                .apply(null, new McpSchema.CallToolRequest(
                        "get_overview", Map.of("details", false), Map.of()))
                .block(Duration.ofSeconds(3));

        assertTrue(Boolean.TRUE.equals(result.isError()));
        JsonNode structured = (JsonNode) result.structuredContent();
        assertFalse(structured.has("error"));
        assertEquals("BUILD_REQUIRED", structured.path("error_code").asText());
        assertEquals("mcp_client", structured.path("decision_owner").asText());
        assertTrue(!structured.path("build_was_started").asBoolean(true));
    }

    @Test
    void booleanToolArgumentIsAdvertisedAsBoolean() {
        ValidationTools tools = new ValidationTools();
        AsyncToolSpecification specification = McpToolCatalog.create(
                        tools, ValidationTools.class, workers, responses, Duration.ofSeconds(1))
                .getFirst();

        @SuppressWarnings("unchecked")
        Map<String, Object> properties = (Map<String, Object>) specification.tool()
                .inputSchema().get("properties");
        @SuppressWarnings("unchecked")
        Map<String, Object> enabled = (Map<String, Object>) properties.get("enabled");
        assertEquals("boolean", enabled.get("type"));
    }

    @Test
    void constrainedToolArgumentAdvertisesAllowedValues() {
        AsyncToolSpecification specification = McpToolCatalog.create(
                        new QuillTools(new ProjectRegistry()), workers, responses,
                        Duration.ofSeconds(1))
                .stream().filter(candidate -> candidate.tool().name().equals("search_symbols"))
                .findFirst().orElseThrow();

        @SuppressWarnings("unchecked")
        Map<String, Object> properties = (Map<String, Object>) specification.tool()
                .inputSchema().get("properties");
        @SuppressWarnings("unchecked")
        Map<String, Object> language = (Map<String, Object>) properties.get("language");
        assertEquals(java.util.List.of("all", "java", "kotlin"), language.get("enum"));
    }

    @Test
    void listToolArgumentIsAdvertisedAsStringArray() {
        AsyncToolSpecification specification = McpToolCatalog.create(
                        new QuillTools(new ProjectRegistry()), workers, responses,
                        Duration.ofSeconds(1))
                .stream().filter(candidate -> candidate.tool().name().equals("resolve_entities"))
                .findFirst().orElseThrow();
        @SuppressWarnings("unchecked")
        Map<String, Object> properties = (Map<String, Object>) specification.tool()
                .inputSchema().get("properties");
        @SuppressWarnings("unchecked")
        Map<String, Object> targets = (Map<String, Object>) properties.get("targets");
        assertEquals("array", targets.get("type"));
        assertEquals(Map.of("type", "string"), targets.get("items"));
    }

    @Test
    void structuredToolAdvertisesOutputSchemaAndReturnsJsonWithTextFallback() throws Exception {
        StructuredTools tools = new StructuredTools();
        AsyncToolSpecification specification = McpToolCatalog.create(
                        tools, StructuredTools.class, workers, responses, Duration.ofSeconds(1))
                .getFirst();

        assertEquals("object", specification.tool().outputSchema().get("type"));
        assertEquals(true, specification.tool().outputSchema().get("additionalProperties"));

        McpSchema.CallToolResult result = specification.callHandler()
                .apply(null, new McpSchema.CallToolRequest(
                        "structured", Map.of("target", "OrderService"), Map.of()))
                .block(Duration.ofSeconds(2));
        assertTrue(result.content().isEmpty());
        JsonNode structured = (JsonNode) result.structuredContent();
        assertEquals("OrderService", structured.path("target").asText());

        McpSchema.CallToolResult invalid = specification.callHandler()
                .apply(null, new McpSchema.CallToolRequest(
                        "structured", Map.of("unexpected", true), Map.of()))
                .block(Duration.ofSeconds(2));
        assertTrue(Boolean.TRUE.equals(invalid.isError()));
        assertFalse(((JsonNode) invalid.structuredContent()).has("error"));
        assertEquals("TOOL_INVOCATION_ERROR",
                ((JsonNode) invalid.structuredContent()).path("error_code").asText());
        assertTrue(((JsonNode) invalid.structuredContent()).path("message").asText()
                .startsWith("Unknown argument: unexpected. Accepted arguments: "));
    }

    @Test
    void everyQuillToolAdvertisesStructuredObjectOutput() {
        QuillTools tools = new QuillTools(new ProjectRegistry());

        for (AsyncToolSpecification specification : McpToolCatalog.create(
                tools, workers, responses, Duration.ofSeconds(1))) {
            assertEquals("object", specification.tool().outputSchema().get("type"),
                    specification.tool().name());
        }
    }

    @Test
    void uxTelemetryRecordsOnlyContentFreeToolMeasurements() throws Exception {
        UxTelemetry.configure(true, tempDir, "core");
        ValidationTools tools = new ValidationTools();

        call(tools, "validate", Map.of("target", "OrderService", "enabled", true));
        call(tools, "validate", Map.of("target", "missing"));

        String log = Files.readString(UxTelemetry.logFile());
        String[] lines = log.strip().split("\\R");
        assertEquals(2, lines.length);
        JsonNode success = new com.fasterxml.jackson.databind.ObjectMapper().readTree(lines[0]);
        JsonNode failure = new com.fasterxml.jackson.databind.ObjectMapper().readTree(lines[1]);
        assertEquals(1, success.path("schema_version").asInt());
        assertEquals("validate", success.path("tool").asText());
        assertEquals("core", success.path("tool_profile").asText());
        assertEquals("ok", success.path("status").asText());
        assertTrue(success.path("response_bytes").asLong() > 0);
        assertEquals("error", failure.path("status").asText());
        assertFalse(log.contains("OrderService"));
        assertFalse(log.contains("target not found"));
    }

    /**
     * Agents on caseflows stopped calling Quill after answers that asked for a build or a refresh
     * (2026-11-17..27), and the telemetry recorded only ok/error. Each call now records, without
     * content, how long it waited for readiness, which readiness it reported, whether the answer
     * came from the previous generation and how old the index was.
     */
    @Test
    void uxTelemetryRecordsReadinessWaitAndIndexAgeWithoutContent() throws Exception {
        UxTelemetry.configure(true, tempDir, "claude");
        var meta = new java.util.LinkedHashMap<String, Object>();
        meta.put("freshness_basis", "previous_prepared_generation");
        meta.put("commit_stale", true);
        meta.put("indexed_at", java.time.Instant.now().minusSeconds(120).toString());
        meta.put("stale_reasons", List.of("previous_generation", "refresh_pending"));
        var content = new java.util.LinkedHashMap<String, Object>();
        content.put("classes", List.of(Map.of("class", "acme.SecretName")));
        content.put("build", Map.of("status", "refresh_pending"));
        content.put("projects", List.of(Map.of("status", "build_required")));
        content.put("_meta", meta);
        var result = McpSchema.CallToolResult.builder().structuredContent(content).build();

        UxTelemetry.record("search_classes", null, 4200, result, "claude-code/2", null, 3100);

        String log = Files.readString(UxTelemetry.logFile());
        JsonNode event = new com.fasterxml.jackson.databind.ObjectMapper().readTree(log.strip());
        assertEquals(3100, event.path("wait_ms").asLong(), event.toString());
        assertEquals(1100, event.path("run_ms").asLong());
        assertEquals("[\"build_required\",\"refresh_pending\"]", event.path("readiness").toString());
        assertEquals("previous_prepared_generation", event.path("freshness_basis").asText());
        assertTrue(event.path("commit_stale").asBoolean());
        assertTrue(event.path("index_age_s").asLong() >= 119, event.toString());
        assertEquals(
                "[\"previous_generation\",\"refresh_pending\"]",
                event.path("stale_reasons").toString());
        assertFalse(log.contains("SecretName"));
    }

    /** Where a call's paths lie and what the source overlay supplied, to measure the worktree workflow. */
    @Test
    void uxTelemetryRecordsPathOriginAndOverlayCounts() throws Exception {
        UxTelemetry.configure(true, tempDir, "claude");
        var meta = new java.util.LinkedHashMap<String, Object>();
        meta.put("source_overlay", Map.of("classes", 3, "files", 2, "fallback", 1, "targets", List.of()));
        meta.put("caller_differs", Map.of("count", 2, "files", List.of("a/Secret.java", "b/Other.java")));
        var content = new java.util.LinkedHashMap<String, Object>();
        content.put("_meta", meta);
        UxTelemetry.record("get_context", null, 10,
                McpSchema.CallToolResult.builder().structuredContent(content).build(), null, null, 0, "worktree");
        UxTelemetry.record("get_context", null, 10,
                McpSchema.CallToolResult.builder().structuredContent(Map.of("_meta", Map.of())).build());

        var lines = Files.readString(UxTelemetry.logFile()).strip().lines().toList();
        JsonNode first = new com.fasterxml.jackson.databind.ObjectMapper().readTree(lines.get(lines.size() - 2));
        JsonNode second = new com.fasterxml.jackson.databind.ObjectMapper().readTree(lines.getLast());
        assertEquals("worktree", first.path("path_origin").asText(), first.toString());
        assertEquals(3, first.path("overlay_classes").asInt());
        assertEquals(1, first.path("overlay_fallback").asInt());
        assertEquals(2, first.path("caller_differs").asInt());
        assertFalse(lines.get(lines.size() - 2).contains("Secret"));
        assertEquals("none", second.path("path_origin").asText());
        assertFalse(second.has("overlay_classes"));
        assertFalse(second.has("caller_differs"));
    }

    @Test
    void specializedOutputSchemasAdvertiseTheirCompleteTopLevelContracts() {
        Set<String> errorEnvelope = Set.of(
                "error_code", "message", "retryable", "retry_with", "_meta");
        Map<String, Set<String>> expected = Map.of(
                "get_overview", Set.of(
                        "capabilities", "project", "problems", "architecture_hubs",
                        "view", "workspace_root", "revision", "scope", "projects", "next_page_request",
                        "showing", "total", "limit", "offset", "has_more", "next_offset"),
                "search_symbols", Set.of(
                        "pattern", "kind", "language_filter", "symbols",
                        "showing", "total", "limit", "offset", "has_more", "next_offset"),
                "get_symbol_details", Set.of(
                        "symbol_id", "language", "source_name", "jvm_name", "jvm_descriptor",
                        "class", "kind", "location", "members",
                        "showing", "total", "limit", "offset", "has_more", "next_offset"),
                "get_symbol_at_position", Set.of(
                        "path", "line", "column", "identifier", "resolution", "confidence",
                        "selected", "candidates", "limitations"),
                "find_symbol_usages", Set.of(
                        "symbol_id", "language", "source_name", "jvm_name", "jvm_descriptor",
                        "target", "kind", "usages",
                        "showing", "total", "limit", "offset", "has_more", "next_offset"),
                "get_call_hierarchy", Set.of(
                        "symbol_id", "language", "source_name", "jvm_name", "jvm_descriptor",
                        "target", "method", "calls",
                        "showing", "total", "limit", "offset", "has_more", "next_offset"),
                "find_method_overrides", Set.of(
                        "symbol_id", "language", "source_name", "jvm_name", "jvm_descriptor",
                        "target", "method", "base_declarations", "overrides",
                        "showing", "total", "limit", "offset", "has_more", "next_offset"),
                "analyze_execution_order", Set.of(
                        "symbol_id", "language", "source_name", "jvm_name", "jvm_descriptor",
                        "target", "method", "bytecode_sequence", "ordering_analysis"));
        Map<String, AsyncToolSpecification> catalog = McpToolCatalog.create(
                        new QuillTools(new ProjectRegistry()), workers, responses,
                        Duration.ofSeconds(1)).stream()
                .collect(java.util.stream.Collectors.toMap(
                        specification -> specification.tool().name(),
                        specification -> specification));

        expected.forEach((toolName, domainFields) -> {
            @SuppressWarnings("unchecked")
            Map<String, Object> properties = (Map<String, Object>) catalog.get(toolName)
                    .tool().outputSchema().get("properties");
            Set<String> allFields = new java.util.HashSet<>(domainFields);
            allFields.addAll(errorEnvelope);
            assertEquals(allFields, properties.keySet(), toolName);
            assertFalse(properties.containsKey("error"), toolName);
            assertEquals("string", ((Map<?, ?>) properties.get("error_code")).get("type"),
                    toolName);
            assertEquals("boolean", ((Map<?, ?>) properties.get("retryable")).get("type"),
                    toolName);
        });
    }

    @Test
    void quillCatalogStaysCompact() {
        var tools = McpToolCatalog.create(
                new QuillTools(new ProjectRegistry()), workers, responses,
                Duration.ofSeconds(1));
        assertCompactCatalog(tools);
    }

    private static void assertCompactCatalog(List<AsyncToolSpecification> tools) {
        int characters = tools.stream()
                .mapToInt(specification -> specification.tool().description().length()
                        + specification.tool().inputSchema().toString().length()
                        + specification.tool().outputSchema().toString().length())
                .sum();
        int averageCharacters = characters / tools.size();
        assertTrue(characters < 32_000 && averageCharacters < 650,
                "catalog characters: " + characters + ", average: " + averageCharacters);
    }

    @Test
    void toolProfilesExposeSmallComposableCatalogs() {
        QuillTools quill = new QuillTools(new ProjectRegistry());
        var full = McpToolCatalog.create(
                quill, workers, responses, Duration.ofSeconds(1));
        var core = McpToolCatalog.create(
                quill, workers, responses, Duration.ofSeconds(1),
                McpToolProfile.parse("core"));
        var combined = McpToolCatalog.create(
                quill, workers, responses, Duration.ofSeconds(1),
                McpToolProfile.parse("di,git"));

        assertTrue(core.size() < full.size() / 2, core::toString);
        assertTrue(core.stream().anyMatch(tool -> tool.tool().name().equals("get_overview")));
        assertTrue(core.stream().anyMatch(tool -> tool.tool().name().equals("get_context")));
        assertTrue(core.stream().anyMatch(tool -> tool.tool().name().equals("plan_change")));
        assertTrue(core.stream().anyMatch(tool -> tool.tool().name().equals("verify_change")));
        assertTrue(core.stream().anyMatch(tool -> tool.tool().name().equals("change_session")));
        assertTrue(core.stream().noneMatch(tool -> tool.tool().name().equals("list_beans")));
        assertTrue(combined.stream().anyMatch(tool -> tool.tool().name().equals("list_beans")));
        assertTrue(combined.stream().anyMatch(
                tool -> tool.tool().name().equals("find_git_hotspots")));
        assertThrows(IllegalArgumentException.class, () -> McpToolProfile.parse("unknown"));
    }

    @Test
    void compactKeepsDirectSchemasAndRouterFallbackWithoutDuplicates() {
        QuillTools quill = new QuillTools(new ProjectRegistry());
        var full = McpToolCatalog.create(quill, workers, responses, Duration.ofSeconds(1));
        var compact = McpToolCatalog.create(quill, workers, responses,
                Duration.ofSeconds(1), McpToolProfile.parse("compact"));
        var names = compact.stream().map(spec -> spec.tool().name()).toList();
        assertEquals(11, names.size());
        assertEquals(names.size(), new java.util.HashSet<>(names).size());
        assertTrue(names.containsAll(Set.of("get_overview", "search_tools", "execute_tool",
                "get_symbol_details", "list_beans", "find_configuration_references")));
        for (var spec : compact) {
            if (!Set.of("search_tools", "execute_tool").contains(spec.tool().name())) {
                assertEquals(full.stream().filter(f -> f.tool().name().equals(spec.tool().name()))
                        .findFirst().orElseThrow().tool(), spec.tool());
            }
        }
        assertTrue(catalogCharacters(compact) < catalogCharacters(full) / 2);
        var search = compact.stream().filter(spec -> spec.tool().name().equals("search_tools"))
                .findFirst().orElseThrow();
        var result = search.callHandler().apply(null, new McpSchema.CallToolRequest(
                "search_tools", Map.of("query", "implementations"), Map.of()))
                .block(Duration.ofSeconds(2));
        assertEquals("find_implementations", ((JsonNode) result.structuredContent())
                .path("tools").get(0).path("name").asText());
        assertTrue(McpStdioServer.serverInstructions(McpToolProfile.parse("compact"))
                .contains("For other operations, use catalog discovery"));
        assertThrows(IllegalArgumentException.class,
                () -> McpToolProfile.parse("compact,git"));
    }

    @Test
    void codexProfileListsTheToolsCodexRoutedToAndKeepsTheRouter() {
        QuillTools quill = new QuillTools(new ProjectRegistry());
        var codex = McpToolCatalog.create(quill, workers, responses,
                Duration.ofSeconds(1), McpToolProfile.parse("codex"));
        var names = codex.stream().map(spec -> spec.tool().name()).toList();
        assertEquals(names.size(), new java.util.HashSet<>(names).size());
        assertTrue(names.containsAll(Set.of("get_overview", "search_tools", "execute_tool",
                "get_symbol_details", "change_session", "get_external_symbol_details",
                "get_project_dependencies", "trace_state_lifecycle", "find_usages",
                "find_entry_points", "get_annotated_classes")));
        // V41: Codex searched for these 21 times before routing to them.
        assertTrue(names.containsAll(Set.of("get_type_hierarchy", "find_cycles", "search_external_symbols")), names::toString);
        assertFalse(names.contains("find_git_hotspots"));
        assertThrows(IllegalArgumentException.class, () -> McpToolProfile.parse("codex,git"));
    }

    @Test
    void claudeProfileListsOnlyToolsClaudeCallsAndRoutesTheRest() {
        QuillTools quill = new QuillTools(new ProjectRegistry());
        var claude = McpToolCatalog.create(quill, workers, responses,
                Duration.ofSeconds(1), McpToolProfile.parse("claude"));
        var names = claude.stream().map(spec -> spec.tool().name()).sorted().toList();
        // caseflows and casehub (2026-11): the instructions ask for change_session before an edit,
        // and nearly every Claude session first searched the catalog for it.
        assertEquals(List.of("change_session", "execute_tool", "find_configuration_references",
                "get_call_hierarchy", "get_context", "get_symbol_details", "list_injection_points",
                "search_classes", "search_tools"), names);
        var execute = claude.stream().filter(spec -> spec.tool().name().equals("execute_tool"))
                .findFirst().orElseThrow();
        var routed = execute.callHandler().apply(null, new McpSchema.CallToolRequest(
                "execute_tool", Map.of("name", "get_overview", "arguments", Map.of()), Map.of()))
                .block(Duration.ofSeconds(2));
        assertFalse(((JsonNode) routed.structuredContent()).path("error").asText()
                .contains("Unknown tool"));
        String instructions = McpStdioServer.serverInstructions(McpToolProfile.parse("claude"), false);
        assertFalse(instructions.contains("get_overview"));
        assertTrue(instructions.length() < McpStdioServer.serverInstructions(
                McpToolProfile.parse("compact"), false).length());
    }

    @Test
    void routerProfileExposesThreeToolsAndDiscoversHiddenSchemas() {
        QuillTools quill = new QuillTools(new ProjectRegistry());
        var router = McpToolCatalog.create(
                quill, workers, responses, Duration.ofSeconds(1),
                McpToolProfile.parse("router"));

        assertEquals(Set.of("get_overview", "search_tools", "execute_tool"),
                router.stream().map(tool -> tool.tool().name())
                        .collect(java.util.stream.Collectors.toSet()));
        AsyncToolSpecification overview = router.stream()
                .filter(tool -> tool.tool().name().equals("get_overview"))
                .findFirst().orElseThrow();
        assertTrue(((Map<?, ?>) overview.tool().inputSchema().get("properties")).keySet()
                .containsAll(Set.of("details", "project", "view", "limit", "offset")));
        McpSchema.CallToolResult compact = overview.callHandler()
                .apply(null, new McpSchema.CallToolRequest(
                        "get_overview", Map.of("view", "compact"), Map.of()))
                .block(Duration.ofSeconds(2));
        assertTrue(Boolean.TRUE.equals(compact.isError()));
        assertEquals("WORKSPACE_MODE_REQUIRED", ((JsonNode) compact.structuredContent())
                .path("error_code").asText());
        JsonNode compactError = (JsonNode) compact.structuredContent();
        assertTrue(compactError.path("retryable").asBoolean());
        assertEquals("full", compactError.path("retry_with").path("arguments").path("view").asText());
        AsyncToolSpecification search = router.stream()
                .filter(tool -> tool.tool().name().equals("search_tools"))
                .findFirst().orElseThrow();
        McpSchema.CallToolResult result = search.callHandler()
                .apply(null, new McpSchema.CallToolRequest(
                        "search_tools", Map.of("query", "implementations"), Map.of()))
                .block(Duration.ofSeconds(2));
        JsonNode structured = (JsonNode) result.structuredContent();
        assertEquals("find_implementations",
                structured.path("tools").get(0).path("name").asText());
        assertEquals("object",
                structured.path("tools").get(0).path("input_schema").path("type").asText());
        assertEquals("quill", structured.path("guidance")
                .path("recommended_channel").asText());
        assertEquals("find_implementations", structured.path("guidance")
                .path("recommended_tool").asText());
        assertFalse(structured.path("tools").get(0).has("required_arguments"));
        assertFalse(structured.path("guidance").has("use_source_search_for"));
    }

    @Test
    void routerRecommendsSourceSearchForExactLiteralQueries() {
        RouterTools router = new RouterTools(new QuillTools(new ProjectRegistry()));

        JsonNode result;
        try {
            result = new com.fasterxml.jackson.databind.ObjectMapper().readTree(
                    router.search_tools("exact literal rg", java.util.Optional.of(5)));
        } catch (Exception error) {
            throw new AssertionError(error);
        }

        assertEquals("source_search",
                result.path("guidance").path("recommended_channel").asText());
    }

    @Test
    void routerRanksCommonCodebaseTasksAndBuildEvidence() throws Exception {
        RouterTools router = new RouterTools(new QuillTools(new ProjectRegistry()));

        assertRouterChoice(router, "annotated symbols", "find_annotated_symbols", "quill");
        assertRouterChoice(router, "framework endpoints", "find_framework_endpoints", "quill");
        assertRouterChoice(router, "affected tests", "find_impacted_tests", "quill");
        assertRouterChoice(router, "implementations", "find_implementations", "quill");
        assertRouterChoice(router, "plan change", "plan_change", "quill");
        assertRouterChoice(router, "verify change", "verify_change", "quill");
        assertRouterChoice(router, "change session", "change_session", "quill");
        assertRouterChoice(router, "build problems", "get_build_problems", "build");
        assertRouterChoice(router, "class source decompile", "get_external_symbol_details", "quill_if_semantic");
        assertRouterChoice(router, "resolve_injection", "list_injection_points", "quill");
        assertRouterChoice(router, "find_references", "find_usages", "quill_if_semantic");
        assertRouterChoice(router, "get_dependency_source", "get_external_symbol_details", "quill");
        assertRouterChoice(router, "inspect_dependency", "get_external_symbol_details", "quill");
        assertRouterChoice(router, "get_external_symbol_details", "get_external_symbol_details", "quill");
        assertRouterChoice(router, "dependency path artifact extension", "get_project_dependencies", "quill");
        for (String query : List.of("event observers", "CDI observers", "transactional observer", "event consumers"))
            assertRouterChoice(router, query, "find_entry_points", "quill");
    }

    @Test
    void namesAgentsGuessedInRecordedRunsLeadToTheToolThatAnswers() throws Exception {
        RouterTools router = new RouterTools(new QuillTools(new ProjectRegistry()));
        var json = new com.fasterxml.jackson.databind.ObjectMapper();
        for (var guess : Map.of("list_observers", "find_entry_points", "event_flow", "find_entry_points",
                "get_injection_points", "list_injection_points", "get_bean_dependencies", "list_injection_points",
                "get_injection_graph", "list_injection_points", "analyze_lifecycle", "trace_state_lifecycle",
                "get_bean_lifecycle", "trace_state_lifecycle", "get_transaction_boundaries", "get_context",
                "get_configuration", "find_configuration_references").entrySet()) {
            assertGuessLeadsTo(router, json, guess.getKey(), guess.getValue());
        }
        // V41 Codex: 26 searches for these names.
        for (var guess : Map.of("get_di_graph", "get_dependencies", "find_cdi_cycles", "find_cycles",
                "resolve_configuration", "find_configuration_references", "get_bean_removal_analysis", "list_beans").entrySet()) {
            JsonNode result = json.readTree(router.search_tools(guess.getKey(), Optional.of(1)));
            assertEquals(guess.getValue(), result.path("guidance").path("recommended_tool").asText(), result::toString);
            assertEquals(guess.getValue(), result.path("tools").get(0).path("name").asText(), result::toString);
        }
        JsonNode observers = json.readTree(router.search_tools("list_observers", Optional.of(1)));
        assertEquals("observer", observers.at("/guidance/suggested_arguments/kind").asText());
        for (String reindex : List.of("reindex", "refresh_index", "index_project")) {
            JsonNode result = json.readTree(router.search_tools(reindex, Optional.of(1)));
            assertTrue(result.path("guidance").path("note").asText().contains("no reindex tool"), result::toString);
            assertEquals(0, result.path("tools").size());
        }
        JsonNode unknown = json.readTree(router.execute_tool("list_observers", Map.of()));
        assertEquals("find_entry_points", unknown.path("did_you_mean").asText(), unknown::toString);
        // V23 CQ-049: Claude called execute_tool("quick_compile"), the scope of a recommended command.
        for (String scope : List.of("quick_compile", "focused", "module_fallback")) {
            JsonNode called = json.readTree(router.execute_tool(scope, Map.of()));
            String note = called.path("note").asText();
            assertTrue(note.contains("verification_plan") && note.contains("argv") && note.contains("shell"), called::toString);
            JsonNode searched = json.readTree(router.search_tools(scope, Optional.of(1)));
            assertTrue(searched.path("guidance").path("note").asText().contains("argv"), searched::toString);
        }
    }

    @Test
    void routerWritesLocalDiscoveryTraceOnlyInDebugMode() throws Exception {
        DebugTrace.configure(true, tempDir);
        RouterTools router = new RouterTools(new QuillTools(new ProjectRegistry()));

        router.search_tools("implementations", Optional.of(5));
        router.execute_tool("search_classes", Map.of());

        String events = Files.readString(
                tempDir.resolve(".quill/debug/quill-debug.jsonl"));
        assertTrue(events.contains("\"operation\":\"router_search\""));
        assertTrue(events.contains("\"event\":\"catalog_searched\""));
        assertTrue(events.contains("\"recommended_tool\":\"find_implementations\""));
        assertTrue(events.contains("\"operation\":\"router_execute\""));
        assertTrue(events.contains("\"tool\":\"search_classes\""));
    }

    private static void assertRouterChoice(RouterTools router, String query,
            String tool, String channel) throws Exception {
        JsonNode result = new com.fasterxml.jackson.databind.ObjectMapper().readTree(
                router.search_tools(query, java.util.Optional.of(5)));
        assertEquals(tool, result.path("guidance").path("recommended_tool").asText(),
                result::toString);
        assertEquals(channel, result.path("guidance").path("recommended_channel").asText());
    }

    @Test
    void routerValidatesDynamicToolArgumentsAndKeepsCatalogSmall() {
        QuillTools quill = new QuillTools(new ProjectRegistry());
        var full = McpToolCatalog.create(
                quill, workers, responses, Duration.ofSeconds(1));
        var router = McpToolCatalog.create(
                quill, workers, responses, Duration.ofSeconds(1),
                McpToolProfile.parse("router"));
        int fullCharacters = catalogCharacters(full);
        int routerCharacters = catalogCharacters(router);
        assertTrue(routerCharacters < fullCharacters / 5,
                () -> "router=" + routerCharacters + ", full=" + fullCharacters);

        AsyncToolSpecification execute = router.stream()
                .filter(tool -> tool.tool().name().equals("execute_tool"))
                .findFirst().orElseThrow();
        @SuppressWarnings("unchecked")
        Map<String, Object> properties = (Map<String, Object>) execute.tool()
                .inputSchema().get("properties");
        assertEquals("object", ((Map<?, ?>) properties.get("arguments")).get("type"));

        McpSchema.CallToolResult result = execute.callHandler()
                .apply(null, new McpSchema.CallToolRequest("execute_tool", Map.of(
                        "name", "search_classes", "arguments", Map.of()), Map.of()))
                .block(Duration.ofSeconds(2));
        assertTrue(Boolean.TRUE.equals(result.isError()));
        assertEquals("Missing required argument: pattern",
                ((JsonNode) result.structuredContent()).path("message").asText());
        assertThrows(IllegalArgumentException.class,
                () -> McpToolProfile.parse("router,git"));
    }

    @Test
    void omitsRepeatedDescriptionsForSelfDescribingArguments() {
        AsyncToolSpecification configuration = McpToolCatalog.create(
                        new QuillTools(new ProjectRegistry()), workers, responses,
                        Duration.ofSeconds(1)).stream()
                .filter(candidate -> candidate.tool().name()
                        .equals("find_configuration_references"))
                .findFirst().orElseThrow();
        @SuppressWarnings("unchecked")
        Map<String, Object> properties = (Map<String, Object>) configuration.tool()
                .inputSchema().get("properties");
        @SuppressWarnings("unchecked")
        Map<String, Object> module = (Map<String, Object>) properties.get("module");
        @SuppressWarnings("unchecked")
        Map<String, Object> key = (Map<String, Object>) properties.get("key");

        assertNull(module.get("description"));
        assertTrue(key.get("description").toString().contains("wildcard"));
        assertFalse(properties.containsKey("project"),
                "A single-project catalog does not advertise the project selector");
        assertFalse(configuration.tool().inputSchema().containsKey("additionalProperties"));
    }

    @Test
    void singleProjectCatalogOmitsWorkspaceToolsAndListsOneDeadCodeTool() {
        Set<String> names = McpToolCatalog.create(new QuillTools(new ProjectRegistry()), workers,
                        responses, Duration.ofSeconds(1)).stream()
                .map(specification -> specification.tool().name())
                .collect(java.util.stream.Collectors.toSet());

        assertFalse(names.contains("find_workspace_usages"));
        assertTrue(names.contains("find_unused"));
        assertFalse(names.contains("find_unused_fields"), "Per-kind tools are callable but unlisted");
    }

    @Test
    void implementationDiscoveryDoesNotExposeAmbiguousOccurrenceFilters() {
        AsyncToolSpecification implementations = McpToolCatalog.create(
                        new QuillTools(new ProjectRegistry()), workers, responses,
                        Duration.ofSeconds(1)).stream()
                .filter(candidate -> candidate.tool().name().equals("find_implementations"))
                .findFirst().orElseThrow();

        String schema = implementations.tool().inputSchema().toString();
        assertTrue(!schema.contains("\"module\""), schema);
        assertTrue(!schema.contains("\"source_set\""), schema);
    }

    @Test
    void optionalStringArraysHaveArraySchemasAndAreNotRequired() {
        AsyncToolSpecification verification = McpToolCatalog.create(
                        new QuillTools(new ProjectRegistry()), workers, responses,
                        Duration.ofSeconds(1)).stream()
                .filter(candidate -> candidate.tool().name().equals("verify_change"))
                .findFirst().orElseThrow();

        @SuppressWarnings("unchecked")
        Map<String, Object> properties = (Map<String, Object>) verification.tool()
                .inputSchema().get("properties");
        @SuppressWarnings("unchecked")
        Map<String, Object> targets = (Map<String, Object>) properties.get("targets");
        @SuppressWarnings("unchecked")
        List<String> required = (List<String>) verification.tool().inputSchema()
                .getOrDefault("required", List.of());
        assertEquals("array", targets.get("type"));
        assertEquals(Map.of("type", "string"), targets.get("items"));
        assertFalse(required.contains("targets"));
    }

    @Test
    void unconfiguredQuillProjectIsAnMcpToolError() {
        QuillTools tools = new QuillTools(new ProjectRegistry());
        AsyncToolSpecification overview = McpToolCatalog.create(
                        tools, workers, responses, Duration.ofSeconds(1))
                .stream().filter(candidate -> candidate.tool().name().equals("get_overview"))
                .findFirst().orElseThrow();

        McpSchema.CallToolResult result = overview.callHandler()
                .apply(null, new McpSchema.CallToolRequest(
                        "get_overview", Map.of(), Map.of()))
                .block(Duration.ofSeconds(2));

        assertTrue(Boolean.TRUE.equals(result.isError()));
        assertTrue(((McpSchema.TextContent) result.content().getFirst()).text().contains("No projects configured"),
                "clients that ignore structured content must still see the failure");
        assertTrue(((JsonNode) result.structuredContent()).path("message").asText()
                .contains("No projects configured"));
    }

    @Test
    void stdioServerStopsAndCancelsActiveToolWhenClientDisconnects() throws Exception {
        BlockingTools tools = new BlockingTools();
        PipedInputStream serverInput = new PipedInputStream();
        PipedOutputStream clientOutput = new PipedOutputStream(serverInput);
        ByteArrayOutputStream serverOutput = new ByteArrayOutputStream();
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread server = Thread.startVirtualThread(() -> {
            try {
                McpStdioServer.start(tools, BlockingTools.class, serverInput, serverOutput,
                        Duration.ofSeconds(30));
            } catch (Throwable throwable) {
                failure.set(throwable);
            }
        });

        try (BufferedWriter client = new BufferedWriter(new OutputStreamWriter(
                clientOutput, StandardCharsets.UTF_8))) {
            client.write("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\","
                    + "\"params\":{\"protocolVersion\":\"2025-06-18\",\"capabilities\":{},"
                    + "\"clientInfo\":{\"name\":\"disconnect-test\",\"version\":\"1\"}}}");
            client.newLine();
            client.write("{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\","
                    + "\"params\":{}}");
            client.newLine();
            client.write("{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/call\","
                    + "\"params\":{\"name\":\"block\",\"arguments\":{}}}");
            client.newLine();
            client.flush();
            assertTrue(tools.started.await(2, TimeUnit.SECONDS));
        }

        server.join(TimeUnit.SECONDS.toMillis(2));

        assertTrue(!server.isAlive(), "Server must stop promptly after client EOF");
        assertTrue(tools.interrupted.await(1, TimeUnit.SECONDS),
                "Server shutdown must interrupt the active tool");
        assertNull(failure.get(), () -> "Server shutdown failed: " + failure.get());
    }

    private AsyncToolSpecification specification(BlockingTools tools, Duration timeout) {
        return specification(tools, timeout, "block");
    }

    private AsyncToolSpecification specification(
            BlockingTools tools, Duration timeout, String name) {
        return McpToolCatalog.create(
                        tools, BlockingTools.class, workers, responses, timeout)
                .stream()
                .filter(candidate -> candidate.tool().name().equals(name))
                .findFirst()
                .orElseThrow();
    }

    private McpSchema.CallToolResult call(
            ValidationTools tools, String name, Map<String, Object> arguments) {
        AsyncToolSpecification specification = McpToolCatalog.create(
                        tools, ValidationTools.class, workers, responses, Duration.ofSeconds(1))
                .stream().filter(candidate -> candidate.tool().name().equals(name))
                .findFirst().orElseThrow();
        return specification.callHandler()
                .apply(null, new McpSchema.CallToolRequest(name, arguments, Map.of()))
                .block(Duration.ofSeconds(2));
    }

    private static String text(McpSchema.CallToolResult result) {
        return ((McpSchema.TextContent) result.content().getFirst()).text();
    }

    private static int catalogCharacters(java.util.List<AsyncToolSpecification> tools) {
        return tools.stream()
                .mapToInt(specification -> specification.tool().description().length()
                        + specification.tool().inputSchema().toString().length())
                .sum();
    }

    static final class BlockingTools {
        final CountDownLatch started = new CountDownLatch(1);
        final CountDownLatch interrupted = new CountDownLatch(1);

        @Tool(description = "Blocks until cancelled")
        public String block() {
            started.countDown();
            try {
                Thread.sleep(TimeUnit.MINUTES.toMillis(5));
                return "completed";
            } catch (InterruptedException interruptedException) {
                interrupted.countDown();
                Thread.currentThread().interrupt();
                return "cancelled";
            }
        }

        @Tool(description = "Completes immediately")
        public String quick() {
            return "completed";
        }
    }

    @Test
    void usageAliasesPreserveCanonicalSelector() throws Exception {
        var tools = new SelectorAliasTools();
        var method = SelectorAliasTools.class.getDeclaredMethod("find_usages", String.class);
        for (String alias : List.of("symbol", "class_name")) {
            var result = McpToolCatalog.invokeMethod(tools, method, Map.of(alias, "example.Service#run()"));
            assertFalse(result.error());
            assertEquals("example.Service#run()", result.text());
        }
    }

    /** V22 CQ-045: Codex guessed class_name, target, method_name and direction=callers; six calls failed. */
    @Test
    void commonlyGuessedArgumentNamesReachTheParameterTheyMean() throws Exception {
        var tools = new GuessedArgumentTools();
        var trace = GuessedArgumentTools.class.getDeclaredMethod("trace_state_lifecycle", String.class);
        var context = GuessedArgumentTools.class.getDeclaredMethod("get_context", List.class);
        var external = GuessedArgumentTools.class.getDeclaredMethod("get_external_symbol_details", String.class);
        var hierarchy = GuessedArgumentTools.class.getDeclaredMethod("get_call_hierarchy", String.class, Optional.class, Optional.class);

        assertEquals("p.Cache", McpToolCatalog.invokeMethod(tools, trace, Map.of("class_name", "p.Cache")).text());
        assertEquals("p.Factory", McpToolCatalog.invokeMethod(tools, context, Map.of("class_name", "p.Factory")).text());
        assertEquals("p.Factory", McpToolCatalog.invokeMethod(tools, context, Map.of("target", "p.Factory")).text());
        assertEquals("jakarta.enterprise.context.RequestScoped",
                McpToolCatalog.invokeMethod(tools, external, Map.of("target", "jakarta.enterprise.context.RequestScoped")).text());
        assertEquals("p.Authorizer#buildIdentity:inbound", McpToolCatalog.invokeMethod(tools, hierarchy,
                Map.of("class_name", "p.Authorizer", "method_name", "buildIdentity", "direction", "callers")).text());
        assertEquals("p.Authorizer#:outbound",
                McpToolCatalog.invokeMethod(tools, hierarchy, Map.of("target", "p.Authorizer", "direction", "callees")).text());

        // V41: Codex sent depth and property, Claude an HTML-escaped <init>.
        var depth = GuessedArgumentTools.class.getDeclaredMethod("find_impacted_tests", String.class, Optional.class, Optional.class);
        assertEquals("p.A:4:<init>", McpToolCatalog.invokeMethod(tools, depth,
                Map.of("target", "p.A", "depth", 4, "method", "&lt;init&gt;")).text());
        var key = GuessedArgumentTools.class.getDeclaredMethod("find_configuration_references", Optional.class);
        assertEquals("a.b", McpToolCatalog.invokeMethod(tools, key, Map.of("property", "a.b")).text());

        var both = McpToolCatalog.invokeMethod(tools, trace, Map.of("class_name", "p.A", "target", "p.B"));
        assertTrue(both.error(), "Two selectors stay ambiguous: " + both.text());
    }

    /** V24 and V25 CQ-049: Claude passed change_session's session_id to verify_change in three of six sessions. */
    @Test
    void verifyChangeTakesTheSessionIdOfAChangeSessionAsNothingToNarrow() throws Exception {
        var tools = new GuessedArgumentTools();
        var verify = GuessedArgumentTools.class.getDeclaredMethod("verify_change", Optional.class);
        var invocation = McpToolCatalog.invokeMethod(tools, verify, Map.of("session_id", "9a8dba88b668bd84b164de56"));
        assertFalse(invocation.error(), invocation.text());
        assertEquals("inferred", invocation.text());
    }

    @Test
    void beanAndInjectionAliasesPreserveClassSelector() throws Exception {
        var tools = new SelectorAliasTools();
        for (var entry : Map.of("list_beans", "type", "list_injection_points", "class_name").entrySet()) {
            var method = SelectorAliasTools.class.getDeclaredMethod(entry.getKey(), String.class);
            var result = McpToolCatalog.invokeMethod(tools, method, Map.of(entry.getValue(), "example.Service"));
            assertFalse(result.error());
            assertEquals("example.Service", result.text());
        }
    }

    @Test
    void selectorAliasesRejectConflictsAndUnrelatedArguments() throws Exception {
        var tools = new SelectorAliasTools();
        var method = SelectorAliasTools.class.getDeclaredMethod("find_usages", String.class);
        for (var args : List.of(Map.<String,Object>of("symbol", "A", "target", "B"),
                Map.<String,Object>of("symbol", "A", "class_name", "B"),
                Map.<String,Object>of("target", "A", "unexpected", true))) {
            assertTrue(McpToolCatalog.invokeMethod(tools, method, args).error());
        }
    }

    static final class SelectorAliasTools {
        @Tool(description = "Usage selector") public String find_usages(String target) { return target; }
        @Tool(description = "Bean selector") public String list_beans(String class_name) { return class_name; }
        @Tool(description = "Injection selector") public String list_injection_points(String target) { return target; }
    }

    static final class GuessedArgumentTools {
        @Tool(description = "Single selector") public String trace_state_lifecycle(String target) { return target; }
        @Tool(description = "Verify") public String verify_change(Optional<List<String>> targets) { return targets.map(String::valueOf).orElse("inferred"); }
        @Tool(description = "Many selectors") public String get_context(List<String> targets) { return String.join(",", targets); }
        @Tool(description = "External selector") public String get_external_symbol_details(String class_name) { return class_name; }
        @Tool(description = "Depth") public String find_impacted_tests(String target, Optional<Integer> max_depth, Optional<String> method) {
            return target + ":" + max_depth.map(String::valueOf).orElse("") + ":" + method.orElse("");
        }
        @Tool(description = "Key") public String find_configuration_references(Optional<String> key) { return key.orElse(""); }
        @Tool(description = "Hierarchy")
        public String get_call_hierarchy(String target, Optional<String> method,
                @ToolArg(description = "Direction", allowed = {"inbound", "outbound", "both"}) Optional<String> direction) {
            return target + "#" + method.orElse("") + ":" + direction.orElse("");
        }
    }

    static final class ValidationTools {
        int invocations;

        @Tool(description = "Validates arguments")
        public String validate(
                @ToolArg(description = "Required target",
                        allowed = {"OrderService", "missing"}) String target,
                @ToolArg(description = "Optional switch") Optional<Boolean> enabled,
                @ToolArg(description = "Optional limit") Optional<Integer> limit) {
            invocations++;
            if (target.equals("missing")) return "{\"error\":\"target not found\"}";
            return "{\"target\":\"" + target + "\"}";
        }
    }

    private static JsonNode stated(StatedLimitations stated, JsonNode expected, String tool) throws Exception {
        if ("execute_tool".equals(tool)) return expected;
        return new com.fasterxml.jackson.databind.ObjectMapper().readTree(stated.stateOnce(expected.toString()));
    }

    private static JsonNode compacted(JsonNode expected, String tool) throws Exception {
        if ("execute_tool".equals(tool)) return expected;
        return new com.fasterxml.jackson.databind.ObjectMapper().readTree(ResponseCompaction.apply(expected.toString(), tool, Map.of()));
    }

    @Test
    void routedResponseIsNotCompactedAgainUnderTheRouterName() throws Exception {
        var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        String rule = "a long rule repeated in every item";
        String routed = "{\"symbols\":[{\"name\":\"a\",\"symbol_id\":\"s1\",\"rule\":\"" + rule + "\"},"
                + "{\"name\":\"b\",\"symbol_id\":\"s2\",\"rule\":\"" + rule + "\"},{\"name\":\"c\",\"symbol_id\":\"s3\",\"rule\":\"" + rule + "\"}]}";
        var invocation = McpToolCatalog.invokeMethod(new RoutedTools(routed),
                RoutedTools.class.getMethod("execute_tool", String.class), Map.of("name", "change_session"));
        assertEquals(mapper.readTree(routed), mapper.readTree(invocation.text()));
    }

    static final class RoutedTools {
        private final String response;
        RoutedTools(String response) { this.response = response; }
        @Tool(description = "Router", structured = true)
        public String execute_tool(@ToolArg(description = "Tool name") String name) { return response; }
    }

    @Test
    void nativeGraphSerializationPoolsOnlyGraphResultsAndRoutedGraphs() throws Exception {
        var catalog = McpToolCatalog.create(new GraphTools(), GraphTools.class, workers, responses,
                Duration.ofSeconds(2));
        // The server states each caveat once, so expectations pass through the same record in call order.
        var stated = new StatedLimitations();
        for (var specification : catalog) {
            String name = specification.tool().name();
            var arguments = "execute_tool".equals(name)
                    ? Map.<String,Object>of("name", "get_call_hierarchy") : Map.<String,Object>of();
            var result = specification.callHandler().apply(null,
                    new McpSchema.CallToolRequest(name, arguments, Map.of())).block(Duration.ofSeconds(3));
            JsonNode data = (JsonNode) result.structuredContent();
            assertFalse(Boolean.TRUE.equals(result.isError()));
            if ("other_query".equals(name)) assertEquals(stated(stated, compacted(GraphMetadataTest.graph(), name), name), data);
            else {
                assertTrue(data.has("shared_metadata"));
                assertEquals(stated(stated, compacted("get_context".equals(name) ? new com.fasterxml.jackson.databind.ObjectMapper().createObjectNode().set("context",GraphMetadataTest.graph()) : GraphMetadataTest.graph(), name), name), GraphMetadataTest.expand(data.toString()));
            }
        }
    }

    static final class GraphTools {
        @Tool(description = "Graph", structured = true)
        public String get_call_hierarchy() { return GraphMetadataTest.graph().toString(); }
        @Tool(description = "Composed context", structured = true)
        public String get_context() { return new com.fasterxml.jackson.databind.ObjectMapper().createObjectNode().set("context",GraphMetadataTest.graph()).toString(); }
        @Tool(description = "Other", structured = true)
        public String other_query() { return GraphMetadataTest.graph().toString(); }
        @Tool(description = "Router", structured = true)
        public String execute_tool(@ToolArg(description = "Tool name") String name) {
            return GraphMetadataTest.graph().toString();
        }
    }

    /** A path from a linked worktree reaches the tool as the indexed checkout's path, and the answer says so. */
    @Test
    void aWorktreePathReachesTheToolAsTheIndexedCheckoutsPath(@org.junit.jupiter.api.io.TempDir java.nio.file.Path temp)
            throws Exception {
        var main = java.nio.file.Files.createDirectories(temp.resolve("main")).toRealPath();
        java.nio.file.Files.createDirectories(main.resolve("src/demo"));
        java.nio.file.Files.writeString(main.resolve("src/demo/A.java"), "package demo; class A {}\n");
        git(main, "init", "-q");
        git(main, "add", ".");
        git(main, "-c", "user.name=Fixture", "-c", "user.email=fixture@example.test", "commit", "-q", "-m", "first");
        var worktree = temp.resolve("scratch/task");
        java.nio.file.Files.createDirectories(worktree.getParent());
        git(main, "worktree", "add", "-q", "--detach", worktree.toString());
        worktree = worktree.toRealPath();

        var specification = McpToolCatalog.create(
                        new WorktreeTools(main), WorktreeTools.class, workers, responses, Duration.ofSeconds(5))
                .stream().filter(candidate -> candidate.tool().name().equals("echo_target"))
                .findFirst().orElseThrow();
        var result = specification.callHandler()
                .apply(null, new McpSchema.CallToolRequest(
                        "echo_target", Map.of("target", worktree.resolve("src/demo/A.java").toString()), Map.of()))
                .block(Duration.ofSeconds(10));

        JsonNode answer = new com.fasterxml.jackson.databind.ObjectMapper().valueToTree(result.structuredContent());
        assertEquals(main.resolve("src/demo/A.java").toString(), answer.path("target").asText(), answer.toString());
        assertEquals(main.toString(), answer.path("_meta").path("served_checkout").asText(), answer.toString());
        assertEquals(worktree.toString(), answer.path("_meta").path("caller_checkout").asText(), answer.toString());
    }

    private static void git(java.nio.file.Path directory, String... arguments) throws Exception {
        var command = new java.util.ArrayList<String>(List.of("git"));
        command.addAll(List.of(arguments));
        Process process = new ProcessBuilder(command).directory(directory.toFile()).redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes());
        assertEquals(0, process.waitFor(), output);
    }

    static final class WorktreeTools implements org.treblereel.mcp.mcp.support.ProjectRootsSource {
        private final java.nio.file.Path root;

        WorktreeTools(java.nio.file.Path root) {
            this.root = root;
        }

        @Override
        public List<java.nio.file.Path> projectRoots() {
            return List.of(root);
        }

        @Tool(description = "Returns the target it was given", structured = true)
        public String echo_target(@ToolArg(description = "Required target") String target) {
            return "{\"target\":\"" + target + "\",\"_meta\":{\"indexed_commit\":\"abc\"}}";
        }
    }

    static final class StructuredTools {
        @Tool(description = "Returns structured data", structured = true)
        public String structured(@ToolArg(description = "Required target") String target) {
            return "{\"target\":\"" + target + "\"}";
        }
    }

    private static void assertGuessLeadsTo(RouterTools router, com.fasterxml.jackson.databind.ObjectMapper json, String guess, String tool) throws Exception {
        JsonNode result = json.readTree(router.search_tools(guess, Optional.of(1)));
        assertEquals(tool, result.path("guidance").path("recommended_tool").asText(), result::toString);
        assertEquals(tool, result.path("tools").get(0).path("name").asText(), result::toString);
    }
}

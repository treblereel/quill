package org.treblereel.mcp.mcp.tools;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.treblereel.mcp.db.IndexFixture;
import org.treblereel.mcp.db.QuillDatabase;
import org.treblereel.mcp.diagnostics.DebugTrace;
import org.treblereel.mcp.mcp.project.ProjectRegistry;
import org.treblereel.mcp.mcp.semantic.SymbolContract;
import org.treblereel.mcp.model.ExternalBeanRecord;
import org.treblereel.mcp.workspace.WorkspaceManifestStore;
import org.treblereel.mcp.workspace.WorkspaceProjectScope;

class WorkspaceToolQueriesTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    @TempDir Path workspace;
    private QuillTools tools;
    private ProjectRegistry registry;

    @BeforeEach
    void setUp() throws Exception {
        WorkspaceManifestStore.initialize(workspace, 1);
        createRepository("engine", "engine-api", "io.casehub.engine.EngineService", "");
        createRepository(
                "platform",
                "platform-api",
                "io.casehub.platform.PlatformService",
                """
                <dependencies><dependency><groupId>io.casehub</groupId>
                  <artifactId>engine-api</artifactId><version>1.0</version>
                </dependency></dependencies>
                """);
        var platform = QuillDatabase.create(workspace.resolve("platform/.quill/platform-index.db"));
        platform.useHandle(
                handle -> {
                    handle.execute(
                            """
                    INSERT INTO classes(class_name, kind, source_file, is_bean, origin, module, source_set)
                    VALUES ('io.casehub.engine.EngineService', 'CLASS', NULL, 0,
                            'dependency', '.', 'main')
                    """);
                    handle.execute(
                            """
                    INSERT INTO dependencies(from_class_id, to_class_id, kind, evidence_lines)
                    VALUES (1, 2, 'CONSTRUCTS', '[21]')
                    """);
                });
        registry = new ProjectRegistry(new WorkspaceProjectScope(workspace));
        tools = new QuillTools(registry);
    }

    @Test
    void compactOverviewPagesInventoryAndProvidesFullDetailRequests() throws Exception {
        JsonNode first = compact(1, 0);
        assertEquals("compact", first.path("view").asText());
        assertEquals(2, first.path("total").asInt());
        assertEquals(1, first.path("showing").asInt());
        assertTrue(first.path("has_more").asBoolean());
        assertEquals(1, first.path("next_page_request").path("arguments").path("offset").asInt());
        JsonNode project = first.path("projects").get(0);
        assertEquals("engine", project.path("name").asText());
        assertTrue(project.path("indexed").asBoolean());
        assertEquals(1, project.path("indexed_classes").asInt());
        assertEquals("unknown", project.path("framework").asText());
        assertTrue(project.path("freshness").isTextual(), project.toString());
        assertFalse(project.has("architecture_hubs"));
        // casehub (Codex, 2026-11): the compact overview was asked ten times in one session, 9-40K
        // each, to find a project again. A row says what the project is; the request for its
        // details and the way to find which project holds a class are stated once.
        assertFalse(project.has("details_request"), project.toString());
        assertFalse(project.has("relative_path"), "Same as the name");
        assertTrue(project.toString().length() < 200, project.toString());
        assertEquals("<name>", first.at("/details_request/arguments/project").asText());
        assertEquals("resolve_workspace_entity", first.at("/find_project_of/tool").asText());
        JsonNode last = compact(1, 1);
        assertEquals("platform", last.path("projects").get(0).path("name").asText());
        assertFalse(last.path("has_more").asBoolean());
        assertFalse(last.has("next_page_request"));
        assertTrue(compact(1, Integer.MAX_VALUE).path("projects").isEmpty());
    }

    @Test
    void compactOverviewIncludesUnbuiltProjectsWithoutInventingCounts() throws Exception {
        Path root = Files.createDirectories(workspace.resolve("unbuilt"));
        Files.createDirectories(root.resolve(".git"));
        Files.writeString(
                root.resolve("pom.xml"),
                "<project><modelVersion>4.0.0</modelVersion><groupId>test</groupId><artifactId>unbuilt</artifactId><version>1</version></project>");
        tools = new QuillTools(new ProjectRegistry(new WorkspaceProjectScope(workspace)));
        JsonNode result = compact(20, 0);
        assertEquals(3, result.path("total").asInt());
        JsonNode unbuilt = result.path("projects").get(2);
        assertEquals("unbuilt", unbuilt.path("name").asText());
        assertEquals("build_required", unbuilt.path("status").asText());
        assertFalse(unbuilt.has("indexed_classes"));
        assertFalse(unbuilt.has("framework"));
        assertFalse(unbuilt.has("verification_plan"));
        assertFalse(unbuilt.has("diagnostics"));
        assertEquals("get_overview", result.path("details_request").path("tool").asText());
        assertEquals("full", result.at("/details_request/arguments/view").asText());
        assertEquals("classes_missing", unbuilt.path("reason").asText());
        // What a status asks of the user is said once for all projects with it.
        assertFalse(unbuilt.has("recommended_action"), unbuilt.toString());
        assertTrue(result.at("/status_actions/build_required").isTextual(), result.toString());
        assertFalse(Files.exists(root.resolve("target")));
    }

    @Test
    void compactOverviewRequiresWorkspaceAndRejectsConflictingArguments() throws Exception {
        QuillTools single = new QuillTools(new ProjectRegistry());
        JsonNode result =
                single.get_overview(
                        Optional.empty(),
                        Optional.empty(),
                        Optional.of("compact"),
                        Optional.empty(),
                        Optional.empty());
        assertEquals("WORKSPACE_MODE_REQUIRED", result.path("error_code").asText());
        assertTrue(result.path("retryable").asBoolean());
        assertEquals("single_project", result.path("server_mode").asText());
        assertEquals("get_overview", result.path("retry_with").path("tool").asText());
        assertEquals("full", result.path("retry_with").path("arguments").path("view").asText());
        assertTrue(
                tools.get_overview(
                                Optional.of(true),
                                Optional.empty(),
                                Optional.of("compact"),
                                Optional.empty(),
                                Optional.empty())
                        .has("error"));
        assertTrue(
                tools.get_overview(
                                Optional.empty(),
                                Optional.of("engine"),
                                Optional.of("compact"),
                                Optional.empty(),
                                Optional.empty())
                        .has("error"));
        assertTrue(
                tools.get_overview(
                                Optional.empty(),
                                Optional.empty(),
                                Optional.of("full"),
                                Optional.of(1),
                                Optional.empty())
                        .has("error"));
    }

    private JsonNode compact(int limit, int offset) throws Exception {
        return tools.get_overview(
                Optional.empty(),
                Optional.empty(),
                Optional.of("compact"),
                Optional.of(limit),
                Optional.of(offset));
    }

    @Test
    void singleProjectCompactRetryPreservesFullOverviewWithoutReconfiguration() throws Exception {
        ProjectRegistry singleRegistry = new ProjectRegistry();
        singleRegistry.register(workspace.resolve("engine"));
        QuillTools single = new QuillTools(singleRegistry);
        JsonNode failed =
                single.get_overview(
                        Optional.empty(),
                        Optional.empty(),
                        Optional.of("compact"),
                        Optional.of(20),
                        Optional.of(0));
        JsonNode arguments = failed.path("retry_with").path("arguments");
        assertTrue(failed.path("retryable").asBoolean());
        assertFalse(arguments.has("limit"));
        assertFalse(arguments.has("offset"));
        JsonNode retried =
                single.get_overview(
                        Optional.empty(),
                        Optional.empty(),
                        Optional.of(arguments.path("view").asText()),
                        Optional.empty(),
                        Optional.empty());
        assertTrue(retried.has("architecture_hubs"));
        assertEquals(1, retried.path("project").path("classes").asInt());
        assertFalse(retried.has("error_code"));
        assertFalse(single.workspaceMode());
        assertTrue(tools.workspaceMode());
    }

    @Test
    void legacyOverviewStillReturnsFullProjectEvidence() throws Exception {
        JsonNode legacy = tools.get_overview(Optional.of(false), Optional.empty());
        JsonNode explicit =
                tools.get_overview(
                        Optional.of(false),
                        Optional.empty(),
                        Optional.of("full"),
                        Optional.empty(),
                        Optional.empty());
        assertEquals(legacy, explicit);
        assertEquals(2, legacy.path("projects").size());
        assertTrue(legacy.path("projects").get(0).path("data").has("architecture_hubs"));
    }

    @Test
    void listsIndexedRepositoriesAndModuleCoordinates() throws Exception {
        JsonNode result =
                tools.list_workspace_repositories(
                        Optional.of(true), Optional.empty(), Optional.empty());

        assertEquals(2, result.path("total").asInt());
        assertEquals(2, result.path("repositories").size());
        assertTrue(result.path("repositories").get(0).path("indexed").asBoolean());
        assertTrue(result.path("repositories").get(0).path("modules").isArray());
    }

    @Test
    void returnsCrossRepositoryDependencyEdges() throws Exception {
        JsonNode result =
                tools.get_workspace_dependencies(
                        Optional.of("platform"),
                        Optional.of("providers"),
                        Optional.of(true),
                        Optional.empty(),
                        Optional.empty());

        assertEquals(1, result.path("total").asInt());
        JsonNode edge = result.path("dependencies").get(0);
        assertEquals("platform", edge.path("consumerRepository").asText());
        assertEquals("engine", edge.path("providerRepository").asText());
        assertEquals("local_provider_binary_unresolved", edge.path("status").asText());
    }

    @Test
    void resolvesCoordinatesAndClassesToRepositoryCandidates() throws Exception {
        JsonNode coordinate = tools.resolve_workspace_entity("io.casehub:engine-api");
        JsonNode className = tools.resolve_workspace_entity("io.casehub.engine.EngineService");

        assertEquals("resolved", coordinate.path("resolution").asText());
        assertEquals("engine", coordinate.path("candidates").get(0).path("repository").asText());
        assertEquals("resolved", className.path("resolution").asText());
        assertEquals("class", className.path("candidates").get(0).path("kind").asText());
        assertEquals("engine", className.path("candidates").get(0).path("repository").asText());
    }

    @Test
    void enrichesDependencyBeansWithWorkspaceProvider() throws Exception {
        var platform =
                QuillDatabase.openWritable(workspace.resolve("platform/.quill/platform-index.db"));
        IndexFixture.writeExternalBeans(
                platform,
                List.of(
                        new ExternalBeanRecord(
                                1,
                                "io.casehub.engine.RemoteEngineBean",
                                "CLASS",
                                "@ApplicationScoped",
                                List.of("@Default"),
                                List.of(),
                                false,
                                false,
                                null,
                                List.of(),
                                null,
                                List.of("io.casehub.engine.RemoteEngineBean"),
                                "cdi",
                                "io.casehub:engine-api:1.0",
                                "/tmp/engine-api-1.0.jar",
                                List.of())));

        JsonNode result =
                tools.list_beans(
                        Optional.of("RemoteEngineBean"),
                        Optional.empty(),
                        Optional.empty(),
                        Optional.empty(),
                        Optional.empty(),
                        Optional.empty(),
                        Optional.empty(),
                        Optional.of("dependency"),
                        Optional.empty(),
                        Optional.empty(),
                        Optional.of("platform"));

        JsonNode bean = result.path("beans").get(0);
        assertEquals("engine", bean.path("provider_repository").asText());
        assertEquals("build_required", bean.path("provider_status").asText());
        assertEquals(".", bean.path("provider_module").asText());
        assertTrue(result.path("workspace_provider_resolution").path("complete").asBoolean());
        assertFalse(
                result.path("workspace_provider_resolution")
                        .path("additional_workspace_lookup_required")
                        .asBoolean(true));
        assertEquals(
                "engine",
                result.path("workspace_provider_resolution")
                        .path("providers")
                        .get(0)
                        .path("repository")
                        .asText());
    }

    @Test
    void enrichesProjectArtifactsWithWorkspaceProviderAndReadiness() throws Exception {
        String response =
                """
                {"dependencies":[{"id":"io.casehub:engine-api:1.0",
                  "used_by_modules":["."]}]}
                """;

        JsonNode result =
                new WorkspaceToolQueries(registry)
                        .enrichProjectDependencies(
                                (ObjectNode) JSON.readTree(response), "platform");

        JsonNode resolution = result.path("dependencies").get(0).path("workspace_resolution");
        assertEquals("resolved", resolution.path("status").asText());
        assertEquals("engine", resolution.path("provider_repository").asText());
        assertEquals(".", resolution.path("provider_module").asText());
        assertEquals("build_required", resolution.path("provider_index_status").asText());
        assertEquals(
                "declared_dependency",
                resolution.path("candidates").get(0).path("evidence").asText());
        assertEquals(
                1,
                result.path("workspace_provider_resolution")
                        .path("mapped_dependency_count")
                        .asInt());
    }

    @Test
    void workspaceToolsAreExplicitInSingleProjectMode() throws Exception {
        JsonNode result =
                new QuillTools(new ProjectRegistry())
                        .list_workspace_repositories(
                                Optional.empty(), Optional.empty(), Optional.empty());

        assertEquals("workspace_mode_required", result.path("error").asText());
        assertFalse(result.path("message").asText().isBlank());
    }

    @Test
    void selectedRepositoryReportsItsIndexProblemInsteadOfNotFound() throws Exception {
        Path isolated = Files.createDirectories(workspace.resolve("missing-index-workspace"));
        WorkspaceManifestStore.initialize(isolated, 1);
        Path repository = Files.createDirectories(isolated.resolve("broken"));
        Files.createDirectories(repository.resolve(".git"));
        Files.writeString(
                repository.resolve("pom.xml"),
                """
                <project><modelVersion>4.0.0</modelVersion>
                  <groupId>org.acme</groupId><artifactId>broken</artifactId><version>1</version>
                </project>
                """);
        QuillTools isolatedTools =
                new QuillTools(new ProjectRegistry(new WorkspaceProjectScope(isolated)));

        JsonNode result = isolatedTools.get_overview(Optional.of(false), Optional.of("broken"));

        assertEquals("build_required", result.path("error").asText(), result.toString());
        assertEquals("build_required", result.path("status").asText());
        assertEquals("broken", result.path("project").asText());
        assertEquals("maven", result.path("build_system").asText());
        assertEquals("mcp_client", result.path("decision_owner").asText());
        assertFalse(result.path("build_was_started").asBoolean(true));
        assertEquals("classes_missing", result.path("reason").asText());
        assertEquals("build", result.path("action").asText());
        assertTrue(result.path("recommended_action").asText().contains("quick_compile"));
        assertEquals(
                "quick_compile",
                result.path("verification_plan").path("commands").get(0).path("scope").asText());
    }

    @Test
    void repositoryCatalogExposesBuildRequiredState() throws Exception {
        Path repository = Files.createDirectories(workspace.resolve("unbuilt"));
        Files.createDirectories(repository.resolve(".git"));
        Files.writeString(
                repository.resolve("pom.xml"),
                """
                <project><modelVersion>4.0.0</modelVersion>
                  <groupId>org.acme</groupId><artifactId>unbuilt</artifactId><version>1</version>
                </project>
                """);

        QuillTools refreshed =
                new QuillTools(new ProjectRegistry(new WorkspaceProjectScope(workspace)));
        JsonNode result =
                refreshed.list_workspace_repositories(
                        Optional.empty(), Optional.of(10), Optional.empty());
        JsonNode unbuilt =
                java.util.stream.StreamSupport.stream(
                                result.path("repositories").spliterator(), false)
                        .filter(node -> "unbuilt".equals(node.path("name").asText()))
                        .findFirst()
                        .orElseThrow();

        assertEquals("build_required", unbuilt.path("status").asText());
        assertEquals("mcp_client", unbuilt.path("availability").path("decision_owner").asText());
        assertFalse(unbuilt.path("availability").path("build_was_started").asBoolean(true));
    }

    @Test
    void findsUsagesOnlyInRepositoriesDependingOnTheProvider() throws Exception {
        JsonNode result =
                tools.find_workspace_usages(
                        "io.casehub.engine.EngineService",
                        Optional.of("engine"),
                        Optional.empty(),
                        Optional.empty(),
                        Optional.empty(),
                        Optional.empty());

        assertEquals("engine", result.path("provider").path("repository").asText());
        assertEquals("io.casehub:engine-api", result.path("provider").path("coordinate").asText());
        assertEquals(1, result.path("candidate_consumer_count").asInt());
        assertEquals(1, result.path("queried_consumer_count").asInt());
        assertEquals(0, result.path("unavailable_consumer_count").asInt());
        assertEquals(1, result.path("total").asInt());
        JsonNode consumer = result.path("consumers").get(0);
        assertEquals("platform", consumer.path("repository").asText());
        assertEquals(1, consumer.path("usage").path("usage_group_count").asInt());
        assertEquals(
                "constructor_call",
                consumer.path("usage").path("usages").get(0).path("usage_kind").asText());
    }

    @Test
    void findsExactCrossRepositoryMethodOverloadAndCallerEvidence() throws Exception {
        String symbol = installMemberFixture("1.0");
        JsonNode result = memberUsages(symbol, 20);

        assertEquals("member", result.path("granularity").asText(), result.toString());
        assertEquals(symbol, result.path("symbol_id").asText());
        assertEquals("(I)V", result.path("descriptor").asText());
        assertEquals(1, result.path("candidate_consumer_count").asInt());
        assertEquals(1, result.path("resolved_consumer_count").asInt());
        assertEquals(0, result.path("unresolved_consumer_count").asInt());
        assertEquals(1, result.path("total").asInt());
        JsonNode consumer = result.path("consumers").get(0);
        assertEquals("platform", consumer.path("repository").asText());
        assertEquals(".", consumer.path("module").asText());
        assertEquals("main", consumer.path("source_set").asText());
        assertEquals("version_match", consumer.path("version_status").asText());
        JsonNode usage = consumer.path("usage");
        assertEquals(1, usage.path("usage_group_count").asInt());
        assertEquals(2, usage.path("usage_occurrence_count").asInt());
        assertEquals(
                "io.casehub.platform.PlatformService",
                usage.path("usages").get(0).path("class").asText());
        assertEquals("run", usage.path("usages").get(0).path("caller_method").asText());
        assertEquals("()V", usage.path("usages").get(0).path("caller_descriptor").asText());
        assertEquals(33, usage.path("usages").get(0).path("evidence_lines").get(0).asInt());
    }

    @Test
    void findsFieldAccessWithoutConfusingSameNamedFieldsOrDependencyInternalCalls()
            throws Exception {
        installMemberFixture("1.0");
        var engine = QuillDatabase.openWritable(workspace.resolve("engine/.quill/engine-index.db"));
        var platform =
                QuillDatabase.openWritable(workspace.resolve("platform/.quill/platform-index.db"));
        for (var db : List.of(engine, platform))
            db.useHandle(
                    handle -> {
                        int id = db == engine ? 1 : 2;
                        handle.createUpdate(
                                        """
                    INSERT INTO class_members(class_id,kind,name,signature,descriptor,type_name,
                                              parameter_types,modifiers,annotations)
                    VALUES (:id,'FIELD','state','state:int','I','int','[]','public','[]'),
                           (:id,'FIELD','state','state:long','J','long','[]','public','[]')""")
                                .bind("id", id)
                                .execute();
                    });
        platform.useHandle(
                handle -> {
                    handle.execute(
                            """
                    INSERT INTO field_accesses(from_class_id,from_method,from_descriptor,
                        to_class_id,field_name,field_descriptor,access_kind,occurrence_count,evidence_lines)
                    VALUES (1,'run','()V',2,'state','I','read_field',1,'[41]'),
                           (1,'run','()V',2,'state','J','read_field',1,'[42]'),
                           (2,'internal','()V',2,'state','I','read_field',1,'[43]')""");
                });
        var cls =
                engine.withHandle(
                                repositoryHandle1 ->
                                        new org.treblereel.mcp.db.SymbolRepository(
                                                        repositoryHandle1)
                                                .findClassByName("io.casehub.engine.EngineService"))
                        .orElseThrow();
        JsonNode result = memberUsages(SymbolContract.id(cls, "FIELD", "state", "I"), 20);
        JsonNode usage = result.path("consumers").get(0).path("usage");
        assertEquals(1, usage.path("usage_group_count").asInt(), result.toString());
        assertEquals("read", usage.path("usages").get(0).path("usage_kind").asText());
        assertEquals(41, usage.path("usages").get(0).path("evidence_lines").get(0).asInt());
    }

    @Test
    void findsExactConstructorCallsByJvmDescriptor() throws Exception {
        installMemberFixture("1.0");
        var engine = QuillDatabase.openWritable(workspace.resolve("engine/.quill/engine-index.db"));
        var platform =
                QuillDatabase.openWritable(workspace.resolve("platform/.quill/platform-index.db"));
        for (var db : List.of(engine, platform))
            db.useHandle(
                    handle -> {
                        int id = db == engine ? 1 : 2;
                        handle.createUpdate(
                                        """
                    INSERT INTO class_members(class_id,kind,name,signature,descriptor,type_name,
                                              parameter_types,modifiers,annotations)
                    VALUES (:id,'CONSTRUCTOR','<init>','EngineService(int)','(I)V','void',
                            '["int"]','public','[]')""")
                                .bind("id", id)
                                .execute();
                    });
        platform.useHandle(
                handle ->
                        handle.execute(
                                """
                INSERT INTO method_calls(from_class_id,from_method,from_descriptor,to_class_id,
                    to_method,to_descriptor,invocation_kind,occurrence_count,evidence_lines)
                VALUES (1,'create','()V',2,'<init>','(I)V','SPECIAL',1,'[61]')"""));
        var cls =
                engine.withHandle(
                                repositoryHandle2 ->
                                        new org.treblereel.mcp.db.SymbolRepository(
                                                        repositoryHandle2)
                                                .findClassByName("io.casehub.engine.EngineService"))
                        .orElseThrow();
        JsonNode result = memberUsages(SymbolContract.id(cls, "CONSTRUCTOR", "<init>", "(I)V"), 20);
        assertEquals("constructor", result.path("kind").asText(), result.toString());
        assertEquals(1, result.path("total").asInt());
        assertEquals(
                61,
                result.path("consumers")
                        .get(0)
                        .path("usage")
                        .path("usages")
                        .get(0)
                        .path("evidence_lines")
                        .get(0)
                        .asInt());
    }

    @Test
    void completeIndexWithNoMatchingCallsReturnsZeroUsages() throws Exception {
        installMemberFixture("1.0");
        var engine = QuillDatabase.openWritable(workspace.resolve("engine/.quill/engine-index.db"));
        var platform =
                QuillDatabase.openWritable(workspace.resolve("platform/.quill/platform-index.db"));
        for (var db : List.of(engine, platform))
            db.useHandle(
                    handle -> {
                        int id = db == engine ? 1 : 2;
                        handle.createUpdate(
                                        """
                    INSERT INTO class_members(class_id,kind,name,signature,descriptor,type_name,
                                              parameter_types,modifiers,annotations)
                    VALUES (:id,'METHOD','unused','unused():void','()V','void',
                            '[]','public','[]')""")
                                .bind("id", id)
                                .execute();
                    });
        var cls =
                engine.withHandle(
                                repositoryHandle3 ->
                                        new org.treblereel.mcp.db.SymbolRepository(
                                                        repositoryHandle3)
                                                .findClassByName("io.casehub.engine.EngineService"))
                        .orElseThrow();
        JsonNode result = memberUsages(SymbolContract.id(cls, "METHOD", "unused", "()V"), 20);
        assertEquals(0, result.path("total").asInt(), result.toString());
        assertEquals(1, result.path("resolved_consumer_count").asInt());
        assertEquals(0, result.path("unresolved_consumer_count").asInt());
    }

    @Test
    void unknownBinaryVersionNeverClaimsAnExactMemberUsage() throws Exception {
        String symbol = installMemberFixture("2.0");
        JsonNode result = memberUsages(symbol, 20);
        assertEquals(0, result.path("total").asInt(), result.toString());
        assertFalse(result.path("complete").asBoolean(true));
        assertEquals(
                "version_mismatch",
                result.path("unresolved_consumers").get(0).path("status").asText());
        assertEquals(
                "binary_behind_checkout",
                result.path("unresolved_consumers").get(0).path("version_status").asText());
    }

    @Test
    void shadowedBinaryClassIsUnknownEvenWhenProviderVersionMatches() throws Exception {
        String symbol = installMemberFixture("1.0");
        Path shadow = workspace.resolve("cache/other/shadow/1.0/shadow-1.0.jar");
        writeClassJar(shadow);
        Path classpath = workspace.resolve("platform/target/quill-classpath.txt");
        Files.writeString(
                classpath, shadow + java.io.File.pathSeparator + Files.readString(classpath));
        JsonNode result = memberUsages(symbol, 20);
        assertEquals(0, result.path("total").asInt());
        assertEquals(
                "consumer_binary_class_shadowed",
                result.path("unresolved_consumers").get(0).path("status").asText(),
                result.toString());
    }

    @Test
    void classDirectoryAheadOfProviderJarCannotBeReportedAsExactUsage() throws Exception {
        String symbol = installMemberFixture("1.0");
        Path shadow = workspace.resolve("platform/target/shadow-classes");
        Path classFile = shadow.resolve("io/casehub/engine/EngineService.class");
        Files.createDirectories(classFile.getParent());
        Files.write(classFile, new byte[] {0});
        Path classpath = workspace.resolve("platform/target/quill-classpath.txt");
        Files.writeString(
                classpath, shadow + java.io.File.pathSeparator + Files.readString(classpath));
        JsonNode result = memberUsages(symbol, 20);
        assertEquals(
                "consumer_binary_class_shadowed",
                result.path("unresolved_consumers").get(0).path("status").asText(),
                result.toString());
        assertFalse(result.path("complete").asBoolean(true));
    }

    @Test
    void includesTestSourceSetWhenItsClasspathMatchesProviderBinary() throws Exception {
        String symbol = installMemberFixture("1.0");
        Path mainClasspath = workspace.resolve("platform/target/quill-classpath.txt");
        Path testClasspath = workspace.resolve("platform/target/quill-test-classpath.txt");
        Files.writeString(testClasspath, Files.readString(mainClasspath));
        var platform =
                QuillDatabase.openWritable(workspace.resolve("platform/.quill/platform-index.db"));
        platform.useHandle(
                handle -> {
                    handle.execute(
                            """
                    INSERT INTO classes(class_name,kind,origin,module,source_set)
                    VALUES ('io.casehub.platform.PlatformTest','CLASS','source','.','test')""");
                    handle.execute(
                            """
                    INSERT INTO method_calls(from_class_id,from_method,from_descriptor,to_class_id,
                        to_method,to_descriptor,invocation_kind,occurrence_count,evidence_lines)
                    VALUES (3,'testRun','()V',2,'execute','(I)V','VIRTUAL',1,'[53]')""");
                });
        JsonNode result = memberUsages(symbol, 20);
        assertEquals(2, result.path("candidate_consumer_count").asInt(), result.toString());
        assertEquals(2, result.path("total").asInt());
        assertEquals("test", result.path("consumers").get(1).path("source_set").asText());
        assertEquals(
                53,
                result.path("consumers")
                        .get(1)
                        .path("usage")
                        .path("usages")
                        .get(0)
                        .path("evidence_lines")
                        .get(0)
                        .asInt());
    }

    @Test
    void missingTestClasspathMakesTestUsageCoverageUnknown() throws Exception {
        String symbol = installMemberFixture("1.0");
        var platform =
                QuillDatabase.openWritable(workspace.resolve("platform/.quill/platform-index.db"));
        platform.useHandle(
                handle ->
                        handle.execute(
                                """
                INSERT INTO classes(class_name,kind,origin,module,source_set)
                VALUES ('io.casehub.platform.PlatformTest','CLASS','source','.','test')"""));
        JsonNode result = memberUsages(symbol, 20);
        assertEquals(2, result.path("candidate_consumer_count").asInt(), result.toString());
        assertEquals(
                "test", result.path("unresolved_consumers").get(0).path("source_set").asText());
        assertEquals(
                "version_unknown",
                result.path("unresolved_consumers").get(0).path("status").asText());
        assertFalse(result.path("complete").asBoolean(true));
    }

    @Test
    void duplicateIndexedBinaryClassAndMissingClasspathStayUnknown() throws Exception {
        String symbol = installMemberFixture("1.0");
        var platform =
                QuillDatabase.openWritable(workspace.resolve("platform/.quill/platform-index.db"));
        platform.useHandle(
                handle ->
                        handle.execute(
                                """
                INSERT INTO classes(class_name,kind,origin,module,source_set)
                VALUES ('io.casehub.engine.EngineService','CLASS','dependency','.','main')"""));
        JsonNode duplicate = memberUsages(symbol, 20);
        assertEquals(
                "consumer_binary_class_ambiguous",
                duplicate.path("unresolved_consumers").get(0).path("status").asText());
        Files.delete(workspace.resolve("platform/target/quill-classpath.txt"));
        JsonNode missing = memberUsages(symbol, 20);
        assertEquals(
                "version_unknown",
                missing.path("unresolved_consumers").get(0).path("status").asText());
    }

    @Test
    void missingProviderMemberAndMalformedSymbolIdReturnExplicitErrors() throws Exception {
        installMemberFixture("1.0");
        var engine = QuillDatabase.openWritable(workspace.resolve("engine/.quill/engine-index.db"));
        var cls =
                engine.withHandle(
                                repositoryHandle4 ->
                                        new org.treblereel.mcp.db.SymbolRepository(
                                                        repositoryHandle4)
                                                .findClassByName("io.casehub.engine.EngineService"))
                        .orElseThrow();
        JsonNode missing = memberUsages(SymbolContract.id(cls, "METHOD", "missing", "()V"), 20);
        assertEquals("SYMBOL_NOT_FOUND", missing.path("error_code").asText());
        JsonNode malformed = memberUsages("quill:symbol:v2:bad", 20);
        assertEquals("MALFORMED_SYMBOL_ID", malformed.path("error_code").asText());
    }

    @Test
    void incompleteIndexOrMissingBinaryMemberIsUnknownRatherThanNoUsages() throws Exception {
        String symbol = installMemberFixture("1.0");
        var platform =
                QuillDatabase.openWritable(workspace.resolve("platform/.quill/platform-index.db"));
        platform.useHandle(
                handle ->
                        handle.execute(
                                """
                UPDATE metadata SET value='degraded' WHERE key='dependency_index'"""));
        JsonNode incomplete = memberUsages(symbol, 20);
        assertEquals(
                "dependency_index_incomplete",
                incomplete.path("unresolved_consumers").get(0).path("status").asText());
        platform.useHandle(
                handle -> {
                    handle.execute(
                            "UPDATE metadata SET value='complete' WHERE key='dependency_index'");
                    handle.execute(
                            "DELETE FROM class_members WHERE class_id=2 AND descriptor='(I)V'");
                });
        JsonNode missing = memberUsages(symbol, 20);
        assertEquals(
                "consumer_binary_member_missing",
                missing.path("unresolved_consumers").get(0).path("status").asText());
        assertEquals(0, missing.path("total").asInt());
    }

    @Test
    void exactMemberPageReportsTruncationWithoutClaimingCompleteness() throws Exception {
        String symbol = installMemberFixture("1.0");
        var platform =
                QuillDatabase.openWritable(workspace.resolve("platform/.quill/platform-index.db"));
        platform.useHandle(
                handle ->
                        handle.execute(
                                """
                INSERT INTO method_calls(from_class_id,from_method,from_descriptor,to_class_id,
                    to_method,to_descriptor,invocation_kind,occurrence_count,evidence_lines)
                VALUES (1,'other','()V',2,'execute','(I)V','VIRTUAL',1,'[34]')"""));
        JsonNode result = memberUsages(symbol, 1);
        assertEquals(1, result.path("truncated_consumer_count").asInt());
        assertFalse(result.path("complete").asBoolean(true));
        assertEquals(2, result.path("consumers").get(0).path("usage").path("total").asInt());
        assertTrue(result.path("consumers").get(0).path("usage").path("has_more").asBoolean());
        JsonNode continuation = result.path("next_usage_page_request");
        assertEquals("find_workspace_usages", continuation.path("tool").asText());
        assertEquals(1, continuation.path("arguments").path("consumer_offset").asInt());
        JsonNode next =
                tools.find_workspace_usages(
                        symbol,
                        Optional.of("engine"),
                        Optional.empty(),
                        Optional.of(20),
                        Optional.of(1),
                        Optional.of(1),
                        Optional.empty());
        assertEquals(1, next.path("consumers").get(0).path("usage").path("showing").asInt());
        assertFalse(next.path("consumers").get(0).path("usage").path("has_more").asBoolean());
        assertFalse(next.has("next_usage_page_request"));
    }

    private JsonNode memberUsages(String symbol, int consumerLimit) throws Exception {
        return tools.find_workspace_usages(
                symbol,
                Optional.of("engine"),
                Optional.empty(),
                Optional.of(20),
                Optional.of(consumerLimit),
                Optional.empty());
    }

    private String installMemberFixture(String binaryVersion) throws Exception {
        Path jar =
                workspace.resolve(
                        "cache/io/casehub/engine-api/"
                                + binaryVersion
                                + "/engine-api-"
                                + binaryVersion
                                + ".jar");
        writeClassJar(jar);
        Path classpath = workspace.resolve("platform/target/quill-classpath.txt");
        Files.createDirectories(classpath.getParent());
        Files.writeString(classpath, jar.toString());
        var engine = QuillDatabase.openWritable(workspace.resolve("engine/.quill/engine-index.db"));
        engine.useHandle(
                handle -> {
                    handle.execute(
                            "INSERT INTO metadata(key,value) VALUES ('compiled_before_index','true')");
                    handle.execute(
                            """
                INSERT INTO class_members(class_id,kind,name,signature,descriptor,type_name,
                                          parameter_types,modifiers,annotations)
                VALUES (1,'METHOD','execute','execute(int):void','(I)V','void',
                        '["int"]','public','[]'),
                       (1,'METHOD','execute','execute(String):void','(Ljava/lang/String;)V',
                        'void','["java.lang.String"]','public','[]')""");
                });
        var platform =
                QuillDatabase.openWritable(workspace.resolve("platform/.quill/platform-index.db"));
        platform.useHandle(
                handle -> {
                    handle.execute(
                            "INSERT INTO metadata(key,value) VALUES ('dependency_index','complete')");
                    handle.execute(
                            "INSERT INTO metadata(key,value) VALUES ('compiled_before_index','true')");
                    handle.execute(
                            """
                    INSERT INTO class_members(class_id,kind,name,signature,descriptor,type_name,
                                              parameter_types,modifiers,annotations)
                    VALUES (2,'METHOD','execute','execute(int):void','(I)V','void',
                            '["int"]','public','[]'),
                           (2,'METHOD','execute','execute(String):void','(Ljava/lang/String;)V',
                            'void','["java.lang.String"]','public','[]')""");
                    handle.execute(
                            """
                    INSERT INTO method_calls(from_class_id,from_method,from_descriptor,to_class_id,
                        to_method,to_descriptor,invocation_kind,occurrence_count,evidence_lines)
                    VALUES (1,'run','()V',2,'execute','(I)V','VIRTUAL',2,'[33]'),
                           (1,'run','()V',2,'execute','(Ljava/lang/String;)V','VIRTUAL',1,'[35]')""");
                });
        var cls =
                engine.withHandle(
                                repositoryHandle5 ->
                                        new org.treblereel.mcp.db.SymbolRepository(
                                                        repositoryHandle5)
                                                .findClassByName("io.casehub.engine.EngineService"))
                        .orElseThrow();
        return SymbolContract.id(cls, "METHOD", "execute", "(I)V");
    }

    private static void writeClassJar(Path jar) throws Exception {
        Files.createDirectories(jar.getParent());
        try (var archive = new java.util.jar.JarOutputStream(Files.newOutputStream(jar))) {
            archive.putNextEntry(
                    new java.util.jar.JarEntry("io/casehub/engine/EngineService.class"));
            archive.write(new byte[] {0});
            archive.closeEntry();
        }
    }

    @Test
    void boundsUsageDetailsPerConsumerAndReportsTruncation() throws Exception {
        var platform =
                QuillDatabase.openWritable(workspace.resolve("platform/.quill/platform-index.db"));
        platform.useHandle(
                handle -> {
                    handle.execute(
                            """
                    INSERT INTO classes(class_name, kind, source_file, is_bean, module, source_set)
                    VALUES ('io.casehub.platform.FirstCaller', 'CLASS',
                            'src/main/java/io/casehub/platform/FirstCaller.java', 0, '.', 'main'),
                           ('io.casehub.platform.SecondCaller', 'CLASS',
                            'src/main/java/io/casehub/platform/SecondCaller.java', 0, '.', 'main')
                    """);
                    handle.execute(
                            """
                    INSERT INTO dependencies(from_class_id, to_class_id, kind, evidence_lines)
                    SELECT id, 2, 'CALLS', '[33]' FROM classes
                    WHERE class_name IN ('io.casehub.platform.FirstCaller',
                                         'io.casehub.platform.SecondCaller')
                    """);
                });

        JsonNode result =
                tools.find_workspace_usages(
                        "io.casehub.engine.EngineService",
                        Optional.of("engine"),
                        Optional.empty(),
                        Optional.of(20),
                        Optional.of(2),
                        Optional.empty());

        assertEquals(2, result.path("consumer_usage_limit").asInt());
        assertEquals(1, result.path("truncated_consumer_count").asInt());
        assertFalse(result.path("complete").asBoolean(true));
        JsonNode usage = result.path("consumers").get(0).path("usage");
        assertEquals(2, usage.path("showing").asInt());
        assertEquals(3, usage.path("total").asInt());
        assertTrue(usage.path("has_more").asBoolean());
        assertEquals(2, usage.path("next_offset").asInt());
    }

    @Test
    void reportsConsumersThatCannotResolveWorkspaceTarget() throws Exception {
        removePlatformDependencyClass();

        JsonNode result =
                tools.find_workspace_usages(
                        "io.casehub.engine.EngineService",
                        Optional.of("engine"),
                        Optional.empty(),
                        Optional.of(20),
                        Optional.of(5),
                        Optional.empty());

        assertEquals(1, result.path("queried_consumer_count").asInt());
        assertEquals(0, result.path("resolved_consumer_count").asInt());
        assertEquals(1, result.path("unresolved_consumer_count").asInt());
        assertFalse(result.path("complete").asBoolean(true));
        assertEquals(
                "platform", result.path("unresolved_consumers").get(0).path("repository").asText());
        JsonNode unresolved = result.path("unresolved_consumers").get(0);
        assertEquals(
                "artifact_dependency_without_class_evidence", unresolved.path("status").asText());
        assertEquals("artifact_dependency_only", unresolved.path("target_resolution").asText());
        assertTrue(
                unresolved
                        .path("message")
                        .asText()
                        .contains("Artifact dependency alone does not prove use"));
        assertEquals(
                List.of("local_class_index", "external_bean_index", "external_type_index"),
                JSON.convertValue(unresolved.path("resolution_strategies_checked"), List.class));
        assertEquals(
                "io.casehub:engine-api",
                unresolved.path("dependency_evidence").path("coordinate").asText());
        assertEquals(".", unresolved.path("dependency_evidence").path("consumer_module").asText());
        assertEquals(
                "declared_dependency",
                unresolved.path("dependency_evidence").path("evidence").asText());
        assertTrue(unresolved.path("limitations").isArray());
    }

    @Test
    void treatsExternalFrameworkBeanDiscoveryAsWorkspaceUsage() throws Exception {
        var platform =
                QuillDatabase.openWritable(workspace.resolve("platform/.quill/platform-index.db"));
        IndexFixture.writeExternalBeans(
                platform,
                List.of(
                        new ExternalBeanRecord(
                                1,
                                "io.casehub.engine.EngineService",
                                "CLASS",
                                "@ApplicationScoped",
                                List.of("@Default"),
                                List.of(),
                                false,
                                false,
                                null,
                                List.of(),
                                null,
                                List.of("io.casehub.engine.EngineService"),
                                "cdi",
                                "io.casehub:engine-api:1.0",
                                "/tmp/engine-api-1.0.jar",
                                List.of())));
        removePlatformDependencyClass();

        JsonNode result =
                tools.find_workspace_usages(
                        "io.casehub.engine.EngineService",
                        Optional.of("engine"),
                        Optional.empty(),
                        Optional.of(20),
                        Optional.of(5),
                        Optional.empty());

        assertEquals(1, result.path("resolved_consumer_count").asInt());
        assertEquals(0, result.path("unresolved_consumer_count").asInt());
        JsonNode usage = result.path("consumers").get(0).path("usage");
        assertEquals("external_bean_index", usage.path("target_resolution").asText());
        assertEquals("bean_discovery", usage.path("usages").get(0).path("usage_kind").asText());
        assertEquals(
                "io.casehub:engine-api:1.0", usage.path("usages").get(0).path("artifact").asText());
        assertFalse(usage.has("_meta"));
        assertFalse(usage.path("index_snapshot").path("live_freshness_evaluated").asBoolean(true));
    }

    @Test
    void doesNotReportUnresolvedWhenUsageKindFiltersOutBeanDiscovery() throws Exception {
        var platform =
                QuillDatabase.openWritable(workspace.resolve("platform/.quill/platform-index.db"));
        IndexFixture.writeExternalBeans(
                platform,
                List.of(
                        new ExternalBeanRecord(
                                1,
                                "io.casehub.engine.EngineService",
                                "CLASS",
                                "@ApplicationScoped",
                                List.of("@Default"),
                                List.of(),
                                false,
                                false,
                                null,
                                List.of(),
                                null,
                                List.of("io.casehub.engine.EngineService"),
                                "cdi",
                                "io.casehub:engine-api:1.0",
                                "/tmp/engine-api-1.0.jar",
                                List.of())));
        removePlatformDependencyClass();

        JsonNode result =
                tools.find_workspace_usages(
                        "io.casehub.engine.EngineService",
                        Optional.of("engine"),
                        Optional.of("type_reference"),
                        Optional.of(20),
                        Optional.of(5),
                        Optional.empty());

        assertEquals(1, result.path("resolved_consumer_count").asInt());
        assertEquals(0, result.path("unresolved_consumer_count").asInt());
        assertEquals(0, result.path("total").asInt());
        assertEquals(0, result.path("consumers").size());
    }

    @Test
    void resolvesWorkspaceUsageFromExternalTypeSignatures() throws Exception {
        var platform =
                QuillDatabase.openWritable(workspace.resolve("platform/.quill/platform-index.db"));
        platform.useHandle(
                handle -> {
                    handle.execute(
                            """
                    INSERT INTO classes(class_name, kind, source_file, is_bean, origin,
                                        module, source_set)
                    VALUES ('io.casehub.platform.EngineAdapter', 'CLASS',
                            'src/main/java/io/casehub/platform/EngineAdapter.java', 0,
                            'source', '.', 'main')
                    """);
                    handle.execute(
                            """
                    INSERT INTO class_external_deps(class_id, external_type, usage_kind)
                    SELECT id, 'io.casehub.engine.EngineService', 'FIELD'
                    FROM classes WHERE class_name = 'io.casehub.platform.EngineAdapter'
                    """);
                });
        removePlatformDependencyClass();

        JsonNode result =
                tools.find_workspace_usages(
                        "io.casehub.engine.EngineService",
                        Optional.of("engine"),
                        Optional.of("type_reference"),
                        Optional.of(20),
                        Optional.of(5),
                        Optional.empty());

        assertEquals(1, result.path("resolved_consumer_count").asInt());
        assertEquals(0, result.path("unresolved_consumer_count").asInt());
        JsonNode usage = result.path("consumers").get(0).path("usage");
        assertEquals("external_type_index", usage.path("target_resolution").asText());
        assertEquals(
                "io.casehub.platform.EngineAdapter",
                usage.path("usages").get(0).path("class").asText());
        assertEquals("type_reference", usage.path("usages").get(0).path("usage_kind").asText());
        assertEquals("EXTERNAL_FIELD", usage.path("usages").get(0).path("indexed_kind").asText());
    }

    /**
     * A class no workspace repository builds, such as a library type, is still a workspace usage
     * question: which repositories use it (casehub, 2026-11: com.networknt.schema.JsonSchema).
     */
    @Test
    void findsLibraryClassUsagesInEveryRepositoryThatReferencesIt() throws Exception {
        referenceExternalType("platform", "io.casehub.platform.SchemaCheck", "FIELD");
        referenceExternalType("engine", "io.casehub.engine.SchemaGate", "CODE");

        JsonNode result =
                tools.find_workspace_usages(
                        "com.networknt.schema.JsonSchema",
                        Optional.empty(),
                        Optional.empty(),
                        Optional.empty(),
                        Optional.empty(),
                        Optional.empty());

        assertFalse(result.has("error"), result.toString());
        assertEquals("library", result.path("target_kind").asText(), result.toString());
        assertTrue(result.path("provider").isNull(), result.toString());
        assertEquals(2, result.path("candidate_consumer_count").asInt());
        assertEquals(2, result.path("total").asInt());
        assertEquals("engine", result.path("consumers").get(0).path("repository").asText());
        JsonNode usage = result.path("consumers").get(1).path("usage");
        assertEquals("platform", result.path("consumers").get(1).path("repository").asText());
        assertEquals(
                "io.casehub.platform.SchemaCheck",
                usage.path("usages").get(0).path("class").asText());
        assertEquals("type_reference", usage.path("usages").get(0).path("usage_kind").asText());
        assertTrue(result.path("complete").asBoolean(), result.toString());
        JsonNode body = result.path("consumers").get(0).path("usage").path("usages").get(0);
        assertEquals("io.casehub.engine.SchemaGate", body.path("class").asText());
        assertEquals("EXTERNAL_CODE", body.path("indexed_kind").asText());
        assertTrue(body.path("reason").asText().contains("method body"), body.toString());
    }

    @Test
    void aClassNoRepositoryBuildsOrReferencesIsNotFound() throws Exception {
        JsonNode result =
                tools.find_workspace_usages(
                        "com.example.Missing",
                        Optional.empty(),
                        Optional.empty(),
                        Optional.empty(),
                        Optional.empty(),
                        Optional.empty());

        assertTrue(
                result.path("message").asText().contains("com.example.Missing"),
                result.toString());
        assertTrue(result.path("error_code").asText().contains("NOT_FOUND"), result.toString());
    }

    private void referenceExternalType(String repository, String userClass, String kind) {
        var index =
                QuillDatabase.openWritable(
                        workspace.resolve(repository + "/.quill/" + repository + "-index.db"));
        index.useHandle(
                handle -> {
                    handle.execute(
                            """
                    INSERT INTO classes(class_name, kind, source_file, is_bean, origin,
                                        module, source_set)
                    VALUES (?, 'CLASS', ?, 0, 'source', '.', 'main')
                    """,
                            userClass,
                            "src/main/java/" + userClass.replace('.', '/') + ".java");
                    handle.execute(
                            """
                    INSERT INTO class_external_deps(class_id, external_type, usage_kind)
                    SELECT id, 'com.networknt.schema.JsonSchema', ?
                    FROM classes WHERE class_name = ?
                    """,
                            kind,
                            userClass);
                });
    }

    @Test
    void assessesProviderAndDownstreamRisk() throws Exception {
        JsonNode result =
                tools.assess_workspace_change_risk(
                        "io.casehub.engine.EngineService", Optional.of("engine"), Optional.of(3));

        assertEquals("engine", result.path("provider_repository").asText());
        assertEquals(1, result.path("direct_consumer_count").asInt());
        assertEquals(0, result.path("transitive_consumer_count").asInt());
        assertTrue(
                result.path("workspace_risk_score").asDouble()
                        >= result.path("provider_risk").path("risk_score").asDouble());
        JsonNode downstream = result.path("downstream").get(0);
        assertEquals("platform", downstream.path("repository").asText());
        assertEquals(1, downstream.path("depth").asInt());
        assertEquals(1, downstream.path("usageGroups").asInt());
    }

    @Test
    void continuesDependencyClassQueryInProviderRepository() throws Exception {
        JsonNode result =
                tools.get_dependencies(
                        "io.casehub.engine.EngineService",
                        Optional.of("outbound"),
                        Optional.of(1),
                        Optional.of(true),
                        Optional.of(20),
                        Optional.empty(),
                        Optional.empty(),
                        Optional.of("platform"));

        assertEquals("dependency", result.path("origin").asText());
        JsonNode traversal = result.path("workspace_traversal");
        assertTrue(traversal.path("enabled").asBoolean());
        assertEquals("resolved", traversal.path("status").asText());
        assertFalse(traversal.path("complete").asBoolean(true));
        assertEquals("engine", traversal.path("provider").path("repository").asText());
        assertEquals(
                "stale",
                traversal.path("provider").path("index_freshness").path("status").asText());
        assertEquals("source", traversal.path("provider").path("data").path("origin").asText());
        assertEquals("platform", traversal.path("routes").get(0).path("from_repository").asText());
        assertEquals("engine", traversal.path("routes").get(0).path("to_repository").asText());
        assertEquals(
                "stale",
                traversal.path("routes").get(0).path("index_freshness").path("status").asText());
    }

    @Test
    void routesLocalClassNotFoundToWorkspaceProvider() throws Exception {
        var platform =
                QuillDatabase.openWritable(workspace.resolve("platform/.quill/platform-index.db"));
        platform.useHandle(
                handle -> {
                    handle.execute(
                            "DELETE FROM dependencies WHERE to_class_id IN "
                                    + "(SELECT id FROM classes WHERE "
                                    + "class_name = 'io.casehub.engine.EngineService' "
                                    + "AND origin = 'dependency')");
                    handle.execute(
                            "DELETE FROM classes WHERE "
                                    + "class_name = 'io.casehub.engine.EngineService' "
                                    + "AND origin = 'dependency'");
                });

        JsonNode result =
                tools.get_dependencies(
                        "io.casehub.engine.EngineService",
                        Optional.of("outbound"),
                        Optional.of(1),
                        Optional.of(true),
                        Optional.of(20),
                        Optional.empty(),
                        Optional.empty(),
                        Optional.of("platform"));

        assertFalse(result.has("error"), result.toString());
        assertEquals("workspace_provider", result.path("origin").asText());
        assertEquals("not_found", result.path("local_resolution").path("status").asText());
        assertEquals(
                "engine",
                result.path("workspace_traversal").path("provider").path("repository").asText());
        assertEquals(
                "source",
                result.path("workspace_traversal")
                        .path("provider")
                        .path("data")
                        .path("origin")
                        .asText());
    }

    @Test
    void routesStructuralClassQueriesToWorkspaceProvider() throws Exception {
        var engine = QuillDatabase.openWritable(workspace.resolve("engine/.quill/engine-index.db"));
        engine.useHandle(
                handle ->
                        handle.execute(
                                """
                INSERT INTO class_members
                  (class_id, kind, name, signature, type_name, parameter_types,
                   modifiers, annotations)
                SELECT id, 'METHOD', 'execute', 'execute():void', 'void', '[]',
                       'public', '[]'
                FROM classes WHERE class_name = 'io.casehub.engine.EngineService'
                """));
        removePlatformDependencyClass();

        JsonNode implementations =
                tools.find_implementations(
                        "io.casehub.engine.EngineService",
                        Optional.of(true),
                        Optional.of(20),
                        Optional.empty(),
                        Optional.of("platform"));
        JsonNode hierarchy =
                tools.get_type_hierarchy(
                        "io.casehub.engine.EngineService",
                        Optional.of("both"),
                        Optional.of(5),
                        Optional.of(20),
                        Optional.empty(),
                        Optional.of("platform"));
        JsonNode overrides =
                tools.find_method_overrides(
                        "io.casehub.engine.EngineService",
                        Optional.of("execute"),
                        Optional.empty(),
                        Optional.of(true),
                        Optional.of(20),
                        Optional.empty(),
                        Optional.of("platform"));
        JsonNode details =
                tools.get_symbol_details(
                        "io.casehub.engine.EngineService",
                        Optional.of(true),
                        Optional.empty(),
                        Optional.of(20),
                        Optional.empty(),
                        Optional.of("platform"));
        JsonNode symbolUsages =
                tools.find_symbol_usages(
                        "io.casehub.engine.EngineService",
                        Optional.of("execute"),
                        Optional.of("method"),
                        Optional.empty(),
                        Optional.empty(),
                        Optional.of(20),
                        Optional.empty(),
                        Optional.of("platform"));
        JsonNode calls =
                tools.get_call_hierarchy(
                        "io.casehub.engine.EngineService",
                        Optional.of("execute"),
                        Optional.empty(),
                        Optional.of("both"),
                        Optional.of(false),
                        Optional.of(3),
                        Optional.empty(),
                        Optional.of(20),
                        Optional.empty(),
                        Optional.of("platform"));
        JsonNode injections =
                tools.list_injection_points(
                        "io.casehub.engine.EngineService", Optional.of("platform"));
        JsonNode risk =
                tools.assess_change_risk(
                        "io.casehub.engine.EngineService", Optional.of("platform"));
        JsonNode external =
                tools.list_external_dependencies(
                        Optional.of("io.casehub.engine.EngineService"), Optional.empty(),
                        Optional.of(20), Optional.of("platform"));

        assertWorkspaceStructuralRoute(implementations, "find_implementations");
        assertWorkspaceStructuralRoute(hierarchy, "get_type_hierarchy");
        assertWorkspaceStructuralRoute(overrides, "find_method_overrides");
        assertWorkspaceStructuralRoute(details, "get_symbol_details");
        assertWorkspaceStructuralRoute(symbolUsages, "find_symbol_usages");
        assertWorkspaceStructuralRoute(calls, "get_call_hierarchy");
        assertWorkspaceStructuralRoute(injections, "list_injection_points");
        assertWorkspaceStructuralRoute(risk, "assess_change_risk");
        assertWorkspaceStructuralRoute(external, "list_external_dependencies");
        assertEquals(
                "io.casehub.engine.EngineService",
                hierarchy.path("workspace_result").path("data").path("target").asText());
        assertEquals(
                0, overrides.path("workspace_result").path("data").path("override_count").asInt());
    }

    @Test
    void locatesUnindexedProviderSourceAndReportsBuildRequired() throws Exception {
        Path source =
                workspace.resolve("engine/src/main/java/io/casehub/engine/UnbuiltService.java");
        Files.createDirectories(source.getParent());
        Files.writeString(source, "package io.casehub.engine; class UnbuiltService {}");

        JsonNode result =
                tools.get_dependencies(
                        "io.casehub.engine.UnbuiltService",
                        Optional.of("outbound"),
                        Optional.of(1),
                        Optional.of(true),
                        Optional.of(20),
                        Optional.empty(),
                        Optional.empty(),
                        Optional.of("platform"));

        JsonNode traversal = result.path("workspace_traversal");
        assertEquals("provider_index_incomplete", traversal.path("status").asText());
        assertFalse(traversal.path("complete").asBoolean(true));
        assertEquals("engine", traversal.path("provider").path("repository").asText());
        assertEquals(
                "src/main/java/io/casehub/engine/UnbuiltService.java",
                traversal.path("provider").path("source_file").asText());
        assertEquals(
                "build_required",
                traversal.path("project_warnings").get(0).path("status").asText());
    }

    @Test
    void routesOrdinaryFindUsagesWhenClassIsAbsentLocally() throws Exception {
        Path source =
                workspace.resolve("engine/src/main/java/io/casehub/engine/SourceOnlyService.java");
        Files.createDirectories(source.getParent());
        Files.writeString(source, "package io.casehub.engine; class SourceOnlyService {}");
        JsonNode result =
                tools.find_usages(
                        "io.casehub.engine.SourceOnlyService",
                        Optional.empty(),
                        Optional.empty(),
                        Optional.of(20),
                        Optional.empty(),
                        Optional.of("platform"));

        assertFalse(result.has("error"), result.toString());
        assertEquals("workspace_provider", result.path("origin").asText());
        assertEquals(
                "engine",
                result.path("workspace_usage").path("provider").path("repository").asText());
        assertEquals(
                "build_required",
                result.path("workspace_usage")
                        .path("provider_warnings")
                        .get(0)
                        .path("status")
                        .asText());
    }

    @Test
    void routesSourceOnlyKotlinProviderWhenClassIsAbsentLocally() throws Exception {
        Path source =
                workspace.resolve("engine/src/main/kotlin/io/casehub/engine/KotlinService.kt");
        Files.createDirectories(source.getParent());
        Files.writeString(source, "package io.casehub.engine\nclass KotlinService");

        JsonNode result =
                tools.get_dependencies(
                        "io.casehub.engine.KotlinService",
                        Optional.of("outbound"),
                        Optional.of(1),
                        Optional.of(true),
                        Optional.of(20),
                        Optional.empty(),
                        Optional.empty(),
                        Optional.of("platform"));

        assertFalse(result.has("error"), result.toString());
        assertEquals("workspace_provider", result.path("origin").asText());
        assertEquals(
                "src/main/kotlin/io/casehub/engine/KotlinService.kt",
                result.path("workspace_traversal").path("provider").path("source_file").asText(),
                result.toString());
    }

    private void removePlatformDependencyClass() {
        var platform =
                QuillDatabase.openWritable(workspace.resolve("platform/.quill/platform-index.db"));
        platform.useHandle(
                handle -> {
                    handle.execute(
                            "DELETE FROM dependencies WHERE to_class_id IN "
                                    + "(SELECT id FROM classes WHERE "
                                    + "class_name = 'io.casehub.engine.EngineService' "
                                    + "AND origin = 'dependency')");
                    handle.execute(
                            "DELETE FROM classes WHERE "
                                    + "class_name = 'io.casehub.engine.EngineService' "
                                    + "AND origin = 'dependency'");
                });
    }

    private static void assertWorkspaceStructuralRoute(JsonNode result, String operation) {
        assertFalse(result.has("error"), result.toString());
        assertEquals("workspace_provider", result.path("origin").asText());
        assertEquals("not_found", result.path("local_resolution").path("status").asText());
        assertEquals(operation, result.path("workspace_result").path("operation").asText());
        assertEquals("resolved", result.path("workspace_result").path("status").asText());
        assertEquals(
                "engine",
                result.path("workspace_result").path("provider").path("repository").asText());
        assertEquals(
                "stale",
                result.path("workspace_result")
                        .path("provider")
                        .path("index_freshness")
                        .path("status")
                        .asText());
        assertFalse(
                result.path("workspace_result")
                        .path("provider")
                        .path("index_freshness")
                        .path("complete")
                        .asBoolean(true));
        assertFalse(result.path("answer_complete").asBoolean(true));
    }

    @Test
    void tracesWorkspaceRoutingDecisionInDebugMode() throws Exception {
        removePlatformDependencyClass();
        DebugTrace.configure(true, workspace);
        try {
            tools.get_type_hierarchy(
                    "io.casehub.engine.EngineService",
                    Optional.of("both"),
                    Optional.of(5),
                    Optional.of(20),
                    Optional.empty(),
                    Optional.of("platform"));
        } finally {
            DebugTrace.configure(false, workspace);
        }

        List<JsonNode> events =
                Files.readAllLines(workspace.resolve(".quill/debug/quill-debug.jsonl")).stream()
                        .map(
                                line -> {
                                    try {
                                        return JSON.readTree(line);
                                    } catch (Exception invalid) {
                                        throw new IllegalStateException(invalid);
                                    }
                                })
                        .toList();
        JsonNode selected =
                events.stream()
                        .filter(event -> "route_selected".equals(event.path("event").asText()))
                        .findFirst()
                        .orElseThrow();
        assertEquals("get_type_hierarchy", selected.path("operation").asText());
        assertEquals("platform", selected.path("consumer_repository").asText());
        assertEquals("engine", selected.path("provider_repository").asText());
        assertEquals("resolved", selected.path("status").asText());
    }

    private void createRepository(String name, String artifact, String className, String extra)
            throws Exception {
        Path root = Files.createDirectories(workspace.resolve(name));
        Files.createDirectories(root.resolve(".git"));
        Files.writeString(
                root.resolve("pom.xml"),
                """
                <project><modelVersion>4.0.0</modelVersion>
                  <groupId>io.casehub</groupId><artifactId>%s</artifactId><version>1.0</version>
                  %s
                </project>
                """
                        .formatted(artifact, extra));
        Path quill = Files.createDirectories(root.resolve(".quill"));
        String indexId = name + "-index";
        var jdbi = QuillDatabase.create(quill.resolve(indexId + ".db"));
        jdbi.useHandle(
                handle -> {
                    handle.execute(
                            "INSERT INTO metadata(key, value) VALUES ('index_id', ?)", indexId);
                    handle.execute(
                            "INSERT INTO metadata(key, value) VALUES ('indexed_at', '2026-09-18T00:00:00Z')");
                    handle.execute(
                            "INSERT INTO metadata(key, value) VALUES ('last_commit', 'unknown')");
                    handle.execute(
                            "INSERT INTO metadata(key, value) VALUES ('project_root', ?)",
                            root.toString());
                    handle.execute(
                            """
                    INSERT INTO classes(class_name, kind, source_file, is_bean, module, source_set)
                    VALUES (?, 'CLASS', ?, 0, '.', 'main')
                    """,
                            className,
                            "src/main/java/" + className.replace('.', '/') + ".java");
                });
        Files.writeString(quill.resolve("refs.json"), "{\"@worktree\":\"" + indexId + "\"}");
    }
}

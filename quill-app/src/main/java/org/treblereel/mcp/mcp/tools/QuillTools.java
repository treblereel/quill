package org.treblereel.mcp.mcp.tools;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.BiFunction;
import java.util.function.Function;
import org.treblereel.mcp.core.Json;
import org.treblereel.mcp.db.ReadQueryContext;
import org.treblereel.mcp.mcp.change.ContextQueries;
import org.treblereel.mcp.mcp.project.ProjectDependencyQueries;
import org.treblereel.mcp.mcp.project.ProjectRegistry;
import org.treblereel.mcp.mcp.project.WorktreeStatusQueries;
import org.treblereel.mcp.mcp.query.ExternalSymbolQueries;
import org.treblereel.mcp.mcp.query.PositionSymbolQueries;
import org.treblereel.mcp.mcp.support.ArgumentAliases;
import org.treblereel.mcp.mcp.support.ConfigurationEvidenceCompaction;
import org.treblereel.mcp.mcp.support.ProjectAvailabilityResponses;
import org.treblereel.mcp.mcp.support.ToolResult;

/** MCP-facing facade that routes requests and delegates query construction. */
public final class QuillTools implements org.treblereel.mcp.mcp.support.ProjectRootsSource {

    private static final ObjectMapper JSON = Json.MAPPER;

    /**
     * First pages stay small: agents follow has_more/offset when they need everything, and a large
     * default page is resent with every later model request of the session.
     */
    static final int DEFAULT_PAGE_SIZE = 25;

    private final ProjectRegistry registry;
    private final ProjectQueryExecutor executor;
    private final QuillToolQueries queries;
    private final ProjectDependencyQueries projectDependencies;
    private final FileNavigationQueries fileNavigation;
    private final WorktreeStatusQueries worktreeStatus;
    private final PositionSymbolQueries positionSymbols;
    private final ExternalSymbolQueries externalSymbols;
    private final WorkspaceToolQueries workspace;

    public java.util.concurrent.CompletableFuture<Void> awaitPrepared(String selector) {
        return registry.awaitPrepared(selector);
    }

    @Override
    public List<java.nio.file.Path> projectRoots() {
        return registry.knownProjectRoots();
    }

    public List<String> waitStatus() {
        return registry.waitStatus();
    }

    public boolean workspaceMode() {
        return registry.workspaceScope() != null;
    }

    /** One project without --workspace: no project selector and no workspace tools to offer. */
    public boolean singleProjectCatalog() {
        return !workspaceMode() && registry.configuredProjectCount() <= 1;
    }

    public QuillTools() {
        this(new ProjectRegistry());
    }

    public QuillTools(ProjectRegistry registry) {
        this.registry = Objects.requireNonNull(registry, "registry");
        this.executor = new ProjectQueryExecutor(registry);
        this.queries = new QuillToolQueries();
        this.projectDependencies = new ProjectDependencyQueries();
        this.fileNavigation = new FileNavigationQueries();
        this.worktreeStatus = new WorktreeStatusQueries();
        this.positionSymbols = new PositionSymbolQueries();
        this.externalSymbols = new ExternalSymbolQueries();
        this.workspace = new WorkspaceToolQueries(registry);
    }

    @Tool(readOnly = true, structured = true, description = "List workspace repos.")
    public ObjectNode list_workspace_repositories(
            @ToolArg(description = "Include modules") Optional<Boolean> include_modules,
            @ToolArg(description = "Page size") Optional<Integer> limit,
            @ToolArg(description = "Offset") Optional<Integer> offset) {
        return workspace.listRepositories(
                include_modules.orElse(false),
                clamp(limit.orElse(DEFAULT_PAGE_SIZE), 1, 200),
                clamp(offset.orElse(0), 0, Integer.MAX_VALUE));
    }

    @Tool(readOnly = true, structured = true, description = "Workspace dependencies.")
    public ObjectNode get_workspace_dependencies(
            @ToolArg(description = "Repository") Optional<String> repository,
            @ToolArg(description = "Direction") Optional<String> direction,
            @ToolArg(description = "Cross-repo") Optional<Boolean> cross_repository_only,
            @ToolArg(description = "Page size") Optional<Integer> limit,
            @ToolArg(description = "Offset") Optional<Integer> offset) {
        return workspace.getDependencies(
                repository.orElse(null),
                direction.orElse("both"),
                cross_repository_only.orElse(true),
                clamp(limit.orElse(DEFAULT_PAGE_SIZE), 1, 200),
                clamp(offset.orElse(0), 0, Integer.MAX_VALUE));
    }

    @Tool(readOnly = true, structured = true, description = "Resolve workspace entity.")
    public ObjectNode resolve_workspace_entity(
            @ToolArg(description = "Name, path, GA, or class") String target) {
        return workspace.resolveEntity(target);
    }

    @Tool(readOnly = true, structured = true, description = "Find workspace usages.")
    public ObjectNode find_workspace_usages(
            @ToolArg(description = "Target") String target,
            @ToolArg(description = "Provider repo") Optional<String> provider_repository,
            @ToolArg(description = "Usage kind") Optional<String> usage_kind,
            @ToolArg(description = "Page size") Optional<Integer> limit,
            @ToolArg(description = "Groups per consumer") Optional<Integer> consumer_limit,
            @ToolArg(description = "Usage offset") Optional<Integer> consumer_offset,
            @ToolArg(description = "Offset") Optional<Integer> offset) {
        return workspace.findUsages(
                target,
                provider_repository.orElse(null),
                usage_kind.orElse(null),
                clamp(limit.orElse(20), 1, 100),
                clamp(consumer_limit.orElse(20), 1, 100),
                clamp(offset.orElse(0), 0, Integer.MAX_VALUE),
                clamp(consumer_offset.orElse(0), 0, Integer.MAX_VALUE));
    }

    ObjectNode find_workspace_usages(
            String target,
            Optional<String> provider_repository,
            Optional<String> usage_kind,
            Optional<Integer> limit,
            Optional<Integer> consumer_limit,
            Optional<Integer> offset) {
        return find_workspace_usages(
                target,
                provider_repository,
                usage_kind,
                limit,
                consumer_limit,
                Optional.empty(),
                offset);
    }

    @Tool(readOnly = true, structured = true, description = "Assess cross-repo change risk.")
    public ObjectNode assess_workspace_change_risk(
            @ToolArg(description = "Class or source path") String target,
            @ToolArg(description = "Provider repository") Optional<String> provider_repository,
            @ToolArg(description = "Dependency depth") Optional<Integer> max_depth) {
        return workspace.assessRisk(
                target, provider_repository.orElse(null), clamp(max_depth.orElse(3), 1, 10));
    }

    @Tool(readOnly = true, structured = true, description = "Beans by class or type.")
    public ObjectNode list_beans(
            @ToolArg(description = "Class/path/bean type or *") Optional<String> class_name,
            @ToolArg(description = "Scope") Optional<String> scope,
            @ToolArg(description = "Bean kind") Optional<String> kind,
            @ToolArg(description = "Build profile") Optional<String> profile,
            @ToolArg(description = "Qualifier") Optional<String> qualifier,
            @ToolArg(description = "Module") Optional<String> module,
            @ToolArg(description = "Source set") Optional<String> source_set,
            @ToolArg(description = "all, application, or dependency") Optional<String> origin,
            @ToolArg(description = "Page size") Optional<Integer> limit,
            @ToolArg(description = "Offset") Optional<Integer> offset,
            @ToolArg(description = "Project; omit for all") Optional<String> project) {
        return forAllProjects(
                project.orElse(null),
                (p, context) ->
                        workspace.enrichDependencyBeans(
                                queries.getBeans(
                                        context,
                                        class_name.orElse(null),
                                        scope.orElse(null),
                                        kind.orElse(null),
                                        profile.orElse(null),
                                        qualifier.orElse(null),
                                        module.orElse(null),
                                        source_set.orElse(null),
                                        origin.orElse("all"),
                                        clamp(limit.orElse(DEFAULT_PAGE_SIZE), 1, 100),
                                        clamp(offset.orElse(0), 0, Integer.MAX_VALUE))));
    }

    @Tool(
            readOnly = true,
            structured = true,
            description = "Get class dependency metrics and graph.")
    public ObjectNode get_dependencies(
            @ToolArg(description = "Class or source path") String target,
            @ToolArg(description = "inbound, outbound, or both") Optional<String> direction,
            @ToolArg(description = "Traversal depth") Optional<Integer> depth,
            @ToolArg(description = "Include graph nodes") Optional<Boolean> include_nodes,
            @ToolArg(description = "Page size") Optional<Integer> limit,
            @ToolArg(description = "Offset for depth 1") Optional<Integer> offset,
            @ToolArg(description = "Cursor for depth >1") Optional<String> cursor,
            @ToolArg(description = "Project; omit for all") Optional<String> project) {
        String requestedDirection = ArgumentAliases.graphDirection(direction.orElse("both"));
        int requestedDepth = clamp(depth.orElse(1), 1, 5);
        boolean requestedNodes = include_nodes.orElse(true);
        int requestedLimit = clamp(limit.orElse(DEFAULT_PAGE_SIZE), 1, 200);
        int requestedOffset = clamp(offset.orElse(0), 0, Integer.MAX_VALUE);
        String requestedCursor = cursor.orElse(null);
        return forAllProjects(
                project.orElse(null),
                (p, context) ->
                        GraphCompaction.dependencies(
                                workspace.enrichClassDependencies(
                                        queries.getDependencies(
                                                context,
                                                target,
                                                requestedDirection,
                                                requestedDepth,
                                                requestedNodes,
                                                requestedLimit,
                                                requestedOffset,
                                                requestedCursor),
                                        p.name(),
                                        target,
                                        requestedDirection,
                                        requestedDepth,
                                        requestedNodes,
                                        requestedLimit,
                                        requestedOffset,
                                        requestedCursor)));
    }

    @Tool(
            readOnly = true,
            structured = true,
            description = "Find indexed implementations and their origins.")
    public ObjectNode find_implementations(
            @ToolArg(
                            description =
                                    "Current class or interface name (short or FQCN), or its source path")
                    String target,
            @ToolArg(description = "Include indirect implementations (default: true)")
                    Optional<Boolean> transitive,
            @ToolArg(
                            description =
                                    "Logical implementation classes per page (default: 50, max: 100)")
                    Optional<Integer> limit,
            @ToolArg(description = "Result offset for pagination (default: 0)")
                    Optional<Integer> offset,
            @ToolArg(description = "Project from get_overview; omit for all")
                    Optional<String> project) {
        boolean requestedTransitive = transitive.orElse(true);
        int requestedLimit = clamp(limit.orElse(DEFAULT_PAGE_SIZE), 1, 100);
        int requestedOffset = clamp(offset.orElse(0), 0, Integer.MAX_VALUE);
        return forAllProjects(
                project.orElse(null),
                (p, context) ->
                        routeClassQuery(
                                p,
                                context,
                                target,
                                "find_implementations",
                                jdbi ->
                                        queries.findImplementations(
                                                jdbi,
                                                target,
                                                requestedTransitive,
                                                null,
                                                null,
                                                requestedLimit,
                                                requestedOffset)));
    }

    @Tool(
            readOnly = true,
            structured = true,
            description =
                    "Find class usages from bytecode, DI, inheritance, annotations and ServiceLoader.")
    public ObjectNode find_usages(
            @ToolArg(description = "Current class name (short or FQCN), or its source path")
                    String target,
            @ToolArg(
                            description =
                                    "Usage kind: injection (di), method_call, constructor_call, field_access, inheritance, annotation, service_loader, type_reference, callback_reference, method_handle_reference, field_handle_reference, bootstrap_reference; omit or all for every kind")
                    Optional<String> usage_kind,
            @ToolArg(description = "Module path filter relative to the project root")
                    Optional<String> module,
            @ToolArg(description = "Usage groups per page (default: 50, max: 200)")
                    Optional<Integer> limit,
            @ToolArg(description = "Result offset for pagination (default: 0)")
                    Optional<Integer> offset,
            @ToolArg(description = "Project from get_overview; omit for all")
                    Optional<String> project) {
        String requestedKind = usage_kind.orElse(null);
        int requestedLimit = clamp(limit.orElse(DEFAULT_PAGE_SIZE), 1, 200);
        int requestedOffset = clamp(offset.orElse(0), 0, Integer.MAX_VALUE);
        return forAllProjects(
                project.orElse(null),
                (p, context) ->
                        workspace.routeMissingUsages(
                                queries.findUsages(
                                        context,
                                        target,
                                        requestedKind,
                                        module.orElse(null),
                                        requestedLimit,
                                        requestedOffset),
                                p.name(),
                                target,
                                requestedKind,
                                requestedLimit,
                                requestedOffset));
    }

    @Tool(
            readOnly = true,
            structured = true,
            output = "symbol_usages",
            description = "Find member/property usages.")
    public ObjectNode find_symbol_usages(
            @ToolArg(description = "Class, path, or symbol_id") String target,
            @ToolArg(description = "Member; optional for IDs/constructors") Optional<String> name,
            @ToolArg(
                            description = "Kind; omit for symbol_id",
                            allowed = {"method", "constructor", "field", "property"})
                    Optional<String> kind,
            @ToolArg(description = "Signature/descriptor or (java.lang.String)")
                    Optional<String> signature,
            @ToolArg(
                            description = "Read/write filter",
                            allowed = {"all", "read", "write"})
                    Optional<String> access,
            @ToolArg(description = "Usage groups per page (default: 50, max: 200)")
                    Optional<Integer> limit,
            @ToolArg(description = "Result offset for pagination (default: 0)")
                    Optional<Integer> offset,
            @ToolArg(description = "Project from get_overview; omit for all")
                    Optional<String> project) {
        String requestedName = name.orElse(null);
        String requestedSignature = signature.orElse(null);
        String requestedAccess = access.orElse("all");
        int requestedLimit = clamp(limit.orElse(DEFAULT_PAGE_SIZE), 1, 200);
        int requestedOffset = clamp(offset.orElse(0), 0, Integer.MAX_VALUE);
        return forGraphProjects(
                project.orElse(null),
                (p, context) ->
                        routeClassQuery(
                                p,
                                context,
                                target,
                                "find_symbol_usages",
                                jdbi ->
                                        queries.findSymbolUsages(
                                                jdbi,
                                                target,
                                                requestedName,
                                                kind.orElse(null),
                                                requestedSignature,
                                                requestedAccess,
                                                requestedLimit,
                                                requestedOffset)));
    }

    @Tool(
            readOnly = true,
            structured = true,
            output = "symbol_details",
            description = "Inspect a class and its members.")
    public ObjectNode get_symbol_details(
            @ToolArg(description = "Class or source path") String target,
            @ToolArg(description = "Include members; default true")
                    Optional<Boolean> include_members,
            @ToolArg(description = "Member kind or all") Optional<String> member_kind,
            @ToolArg(description = "Page size; default 100") Optional<Integer> member_limit,
            @ToolArg(description = "Page offset") Optional<Integer> member_offset,
            @ToolArg(description = "Project; omit for all") Optional<String> project) {
        boolean requestedMembers = include_members.orElse(true);
        String requestedKind = member_kind.orElse(null);
        int requestedLimit = clamp(member_limit.orElse(100), 1, 200);
        int requestedOffset = clamp(member_offset.orElse(0), 0, Integer.MAX_VALUE);
        return forAllProjects(
                project.orElse(null),
                (p, context) ->
                        routeClassQuery(
                                p,
                                context,
                                target,
                                "get_symbol_details",
                                jdbi ->
                                        queries.getSymbolDetails(
                                                jdbi,
                                                target,
                                                requestedMembers,
                                                requestedKind,
                                                requestedLimit,
                                                requestedOffset)));
    }

    @Tool(
            readOnly = true,
            structured = true,
            description = "Context; impact: direct callers/tests, overrides, counts.")
    public ObjectNode get_context(
            @ToolArg(description = "Classes/paths or Class#method(Types); max 10")
                    List<String> targets,
            @ToolArg(description = "Class members; default false")
                    Optional<Boolean> include_members,
            @ToolArg(description = "Page limit: 10/full,25/impact; max25") Optional<Integer> limit,
            @ToolArg(description = "full (default) or impact") Optional<String> view,
            @ToolArg(description = "Project; omit for all") Optional<String> project) {
        boolean requestedMembers = include_members.orElse(false);
        int requestedLimit =
                clamp(limit.orElse(view.orElse("full").equals("impact") ? 25 : 10), 1, 25);
        return forGraphProjects(
                project.orElse(null),
                (p, context) ->
                        ContextQueries.summarizeImpactedTests(
                                queries.getContext(
                                        context,
                                        targets,
                                        requestedMembers,
                                        requestedLimit,
                                        view.orElse("full"))));
    }

    @Tool(
            readOnly = true,
            structured = true,
            description =
                    "Build an evidence-backed change plan: files, dependencies, tests, risk and verification commands.")
    public ObjectNode plan_change(
            @ToolArg(description = "Classes or source paths to change") List<String> targets,
            @ToolArg(description = "Concise description of the intended change") String change,
            @ToolArg(description = "Members, usages, and tests per section; default 10, max 100")
                    Optional<Integer> limit,
            @ToolArg(description = "Project; omit for all") Optional<String> project) {
        int requestedLimit = clamp(limit.orElse(10), 1, 100);
        return forGraphProjects(
                project.orElse(null),
                (p, context) ->
                        queries.planChange(context, p.root(), targets, change, requestedLimit));
    }

    @Tool(
            readOnly = true,
            structured = true,
            description =
                    "Verify a change from worktree, build, diagnostics, test and freshness evidence; recommends commands without running them.")
    public ObjectNode verify_change(
            @ToolArg(
                            description =
                                    "Changed classes or source paths; omit to infer up to 10 dirty JVM files")
                    Optional<List<String>> targets,
            @ToolArg(
                            description =
                                    "Changes, diagnostics, and tests per section; default 20, max 100")
                    Optional<Integer> limit,
            @ToolArg(description = "Project; omit for all") Optional<String> project) {
        int requestedLimit = clamp(limit.orElse(20), 1, 100);
        ObjectNode answer =
                forGraphProjects(
                        project.orElse(null),
                        (p, context) ->
                                queries.verifyChange(
                                        context,
                                        p.root(),
                                        targets.orElse(List.of()),
                                        requestedLimit));
        // In V24 CQ-049 Claude asked verify_change twice in a row; the second answer restated 21
        // KB.
        return verifyChangeRepeats.elide(
                "verify_change|" + ChangeSessionRepeats.key(project.orElse(""), requestedLimit),
                answer);
    }

    private final ChangeSessionRepeats changeSessionRepeats = new ChangeSessionRepeats();
    private final ChangeSessionRepeats verifyChangeRepeats = new ChangeSessionRepeats();

    @Tool(
            readOnly = true,
            structured = true,
            description =
                    "Plan a code change before editing, or check next steps after edits/builds. Returns a stateless snapshot: primary action, evidence gaps, phase gate, verification receipt; never runs builds.")
    public ObjectNode change_session(
            @ToolArg(
                            description =
                                    "Classes or source paths; omit to infer up to 10 dirty JVM files")
                    Optional<List<String>> targets,
            @ToolArg(description = "Concise description of the intended change") String change,
            @ToolArg(description = "Response detail: summary (default) or full")
                    Optional<String> detail,
            @ToolArg(description = "View: auto (default), plan, verification, or all")
                    Optional<String> view,
            @ToolArg(description = "Evidence per section; default 20, max 100")
                    Optional<Integer> limit,
            @ToolArg(
                            description =
                                    "Path of another checkout holding the edits, e.g. a disposable clone; Quill cannot observe it")
                    Optional<String> checkout,
            @ToolArg(description = "Project; omit for all") Optional<String> project) {
        int requestedLimit = clamp(limit.orElse(20), 1, 100);
        ObjectNode answer =
                forGraphProjects(
                        project.orElse(null),
                        (p, context) ->
                                queries.changeSession(
                                        context,
                                        p.root(),
                                        targets.orElse(List.of()),
                                        change,
                                        requestedLimit,
                                        detail.orElse("summary"),
                                        view.orElse("auto"),
                                        checkout.orElse(null)));
        return changeSessionRepeats.elide(
                ChangeSessionRepeats.key(project.orElse(""), requestedLimit), answer);
    }

    @Tool(readOnly = true, structured = true, description = "Rank tests; exact method refs.")
    public ObjectNode find_impacted_tests(
            @ToolArg(description = "Class/path, Class#method, symbol_id") List<String> targets,
            @ToolArg(description = "Traverse dependencies; default true")
                    Optional<Boolean> transitive,
            @ToolArg(description = "Traversal depth; default 3") Optional<Integer> max_depth,
            @ToolArg(description = "Page size; default 100") Optional<Integer> limit,
            @ToolArg(description = "Page offset") Optional<Integer> offset,
            @ToolArg(description = "Project; omit for all") Optional<String> project) {
        return forGraphProjects(
                project.orElse(null),
                (p, context) ->
                        queries.findImpactedTests(
                                context,
                                targets,
                                transitive.orElse(true),
                                clamp(max_depth.orElse(3), 1, 5),
                                clamp(limit.orElse(DEFAULT_PAGE_SIZE), 1, 200),
                                clamp(offset.orElse(0), 0, Integer.MAX_VALUE)));
    }

    @Tool(
            readOnly = true,
            structured = true,
            description = "Inspect ancestor and descendant paths for a type.")
    public ObjectNode get_type_hierarchy(
            @ToolArg(description = "Current class, interface, or source path") String target,
            @ToolArg(description = "ancestors, descendants, or both; default both")
                    Optional<String> direction,
            @ToolArg(description = "Maximum hierarchy depth; default 5")
                    Optional<Integer> max_depth,
            @ToolArg(description = "Page size; default 100") Optional<Integer> limit,
            @ToolArg(description = "Page offset") Optional<Integer> offset,
            @ToolArg(description = "Project; omit for all") Optional<String> project) {
        String requestedDirection = direction.orElse("both");
        int requestedDepth = clamp(max_depth.orElse(5), 1, 20);
        int requestedLimit = clamp(limit.orElse(DEFAULT_PAGE_SIZE), 1, 200);
        int requestedOffset = clamp(offset.orElse(0), 0, Integer.MAX_VALUE);
        return forAllProjects(
                project.orElse(null),
                (p, context) ->
                        routeClassQuery(
                                p,
                                context,
                                target,
                                "get_type_hierarchy",
                                jdbi ->
                                        queries.getTypeHierarchy(
                                                jdbi,
                                                target,
                                                requestedDirection,
                                                requestedDepth,
                                                requestedLimit,
                                                requestedOffset)));
    }

    @Tool(
            readOnly = true,
            structured = true,
            output = "symbol_search",
            description = "Search indexed symbols.")
    public ObjectNode search_symbols(
            @ToolArg(description = "Name or signature pattern; * is a wildcard") String pattern,
            @ToolArg(
                            description = "Symbol kind",
                            allowed = {
                                "all",
                                "class",
                                "interface",
                                "annotation",
                                "enum",
                                "record",
                                "field",
                                "constructor",
                                "method",
                                "property"
                            })
                    Optional<String> kind,
            @ToolArg(
                            description = "Language",
                            allowed = {"all", "java", "kotlin"})
                    Optional<String> language,
            @ToolArg(description = "Page size; default 50") Optional<Integer> limit,
            @ToolArg(description = "Page offset") Optional<Integer> offset,
            @ToolArg(description = "Project; omit for all") Optional<String> project) {
        return forAllProjects(
                project.orElse(null),
                (p, context) ->
                        queries.searchSymbols(
                                context,
                                pattern,
                                kind.orElse(null),
                                language.orElse(null),
                                clamp(limit.orElse(DEFAULT_PAGE_SIZE), 1, 200),
                                clamp(offset.orElse(0), 0, Integer.MAX_VALUE)));
    }

    @Tool(
            readOnly = true,
            structured = true,
            output = "call_hierarchy",
            description = "Inspect bytecode callers and callees.")
    public ObjectNode get_call_hierarchy(
            @ToolArg(description = "Class, path, or symbol_id") String target,
            @ToolArg(description = "Method; omit for symbol_id; <init> for constructors")
                    Optional<String> method,
            @ToolArg(description = "Signature/descriptor or (java.lang.String)")
                    Optional<String> signature,
            @ToolArg(
                            description = "Direction",
                            allowed = {"inbound", "outbound", "both"})
                    Optional<String> direction,
            @ToolArg(description = "Traverse calls; default false") Optional<Boolean> transitive,
            @ToolArg(description = "Traversal depth; default 3") Optional<Integer> max_depth,
            @ToolArg(
                            description = "Noise scope",
                            allowed = {"all", "cross_class", "cross_package"})
                    Optional<String> scope,
            @ToolArg(description = "Page size; default 100") Optional<Integer> limit,
            @ToolArg(description = "Page offset") Optional<Integer> offset,
            @ToolArg(description = "Project; omit for all") Optional<String> project) {
        String requestedMethod = method.orElse(null);
        String requestedSignature = signature.orElse(null);
        String requestedDirection = direction.orElse("both");
        boolean requestedTransitive = transitive.orElse(false);
        int requestedDepth = clamp(max_depth.orElse(3), 1, 8);
        int requestedLimit = clamp(limit.orElse(DEFAULT_PAGE_SIZE), 1, 200);
        int requestedOffset = clamp(offset.orElse(0), 0, Integer.MAX_VALUE);
        return forGraphProjects(
                project.orElse(null),
                (p, context) ->
                        routeClassQuery(
                                p,
                                context,
                                target,
                                "get_call_hierarchy",
                                jdbi ->
                                        CallHierarchyCompaction.compactAnswer(
                                                queries.getCallHierarchy(
                                                        jdbi,
                                                        target,
                                                        requestedMethod,
                                                        requestedSignature,
                                                        requestedDirection,
                                                        requestedTransitive,
                                                        requestedDepth,
                                                        scope.orElse("all"),
                                                        requestedLimit,
                                                        requestedOffset))));
    }

    @Tool(readOnly = true, structured = true, description = "Trace state lifecycle.")
    public ObjectNode trace_state_lifecycle(
            @ToolArg(description = "Class or source path") String target,
            @ToolArg(description = "Row limit") Optional<Integer> evidence_limit,
            @ToolArg(description = "Repo") Optional<String> project) {
        int requestedLimit = clamp(evidence_limit.orElse(50), 1, 200);
        return forGraphProjects(
                project.orElse(null),
                (p, context) ->
                        routeClassQuery(
                                p,
                                context,
                                target,
                                "trace_state_lifecycle",
                                jdbi -> queries.traceStateLifecycle(jdbi, target, requestedLimit)));
    }

    @Tool(
            readOnly = true,
            structured = true,
            output = "execution_order",
            description = "Analyze call instruction order in one method.")
    public ObjectNode analyze_execution_order(
            @ToolArg(description = "Class, path, or symbol_id") String target,
            @ToolArg(description = "Method; omit for symbol_id; <init> for constructors")
                    Optional<String> method,
            @ToolArg(description = "Signature/descriptor or (java.lang.String)")
                    Optional<String> signature,
            @ToolArg(description = "Before terms") Optional<String> before_terms,
            @ToolArg(description = "After terms") Optional<String> after_terms,
            @ToolArg(description = "Repo") Optional<String> project) {
        Set<String> before =
                semanticTerms(
                        before_terms.orElse(null),
                        Set.of(
                                "persist",
                                "save",
                                "store",
                                "repository",
                                "persistence",
                                "entitymanager",
                                "dao"));
        Set<String> after =
                semanticTerms(
                        after_terms.orElse(null),
                        Set.of(
                                "dispatch",
                                "submit",
                                "publish",
                                "send",
                                "enqueue",
                                "worker",
                                "invoke",
                                "execute"));
        return forGraphProjects(
                project.orElse(null),
                (p, context) ->
                        routeClassQuery(
                                p,
                                context,
                                target,
                                "analyze_execution_order",
                                jdbi ->
                                        queries.analyzeExecutionOrder(
                                                jdbi,
                                                target,
                                                method.orElse(null),
                                                signature.orElse(null),
                                                before,
                                                after)));
    }

    @Tool(readOnly = true, structured = true, description = "Compare design-host change surfaces.")
    public ObjectNode compare_design_impact(
            @ToolArg(description = "Candidate classes") List<String> candidates,
            @ToolArg(description = "Test depth") Optional<Integer> test_depth,
            @ToolArg(description = "Repo") Optional<String> project) {
        int requestedDepth = clamp(test_depth.orElse(3), 1, 5);
        return forAllProjects(
                project.orElse(null),
                (p, context) -> queries.compareDesignImpact(context, candidates, requestedDepth));
    }

    @Tool(
            readOnly = true,
            structured = true,
            output = "method_overrides",
            description = "Find method overrides in indexed descendants.")
    public ObjectNode find_method_overrides(
            @ToolArg(description = "Class, interface, path, or symbol_id") String target,
            @ToolArg(description = "Declared method; omit for symbol_id") Optional<String> method,
            @ToolArg(description = "Signature/descriptor or (java.lang.String)")
                    Optional<String> signature,
            @ToolArg(description = "Include indirect descendants; default true")
                    Optional<Boolean> transitive,
            @ToolArg(description = "Page size; default 50") Optional<Integer> limit,
            @ToolArg(description = "Page offset") Optional<Integer> offset,
            @ToolArg(description = "Project; omit for all") Optional<String> project) {
        String requestedSignature = signature.orElse(null);
        boolean requestedTransitive = transitive.orElse(true);
        int requestedLimit = clamp(limit.orElse(DEFAULT_PAGE_SIZE), 1, 200);
        int requestedOffset = clamp(offset.orElse(0), 0, Integer.MAX_VALUE);
        return forAllProjects(
                project.orElse(null),
                (p, context) ->
                        routeClassQuery(
                                p,
                                context,
                                target,
                                "find_method_overrides",
                                jdbi ->
                                        queries.findMethodOverrides(
                                                jdbi,
                                                target,
                                                method.orElse(null),
                                                requestedSignature,
                                                requestedTransitive,
                                                requestedLimit,
                                                requestedOffset)));
    }

    @Tool(
            readOnly = true,
            structured = true,
            description =
                    "Find conservative dead-code candidates: unused classes, or private methods/fields without indexed calls/reads.")
    public ObjectNode find_unused(
            @ToolArg(
                            description = "What to find",
                            allowed = {"classes", "methods", "fields"})
                    String kind,
            @ToolArg(description = "Module path filter; omit for all modules")
                    Optional<String> module,
            @ToolArg(description = "Include generated classes; default false")
                    Optional<Boolean> include_generated,
            @ToolArg(description = "Include test classes; default false")
                    Optional<Boolean> include_tests,
            @ToolArg(
                            description =
                                    "Fields only: include written but never read fields; default false")
                    Optional<Boolean> include_write_only,
            @ToolArg(description = "Page size; default 50") Optional<Integer> limit,
            @ToolArg(description = "Page offset") Optional<Integer> offset,
            @ToolArg(description = "Project; omit for all") Optional<String> project) {
        // One advertised tool instead of three near-identical schemas; the per-kind tools stay
        // callable for existing clients.
        return switch (kind) {
            case "classes" ->
                    find_unused_classes(
                            module, include_generated, include_tests, limit, offset, project);
            case "methods" ->
                    find_unused_methods(
                            module, include_generated, include_tests, limit, offset, project);
            case "fields" ->
                    find_unused_fields(
                            module,
                            include_generated,
                            include_tests,
                            include_write_only,
                            limit,
                            offset,
                            project);
            default -> errorResponse("Invalid kind: expected classes, methods, or fields");
        };
    }

    @Tool(
            readOnly = true,
            structured = true,
            listed = false,
            description =
                    "Find conservative candidates for unused indexed classes; not proof of dead code.")
    public ObjectNode find_unused_classes(
            @ToolArg(description = "Module path filter; omit for all modules")
                    Optional<String> module,
            @ToolArg(description = "Include generated classes; default false")
                    Optional<Boolean> include_generated,
            @ToolArg(description = "Include test classes; default false")
                    Optional<Boolean> include_tests,
            @ToolArg(description = "Page size; default 50") Optional<Integer> limit,
            @ToolArg(description = "Page offset") Optional<Integer> offset,
            @ToolArg(description = "Project; omit for all") Optional<String> project) {
        return forAllProjects(
                project.orElse(null),
                (p, context) ->
                        queries.findUnusedClasses(
                                context,
                                module.orElse(null),
                                include_generated.orElse(false),
                                include_tests.orElse(false),
                                clamp(limit.orElse(DEFAULT_PAGE_SIZE), 1, 200),
                                clamp(offset.orElse(0), 0, Integer.MAX_VALUE)));
    }

    @Tool(
            readOnly = true,
            structured = true,
            listed = false,
            description =
                    "Find private methods without indexed inbound calls; conservative dead-code candidates.")
    public ObjectNode find_unused_methods(
            @ToolArg(description = "Module path filter; omit for all modules")
                    Optional<String> module,
            @ToolArg(description = "Include generated classes; default false")
                    Optional<Boolean> include_generated,
            @ToolArg(description = "Include test classes; default false")
                    Optional<Boolean> include_tests,
            @ToolArg(description = "Page size; default 50") Optional<Integer> limit,
            @ToolArg(description = "Page offset") Optional<Integer> offset,
            @ToolArg(description = "Project; omit for all") Optional<String> project) {
        return forAllProjects(
                project.orElse(null),
                (p, context) ->
                        queries.findUnusedMethods(
                                context,
                                module.orElse(null),
                                include_generated.orElse(false),
                                include_tests.orElse(false),
                                clamp(limit.orElse(DEFAULT_PAGE_SIZE), 1, 200),
                                clamp(offset.orElse(0), 0, Integer.MAX_VALUE)));
    }

    @Tool(
            readOnly = true,
            structured = true,
            listed = false,
            description =
                    "Find private fields without indexed reads; conservative dead-code candidates.")
    public ObjectNode find_unused_fields(
            @ToolArg(description = "Module path filter; omit for all modules")
                    Optional<String> module,
            @ToolArg(description = "Include generated classes; default false")
                    Optional<Boolean> include_generated,
            @ToolArg(description = "Include test classes; default false")
                    Optional<Boolean> include_tests,
            @ToolArg(description = "Include fields that are written but never read; default false")
                    Optional<Boolean> include_write_only,
            @ToolArg(description = "Page size; default 50") Optional<Integer> limit,
            @ToolArg(description = "Page offset") Optional<Integer> offset,
            @ToolArg(description = "Project; omit for all") Optional<String> project) {
        return forAllProjects(
                project.orElse(null),
                (p, context) ->
                        queries.findUnusedFields(
                                context,
                                module.orElse(null),
                                include_generated.orElse(false),
                                include_tests.orElse(false),
                                include_write_only.orElse(false),
                                clamp(limit.orElse(DEFAULT_PAGE_SIZE), 1, 200),
                                clamp(offset.orElse(0), 0, Integer.MAX_VALUE)));
    }

    @Tool(
            readOnly = true,
            structured = true,
            description =
                    "Find application/framework entry points, including CDI event observers with event types, qualifiers and transaction phases. For a specific event use kind=observer and event_type; summary is compact, full adds detection evidence.")
    public ObjectNode find_entry_points(
            @ToolArg(
                            description =
                                    "Kind: main, rest_resource, rest_endpoint, observer, scheduled, message_consumer, annotation_processor, service_provider, or all")
                    Optional<String> kind,
            @ToolArg(
                            description =
                                    "For kind=observer: fired event FQCN; includes compatible supertypes and uncertain generic/hierarchy candidates")
                    Optional<String> event_type,
            @ToolArg(
                            description =
                                    "summary (default): compact bounded rows; full: annotation/detection evidence",
                            allowed = {"summary", "full"})
                    Optional<String> detail,
            @ToolArg(description = "Module path filter; omit for all modules")
                    Optional<String> module,
            @ToolArg(description = "Include generated classes; default false")
                    Optional<Boolean> include_generated,
            @ToolArg(description = "Include test classes; default false")
                    Optional<Boolean> include_tests,
            @ToolArg(description = "Page size; default 100") Optional<Integer> limit,
            @ToolArg(description = "Page offset") Optional<Integer> offset,
            @ToolArg(description = "Project; omit for all") Optional<String> project) {
        return forAllProjects(
                project.orElse(null),
                (p, context) ->
                        queries.findEntryPoints(
                                context,
                                kind.orElse(null),
                                module.orElse(null),
                                include_generated.orElse(false),
                                include_tests.orElse(false),
                                clamp(limit.orElse(DEFAULT_PAGE_SIZE), 1, 200),
                                clamp(offset.orElse(0), 0, Integer.MAX_VALUE),
                                event_type.orElse(null),
                                detail.orElse("summary")));
    }

    @Tool(
            readOnly = true,
            structured = true,
            description =
                    "Inspect direct project-module dependencies and transitive classpath visibility.")
    public ObjectNode get_module_graph(
            @ToolArg(
                            description =
                                    "Module path relative to the project root; omit for the complete direct-dependency graph")
                    Optional<String> module,
            @ToolArg(
                            description =
                                    "For a selected module: inbound, outbound, or both (default: both)")
                    Optional<String> direction,
            @ToolArg(description = "Maximum stored visibility distance (default: 2, max: 10)")
                    Optional<Integer> depth,
            @ToolArg(description = "Relations per page (default: 100, max: 200)")
                    Optional<Integer> limit,
            @ToolArg(description = "Result offset for pagination (default: 0)")
                    Optional<Integer> offset,
            @ToolArg(description = "Project; omit for all") Optional<String> project) {
        return forAllProjects(
                project.orElse(null),
                (p, context) ->
                        queries.getModuleGraph(
                                context,
                                module.orElse(null),
                                direction.orElse("both"),
                                clamp(depth.orElse(2), 1, 10),
                                clamp(limit.orElse(DEFAULT_PAGE_SIZE), 1, 200),
                                clamp(offset.orElse(0), 0, Integer.MAX_VALUE)));
    }

    @Tool(
            readOnly = true,
            structured = true,
            description =
                    "List dependency artifacts visible to main/test code from captured classpaths; never runs a build.")
    public ObjectNode get_project_dependencies(
            @ToolArg(description = "Module path relative to the project root; omit for all")
                    Optional<String> module,
            @ToolArg(description = "Classpath source set: main or test; omit for both")
                    Optional<String> source_set,
            @ToolArg(description = "Substring of group, artifact, version, or JAR name")
                    Optional<String> query,
            @ToolArg(description = "Directness filter: direct, transitive, mixed, or unknown")
                    Optional<String> directness,
            @ToolArg(description = "Group-id substring") Optional<String> group,
            @ToolArg(description = "Artifact-id substring") Optional<String> artifact,
            @ToolArg(description = "Declared Maven scope or Gradle configuration")
                    Optional<String> scope,
            @ToolArg(description = "Page size; default 100, max 200") Optional<Integer> limit,
            @ToolArg(description = "Page offset") Optional<Integer> offset,
            @ToolArg(description = "Project; omit for all") Optional<String> project) {
        return forAllProjects(
                project.orElse(null),
                (p, context) ->
                        workspace.enrichProjectDependencies(
                                projectDependencies.getProjectDependencies(
                                        context,
                                        p.root(),
                                        module.orElse(null),
                                        source_set.orElse(null),
                                        query.orElse(null),
                                        directness.orElse(null),
                                        group.orElse(null),
                                        artifact.orElse(null),
                                        scope.orElse(null),
                                        clamp(limit.orElse(DEFAULT_PAGE_SIZE), 1, 200),
                                        clamp(offset.orElse(0), 0, Integer.MAX_VALUE)),
                                p.name()));
    }

    @Tool(
            readOnly = true,
            structured = true,
            description =
                    "List the indexed project tree with module, source-set, lifecycle, and worktree context.")
    public ObjectNode list_project_tree(
            @ToolArg(description = "Repository-relative directory; default project root")
                    Optional<String> path,
            @ToolArg(description = "Tree depth; default 2, max 10") Optional<Integer> depth,
            @ToolArg(description = "Include deleted or historical indexed paths; default false")
                    Optional<Boolean> include_deleted,
            @ToolArg(description = "Entries per page; default 100, max 500")
                    Optional<Integer> limit,
            @ToolArg(description = "Page offset") Optional<Integer> offset,
            @ToolArg(description = "Project; omit for all") Optional<String> project) {
        return forAllProjects(
                project.orElse(null),
                (p, context) ->
                        fileNavigation.listProjectTree(
                                context,
                                path.orElse("."),
                                clamp(depth.orElse(2), 1, 10),
                                include_deleted.orElse(false),
                                clamp(limit.orElse(DEFAULT_PAGE_SIZE), 1, 500),
                                clamp(offset.orElse(0), 0, Integer.MAX_VALUE)));
    }

    @Tool(
            readOnly = true,
            structured = true,
            description =
                    "Search indexed file paths with module, kind, lifecycle, and worktree context.")
    public ObjectNode search_files(
            @ToolArg(description = "Path substring or glob pattern supporting *, **, and ?")
                    String pattern,
            @ToolArg(description = "Exact module path; omit for all") Optional<String> module,
            @ToolArg(description = "Exact indexed kind, e.g. java, kotlin, or resource")
                    Optional<String> kind,
            @ToolArg(
                            description =
                                    "Repository-relative directory prefix; omit for the project root")
                    Optional<String> directory,
            @ToolArg(description = "File extension with or without a leading dot, e.g. java")
                    Optional<String> extension,
            @ToolArg(description = "Include deleted or historical indexed paths; default false")
                    Optional<Boolean> include_deleted,
            @ToolArg(description = "Results per page; default 50, max 200") Optional<Integer> limit,
            @ToolArg(description = "Page offset") Optional<Integer> offset,
            @ToolArg(description = "Project; omit for all") Optional<String> project) {
        return forAllProjects(
                project.orElse(null),
                (p, context) ->
                        fileNavigation.searchFiles(
                                context,
                                pattern,
                                module.orElse(null),
                                kind.orElse(null),
                                directory.orElse(null),
                                extension.orElse(null),
                                include_deleted.orElse(false),
                                clamp(limit.orElse(DEFAULT_PAGE_SIZE), 1, 200),
                                clamp(offset.orElse(0), 0, Integer.MAX_VALUE)));
    }

    @Tool(
            readOnly = true,
            structured = true,
            description =
                    "Inspect the live Git branch, indexed versus current commit, and dirty worktree files.")
    public ObjectNode get_worktree_status(
            @ToolArg(
                            description =
                                    "Status filter: added, modified, deleted, untracked, or conflicting")
                    Optional<String> status,
            @ToolArg(description = "Results per page; default 100, max 500")
                    Optional<Integer> limit,
            @ToolArg(description = "Page offset") Optional<Integer> offset,
            @ToolArg(description = "Project; omit for all") Optional<String> project) {
        return forAllProjects(
                project.orElse(null),
                (p, context) ->
                        worktreeStatus.getWorktreeStatus(
                                context,
                                p.root(),
                                status.orElse(null),
                                clamp(limit.orElse(DEFAULT_PAGE_SIZE), 1, 500),
                                clamp(offset.orElse(0), 0, Integer.MAX_VALUE)));
    }

    @Tool(
            readOnly = true,
            structured = true,
            output = "position_symbol",
            description =
                    "Resolve the Java or Kotlin identifier at a live source position to indexed declarations.")
    public ObjectNode get_symbol_at_position(
            @ToolArg(description = "Repository-relative Java or Kotlin source path") String path,
            @ToolArg(description = "One-based source line") Integer line,
            @ToolArg(description = "One-based source column") Integer column,
            @ToolArg(description = "Project; omit for all") Optional<String> project) {
        return forGraphProjects(
                project.orElse(null),
                (p, context) ->
                        positionSymbols.getSymbolAtPosition(context, p.root(), path, line, column));
    }

    @Tool(
            readOnly = true,
            structured = true,
            description =
                    "Search class and member declarations indexed from external dependency bytecode.")
    public ObjectNode search_external_symbols(
            @ToolArg(description = "Symbol name or signature pattern; supports * wildcard")
                    String pattern,
            @ToolArg(
                            description =
                                    "Kind: class, interface, annotation, enum, record, field, constructor, method, or all")
                    Optional<String> kind,
            @ToolArg(
                            description =
                                    "External class short name or FQCN; required for field, constructor, and method searches")
                    Optional<String> class_name,
            @ToolArg(description = "Dependency package prefix or wildcard")
                    Optional<String> library,
            @ToolArg(description = "Match mode: exact, prefix, or contains (default)")
                    Optional<String> match_mode,
            @ToolArg(description = "Include full dependency JAR paths; default false")
                    Optional<Boolean> include_occurrences,
            @ToolArg(description = "Results per page; default 50, max 200") Optional<Integer> limit,
            @ToolArg(description = "Page offset") Optional<Integer> offset,
            @ToolArg(description = "Project; omit for all") Optional<String> project) {
        return forAllProjects(
                project.orElse(null),
                (p, context) ->
                        externalSymbols.search(
                                context,
                                p.root(),
                                pattern,
                                kind.orElse(null),
                                class_name.orElse(null),
                                library.orElse(null),
                                match_mode.orElse("contains"),
                                include_occurrences.orElse(false),
                                clamp(limit.orElse(DEFAULT_PAGE_SIZE), 1, 200),
                                clamp(offset.orElse(0), 0, Integer.MAX_VALUE)));
    }

    @Tool(
            readOnly = true,
            structured = true,
            description =
                    "Inspect dependency class members, annotations and defaults for library source/decompile evidence. detail=summary by default; source returns only locally available companion source evidence; full adds the source excerpt; bytecode adds bounded bytecode calls and constants. Runtime activation is not proven.")
    public ObjectNode get_external_symbol_details(
            @ToolArg(description = "External class short name or FQCN; up to 5 comma-separated")
                    String class_name,
            @ToolArg(
                            description =
                                    "summary (default, with members), full (adds source), source (source excerpt only), bytecode (full plus bytecode calls)",
                            allowed = {"summary", "full", "source", "bytecode"})
                    Optional<String> detail,
            @ToolArg(
                            description =
                                    "Method name: only its members and bytecode; class name for constructors")
                    Optional<String> method,
            @ToolArg(description = "Members per page; default 20, max 200") Optional<Integer> limit,
            @ToolArg(description = "Member page offset") Optional<Integer> offset,
            @ToolArg(description = "Project; omit for all") Optional<String> project) {
        return forAllProjects(
                project.orElse(null),
                (p, context) ->
                        externalSymbols.details(
                                context,
                                p.root(),
                                class_name,
                                clamp(limit.orElse(20), 1, 200),
                                clamp(offset.orElse(0), 0, Integer.MAX_VALUE),
                                detail.orElse("summary"),
                                method.orElse(null)));
    }

    @Tool(readOnly = true, structured = true, description = "Inspect package dependency coupling.")
    public ObjectNode get_package_graph(
            @ToolArg(description = "Package name/suffix; omit for all")
                    Optional<String> package_name,
            @ToolArg(description = "inbound, outbound, or both") Optional<String> direction,
            @ToolArg(description = "Module filter") Optional<String> module,
            @ToolArg(description = "Include generated classes") Optional<Boolean> include_generated,
            @ToolArg(description = "Include test classes") Optional<Boolean> include_tests,
            @ToolArg(description = "Page size; default 100") Optional<Integer> limit,
            @ToolArg(description = "Page offset") Optional<Integer> offset,
            @ToolArg(description = "Project; omit for all") Optional<String> project) {
        return forAllProjects(
                project.orElse(null),
                (p, context) ->
                        queries.getPackageGraph(
                                context,
                                package_name.orElse(null),
                                direction.orElse("both"),
                                module.orElse(null),
                                include_generated.orElse(false),
                                include_tests.orElse(false),
                                clamp(limit.orElse(DEFAULT_PAGE_SIZE), 1, 200),
                                clamp(offset.orElse(0), 0, Integer.MAX_VALUE)));
    }

    @Tool(
            readOnly = true,
            structured = true,
            description = "Find package or module dependency violations.")
    public ObjectNode find_architecture_violations(
            @ToolArg(description = "package (default) or module") Optional<String> scope,
            @ToolArg(description = "Source glob; '..' includes subpackages") String from,
            @ToolArg(description = "Forbidden target globs") List<String> forbidden,
            @ToolArg(description = "Comma-separated dependency kinds") Optional<String> kinds,
            @ToolArg(description = "Page size") Optional<Integer> limit,
            @ToolArg(description = "Page offset") Optional<Integer> offset,
            @ToolArg(description = "Project; omit for all") Optional<String> project) {
        return forAllProjects(
                project.orElse(null),
                (p, context) ->
                        queries.findArchitectureViolations(
                                context,
                                scope.orElse("package"),
                                from,
                                forbidden,
                                kinds.map(
                                                value ->
                                                        java.util.Arrays.stream(value.split(","))
                                                                .map(String::strip)
                                                                .filter(item -> !item.isEmpty())
                                                                .toList())
                                        .orElse(List.of()),
                                false,
                                false,
                                clamp(limit.orElse(DEFAULT_PAGE_SIZE), 1, 200),
                                clamp(offset.orElse(0), 0, Integer.MAX_VALUE)));
    }

    @Tool(
            readOnly = true,
            structured = true,
            description = "Find class or module dependency cycles.")
    public ObjectNode find_cycles(
            @ToolArg(
                            description =
                                    "class (default), module, cdi (injection cycles), or a class or package name")
                    Optional<String> scope,
            @ToolArg(description = "Class-scope module filter") Optional<String> module,
            @ToolArg(description = "Include generated classes") Optional<Boolean> include_generated,
            @ToolArg(description = "Include test classes") Optional<Boolean> include_tests,
            @ToolArg(description = "Page size; default 20") Optional<Integer> limit,
            @ToolArg(description = "Page offset") Optional<Integer> offset,
            @ToolArg(description = "Project; omit for all") Optional<String> project) {
        return forAllProjects(
                project.orElse(null),
                (p, context) ->
                        GraphCompaction.cycles(
                                queries.findCycles(
                                        context,
                                        scope.orElse("class"),
                                        module.orElse(null),
                                        include_generated.orElse(false),
                                        include_tests.orElse(false),
                                        clamp(limit.orElse(20), 1, 100),
                                        clamp(offset.orElse(0), 0, Integer.MAX_VALUE))));
    }

    @Tool(
            readOnly = true,
            structured = true,
            description =
                    "Compare retained indexes: structural changes, JVM API compatibility and consumer impact.")
    public ObjectNode compare_index(
            @ToolArg(description = "Index id or commit; default previous")
                    Optional<String> baseline,
            @ToolArg(description = "Details per category; default 50") Optional<Integer> limit,
            @ToolArg(description = "Project; omit for all") Optional<String> project) {
        return forAllProjects(
                project.orElse(null),
                (p, context) ->
                        queries.compareIndex(
                                context,
                                p.root(),
                                baseline.orElse(null),
                                clamp(limit.orElse(DEFAULT_PAGE_SIZE), 1, 200)));
    }

    @Tool(
            readOnly = true,
            structured = true,
            description =
                    "Inspect build integration and freshness; detail=full returns paged evidence. Never runs a build.")
    public ObjectNode get_build_status(
            @ToolArg(
                            description = "Response detail; default summary",
                            allowed = {"summary", "full"})
                    Optional<String> detail,
            @ToolArg(description = "Exact repository-relative module filter")
                    Optional<String> module,
            @ToolArg(
                            description =
                                    "Exact source-set evidence filter; module readiness still includes all source sets")
                    Optional<String> source_set,
            @ToolArg(description = "Items per evidence inventory; default 10, max 100")
                    Optional<Integer> limit,
            @ToolArg(description = "Evidence inventory offset; requires detail=full")
                    Optional<Integer> offset,
            @ToolArg(description = "Project; omit for all") Optional<String> project) {
        String presentation = detail.orElse("summary");
        if (!java.util.Set.of("summary", "full").contains(presentation))
            return errorResponse("Invalid detail: expected summary or full");
        if (offset.orElse(0) < 0 || offset.orElse(0) > 0 && !presentation.equals("full"))
            return errorResponse("offset must be nonnegative and requires detail=full");
        return forConfiguredProjects(
                project.orElse(null),
                p -> {
                    var resolution = registry.resolve(p.name());
                    if (!resolution.projects().isEmpty()) {
                        var entry = resolution.projects().getFirst();
                        return entry.read(
                                context ->
                                        BuildStatusQueries.present(
                                                queries.getBuildStatus(
                                                        context, p.root(), module.orElse(null)),
                                                p.root(),
                                                p.name(),
                                                presentation,
                                                module.orElse(null),
                                                source_set.orElse(null),
                                                clamp(limit.orElse(10), 1, 100),
                                                offset.orElse(0)));
                    }
                    if (resolution.issues().isEmpty())
                        return errorResponse(String.join("; ", resolution.errors()));
                    var result =
                            ProjectAvailabilityResponses.details(resolution.issues().getFirst());
                    result.set(
                            "diagnostics", queries.getBuildProblems(p.root(), "all", null, 20, 0));
                    return BuildStatusQueries.present(
                            result.toString(),
                            p.root(),
                            p.name(),
                            presentation,
                            module.orElse(null),
                            source_set.orElse(null),
                            clamp(limit.orElse(10), 1, 100),
                            offset.orElse(0));
                });
    }

    @Tool(
            readOnly = true,
            structured = true,
            description = "Read errors captured by the last Maven or Gradle build.")
    public ObjectNode get_build_problems(
            @ToolArg(description = "Severity: all, error, or warning") Optional<String> severity,
            @ToolArg(description = "Exact module filter") Optional<String> module,
            @ToolArg(description = "Limit; max 200") Optional<Integer> limit,
            @ToolArg(description = "Offset") Optional<Integer> offset,
            @ToolArg(description = "Project; omit for all") Optional<String> project) {
        return forConfiguredProjects(
                project.orElse(null),
                p ->
                        queries.getBuildProblems(
                                p.root(),
                                severity.orElse("all"),
                                module.orElse(null),
                                clamp(limit.orElse(DEFAULT_PAGE_SIZE), 1, 200),
                                clamp(offset.orElse(0), 0, Integer.MAX_VALUE)));
    }

    @Tool(
            readOnly = true,
            structured = true,
            description =
                    "Read last-build diagnostics for repository-relative source files; never runs a build.")
    public ObjectNode get_file_problems(
            @ToolArg(description = "Repository-relative source paths") List<String> paths,
            @ToolArg(description = "Severity: all, error, or warning") Optional<String> severity,
            @ToolArg(description = "Limit; max 200") Optional<Integer> limit,
            @ToolArg(description = "Offset") Optional<Integer> offset,
            @ToolArg(description = "Project; omit for all") Optional<String> project) {
        if (paths.isEmpty()) return errorResponse("paths must not be empty");
        return forConfiguredProjects(
                project.orElse(null),
                p ->
                        queries.getFileProblems(
                                p.root(),
                                paths,
                                severity.orElse("all"),
                                clamp(limit.orElse(DEFAULT_PAGE_SIZE), 1, 200),
                                clamp(offset.orElse(0), 0, Integer.MAX_VALUE)));
    }

    @Tool(
            readOnly = true,
            structured = true,
            description =
                    "Inspect dependencies injected INTO a bean and their resolution candidates. For consumers injecting a type/interface, use find_usages instead.")
    public ObjectNode list_injection_points(
            @ToolArg(description = "Bean class name (short or FQCN)") String target,
            @ToolArg(description = "Project from get_overview; omit for all")
                    Optional<String> project) {
        return forAllProjects(
                project.orElse(null),
                (p, context) ->
                        InjectionPointDefaults.compact(
                                routeClassQuery(
                                        p,
                                        context,
                                        target,
                                        "list_injection_points",
                                        jdbi -> queries.getInjectionPoints(jdbi, target))));
    }

    @Tool(
            readOnly = true,
            structured = true,
            description =
                    "Rank files/classes by Git churn with lifecycle, authors, dates, and worktree changes.")
    public ObjectNode find_git_hotspots(
            @ToolArg(description = "Max results (default: 10)") Optional<Integer> limit,
            @ToolArg(description = "Only commits after this date, ISO format YYYY-MM-DD")
                    Optional<String> since,
            @ToolArg(description = "Include deleted/historical paths (default: false)")
                    Optional<Boolean> include_historical,
            @ToolArg(description = "Result offset for pagination (default: 0)")
                    Optional<Integer> offset,
            @ToolArg(description = "Project from get_overview; omit for all")
                    Optional<String> project) {
        return forAllProjects(
                project.orElse(null),
                (p, context) ->
                        queries.getHotspots(
                                context,
                                clamp(limit.orElse(10), 1, 100),
                                clamp(offset.orElse(0), 0, Integer.MAX_VALUE),
                                since.orElse(null),
                                include_historical.orElse(false)));
    }

    @Tool(
            readOnly = true,
            structured = true,
            description = "Get commit history and authors for one current class or file.")
    public ObjectNode get_file_history(
            @ToolArg(description = "Class name (short or FQCN), project path, or repository path")
                    String target,
            @ToolArg(description = "Max commits to return (default: 10)") Optional<Integer> limit,
            @ToolArg(description = "Result offset for pagination (default: 0)")
                    Optional<Integer> offset,
            @ToolArg(description = "Project from get_overview; omit for all")
                    Optional<String> project) {
        return forAllProjects(
                project.orElse(null),
                (p, context) ->
                        queries.getFileHistory(
                                context,
                                target,
                                clamp(limit.orElse(10), 1, 100),
                                clamp(offset.orElse(0), 0, Integer.MAX_VALUE)));
    }

    @Tool(
            readOnly = true,
            structured = true,
            description =
                    "Resolve up to 20 names/paths across the tree and Git history, deleted paths included.")
    public ObjectNode resolve_entities(
            @ToolArg(description = "Class names, file names, or repository paths to resolve")
                    List<String> targets,
            @ToolArg(description = "Project from get_overview; omit for all")
                    Optional<String> project) {
        return forAllProjects(
                project.orElse(null), (p, context) -> queries.resolveEntities(context, targets));
    }

    @Tool(
            readOnly = true,
            structured = true,
            description =
                    "Find files that frequently change with a class/path and report coupling ratios.")
    public ObjectNode find_co_changed_files(
            @ToolArg(description = "Class name (short or FQCN), project path, or repository path")
                    String target,
            @ToolArg(description = "Max results (default: 10)") Optional<Integer> limit,
            @ToolArg(description = "Project from get_overview; omit for all")
                    Optional<String> project) {
        return forAllProjects(
                project.orElse(null),
                (p, context) ->
                        queries.getCoChanges(context, target, clamp(limit.orElse(10), 1, 100)));
    }

    @Tool(
            readOnly = true,
            structured = true,
            description = "Get recent commits and their changed files/classes.")
    public ObjectNode get_recent_changes(
            @ToolArg(description = "Number of recent commits to inspect (default: 10)")
                    Optional<Integer> commits,
            @ToolArg(description = "Changed files per page (default: 200, max: 200)")
                    Optional<Integer> file_limit,
            @ToolArg(description = "Changed-file offset (default: 0)")
                    Optional<Integer> file_offset,
            @ToolArg(description = "Include commit and resolved-class details (default: true)")
                    Optional<Boolean> details,
            @ToolArg(description = "Project from get_overview; omit for all")
                    Optional<String> project) {
        return forAllProjects(
                project.orElse(null),
                (p, context) ->
                        queries.getRecentChanges(
                                context,
                                clamp(commits.orElse(10), 1, 200),
                                clamp(file_limit.orElse(200), 1, 200),
                                clamp(file_offset.orElse(0), 0, Integer.MAX_VALUE),
                                details.orElse(true)));
    }

    @Tool(
            readOnly = true,
            structured = true,
            description =
                    "Inspect ordered META-INF/services providers with lines and order-sensitivity analysis.")
    public ObjectNode inspect_service_descriptors(
            @ToolArg(
                            description =
                                    "Optional service FQCN or short name, e.g. javax.annotation.processing.Processor")
                    Optional<String> service,
            @ToolArg(description = "Project from get_overview; omit for all")
                    Optional<String> project) {
        return forAllProjects(
                project.orElse(null),
                (p, context) -> queries.inspectServiceDescriptors(context, service.orElse(null)));
    }

    @Tool(
            readOnly = true,
            structured = true,
            description = "Config refs; declared view adds safe source scalars.")
    public ObjectNode find_configuration_references(
            @ToolArg(description = "Key or * wildcard") Optional<String> key,
            @ToolArg(description = "Consumer class") Optional<String> class_name,
            @ToolArg(description = "all/property/prefix/persistence") Optional<String> kind,
            @ToolArg(description = "Module") Optional<String> module,
            @ToolArg(description = "Limit; max 200") Optional<Integer> limit,
            @ToolArg(description = "Offset") Optional<Integer> offset,
            @ToolArg(description = "index(default) or declared") Optional<String> view,
            @ToolArg(description = "Project; omit for all") Optional<String> project) {
        return forGraphProjects(
                project.orElse(null),
                (p, context) ->
                        ConfigurationRowDefaults.compact(
                                ConfigurationEvidenceCompaction.compactAnswer(
                                        queries.findConfigurationReferences(
                                                context,
                                                key.orElse(null),
                                                class_name.orElse(null),
                                                kind.orElse("all"),
                                                module.orElse(null),
                                                clamp(limit.orElse(DEFAULT_PAGE_SIZE), 1, 200),
                                                clamp(offset.orElse(0), 0, Integer.MAX_VALUE),
                                                view.orElse("index")))));
    }

    @Tool(
            readOnly = true,
            structured = true,
            description =
                    "Find classpath resources and programmatic consumers without reading resource contents.")
    public ObjectNode find_resource_references(
            @ToolArg(description = "Resource path or * wildcard, e.g. templates/order.html")
                    String path,
            @ToolArg(description = "Consumer class FQCN or short name") Optional<String> class_name,
            @ToolArg(description = "Exact module filter") Optional<String> module,
            @ToolArg(description = "Limit; max 200") Optional<Integer> limit,
            @ToolArg(description = "Offset") Optional<Integer> offset,
            @ToolArg(description = "Project; omit for all") Optional<String> project) {
        return forAllProjects(
                project.orElse(null),
                (p, context) ->
                        queries.findResourceReferences(
                                context,
                                path,
                                class_name.orElse(null),
                                module.orElse(null),
                                clamp(limit.orElse(DEFAULT_PAGE_SIZE), 1, 200),
                                clamp(offset.orElse(0), 0, Integer.MAX_VALUE)));
    }

    @Tool(
            readOnly = true,
            structured = true,
            output = "overview",
            description =
                    "Start code analysis here. Omit arguments for single-project or unknown server mode. Only servers launched with --workspace support view=compact for a paginated map, then project=<name> for full details. Follow retry_with on mode errors and change_session for code changes.")
    public ObjectNode get_overview(
            @ToolArg(
                            description =
                                    "Include diagnostic samples and all hub rankings (default: false)")
                    Optional<Boolean> details,
            @ToolArg(description = "Project to query; omit for all") Optional<String> project,
            @ToolArg(
                            description = "full (default) or compact (workspace map)",
                            allowed = {"full", "compact"})
                    Optional<String> view,
            @ToolArg(description = "Compact view page size (default 20, max 50)")
                    Optional<Integer> limit,
            @ToolArg(description = "Compact view offset (default 0)") Optional<Integer> offset) {
        if (view.orElse("full").equals("compact")) {
            if (project.isPresent() || details.orElse(false)) {
                return errorResponse(
                        "Compact view is a workspace map: omit project and details=true; use view=full for project details.");
            }
            return workspace.getCompactOverview(
                    clamp(limit.orElse(20), 1, 50), clamp(offset.orElse(0), 0, Integer.MAX_VALUE));
        }
        if (!view.orElse("full").equals("full") || limit.isPresent() || offset.isPresent()) {
            return errorResponse("Use view=compact for pagination; view must be full or compact.");
        }
        return forAllProjects(
                project.orElse(null),
                (p, context) -> queries.getOverview(context, details.orElse(false)));
    }

    public ObjectNode get_overview(Optional<Boolean> details, Optional<String> project) {
        return get_overview(details, project, Optional.empty(), Optional.empty(), Optional.empty());
    }

    @Tool(
            readOnly = true,
            structured = true,
            description =
                    "Search current classes by wildcard name with source, origin, module, and bean context.")
    public ObjectNode search_classes(
            @ToolArg(description = "Class name pattern with * wildcard, e.g. *Service")
                    String pattern,
            @ToolArg(
                            description =
                                    "Module path filter relative to the project root, or '.' for the root module")
                    Optional<String> module,
            @ToolArg(description = "Source set filter, e.g. main or test")
                    Optional<String> source_set,
            @ToolArg(description = "Max results (default: 30)") Optional<Integer> limit,
            @ToolArg(description = "Result offset for pagination (default: 0)")
                    Optional<Integer> offset,
            @ToolArg(description = "Project from get_overview; omit for all")
                    Optional<String> project) {
        return forAllProjects(
                project.orElse(null),
                (p, context) ->
                        queries.searchClasses(
                                context,
                                pattern,
                                module.orElse(null),
                                source_set.orElse(null),
                                clamp(limit.orElse(30), 1, 100),
                                clamp(offset.orElse(0), 0, Integer.MAX_VALUE)));
    }

    @Tool(
            readOnly = true,
            structured = true,
            description =
                    "Find classes carrying an annotation directly or "
                            + "through a resolvable meta-annotation.")
    public ObjectNode get_annotated_classes(
            @ToolArg(description = "Annotation short name or FQCN, with optional @ prefix")
                    String annotation,
            @ToolArg(description = "Include meta-annotation matches (default: true)")
                    Optional<Boolean> include_meta_annotations,
            @ToolArg(description = "Max results (default: 50)") Optional<Integer> limit,
            @ToolArg(description = "Result offset for pagination (default: 0)")
                    Optional<Integer> offset,
            @ToolArg(description = "Project from get_overview; omit for all")
                    Optional<String> project) {
        return forAllProjects(
                project.orElse(null),
                (p, context) ->
                        queries.getAnnotatedClasses(
                                context,
                                annotation,
                                include_meta_annotations.orElse(true),
                                clamp(limit.orElse(DEFAULT_PAGE_SIZE), 1, 100),
                                clamp(offset.orElse(0), 0, Integer.MAX_VALUE)));
    }

    @Tool(
            readOnly = true,
            structured = true,
            description = "Find annotated type, method, field, and constructor declarations.")
    public ObjectNode find_annotated_symbols(
            @ToolArg(description = "Annotation short name or FQCN, with optional @ prefix")
                    String annotation,
            @ToolArg(description = "Kind: all, type, method, field, constructor, or parameter")
                    Optional<String> kind,
            @ToolArg(description = "Include type meta-annotation matches (default: true)")
                    Optional<Boolean> include_meta_annotations,
            @ToolArg(description = "Max results (default: 50, max: 200)") Optional<Integer> limit,
            @ToolArg(description = "Result offset for pagination (default: 0)")
                    Optional<Integer> offset,
            @ToolArg(description = "Project from get_overview; omit for all")
                    Optional<String> project) {
        return forAllProjects(
                project.orElse(null),
                (p, context) ->
                        queries.findAnnotatedSymbols(
                                context,
                                annotation,
                                kind.orElse("all"),
                                include_meta_annotations.orElse(true),
                                clamp(limit.orElse(DEFAULT_PAGE_SIZE), 1, 200),
                                clamp(offset.orElse(0), 0, Integer.MAX_VALUE)));
    }

    @Tool(readOnly = true, structured = true, description = "Find Spring MVC and JAX-RS routes.")
    public ObjectNode find_framework_endpoints(
            @ToolArg(description = "spring, jax-rs, or all") Optional<String> framework,
            @ToolArg(description = "HTTP method") Optional<String> http_method,
            @ToolArg(description = "Route path prefix") Optional<String> path,
            @ToolArg(description = "Module filter") Optional<String> module,
            @ToolArg(description = "Include generated") Optional<Boolean> include_generated,
            @ToolArg(description = "Include tests") Optional<Boolean> include_tests,
            @ToolArg(description = "Limit; max 100") Optional<Integer> limit,
            @ToolArg(description = "Offset") Optional<Integer> offset,
            @ToolArg(description = "Project") Optional<String> project) {
        return forGraphProjects(
                project.orElse(null),
                (p, context) ->
                        queries.findFrameworkEndpoints(
                                context,
                                framework.orElse(null),
                                http_method.orElse(null),
                                path.orElse(null),
                                module.orElse(null),
                                include_generated.orElse(false),
                                include_tests.orElse(false),
                                clamp(limit.orElse(DEFAULT_PAGE_SIZE), 1, 100),
                                clamp(offset.orElse(0), 0, Integer.MAX_VALUE)));
    }

    @Tool(
            readOnly = true,
            structured = true,
            description =
                    "Score class/file change risk from coupling, churn, bus factor and fan-in/out.")
    public ObjectNode assess_change_risk(
            @ToolArg(
                            description =
                                    "Class name (short or FQCN), or any project/repository file path")
                    String target,
            @ToolArg(description = "Project from get_overview; omit for all")
                    Optional<String> project) {
        return forAllProjects(
                project.orElse(null),
                (p, context) ->
                        routeClassQuery(
                                p,
                                context,
                                target,
                                "assess_change_risk",
                                jdbi -> queries.getRisk(jdbi, target)));
    }

    @Tool(
            readOnly = true,
            structured = true,
            description = "Inspect third-party types used by a class or classes using a library.")
    public ObjectNode list_external_dependencies(
            @ToolArg(description = "Class (short or FQCN); omit for a project-wide library summary")
                    Optional<String> target,
            @ToolArg(description = "Library package prefix, e.g. com.fasterxml.jackson")
                    Optional<String> library,
            @ToolArg(description = "Max results for library summary (default: 20)")
                    Optional<Integer> limit,
            @ToolArg(description = "Project from get_overview; omit for all")
                    Optional<String> project) {
        String requestedTarget = target.orElse(null);
        String requestedLibrary = library.orElse(null);
        int requestedLimit = clamp(limit.orElse(20), 1, 100);
        return forAllProjects(
                project.orElse(null),
                (p, context) ->
                        requestedTarget == null
                                ? queries.getExternalDeps(
                                        context, null, requestedLibrary, requestedLimit)
                                : routeClassQuery(
                                        p,
                                        context,
                                        requestedTarget,
                                        "list_external_dependencies",
                                        jdbi ->
                                                queries.getExternalDeps(
                                                        jdbi,
                                                        requestedTarget,
                                                        requestedLibrary,
                                                        requestedLimit)));
    }

    private ObjectNode routeClassQuery(
            ProjectRegistry.ProjectEntry project,
            ReadQueryContext context,
            String target,
            String operation,
            Function<ReadQueryContext, ObjectNode> query) {
        return workspace.routeMissingClassQuery(
                query.apply(context), project.name(), target, operation, query, context.hasGraph());
    }

    private ObjectNode forConfiguredProjects(
            String selector,
            Function<org.treblereel.mcp.workspace.ProjectScope.Project, ObjectNode> query) {
        var projects = registry.configuredProjects(selector);
        if (projects.isEmpty()) {
            var resolution = registry.resolve(selector);
            if (!resolution.issues().isEmpty())
                return ProjectAvailabilityResponses.errorNode(resolution.issues());
            return errorResponse(
                    selector == null
                            ? "No projects configured"
                            : "Project '"
                                    + selector
                                    + "' not found. Available: "
                                    + registry.configuredProjectNames());
        }
        if (projects.size() == 1) {
            var project = projects.getFirst();
            try {
                return query.apply(project);
            } catch (Exception failure) {
                return errorResponse(
                        "Project '"
                                + project.name()
                                + "': "
                                + ProjectRegistry.safeMessage(failure));
            }
        }
        var result = JSON.createObjectNode();
        var values = result.putArray("projects");
        for (var project : projects) {
            var node = values.addObject().put("project", project.name());
            try {
                node.set("data", query.apply(project));
            } catch (Exception failure) {
                node.put("error", ProjectRegistry.safeMessage(failure));
            }
        }
        return result;
    }

    private ObjectNode forGraphProjects(
            String projectFilter,
            BiFunction<ProjectRegistry.ProjectEntry, ReadQueryContext, ObjectNode> perProject) {
        return forAllProjects(projectFilter, perProject, true);
    }

    private ObjectNode forAllProjects(
            String projectFilter,
            BiFunction<ProjectRegistry.ProjectEntry, ReadQueryContext, ObjectNode> perProject) {
        return forAllProjects(projectFilter, perProject, false);
    }

    private ObjectNode forAllProjects(
            String projectFilter,
            BiFunction<ProjectRegistry.ProjectEntry, ReadQueryContext, ObjectNode> perProject,
            boolean withGraph) {
        boolean filtered = projectFilter != null && !projectFilter.isBlank();
        ProjectQueryExecutor.Batch batch = executor.execute(projectFilter, perProject, withGraph);
        ProjectRegistry.Resolution resolution = batch.resolution();
        List<ProjectRegistry.ProjectEntry> projects = resolution.projects();
        List<String> errors = resolution.errors();
        if (filtered && projects.isEmpty()) {
            if (!resolution.issues().isEmpty()) {
                return ProjectAvailabilityResponses.errorNode(resolution.issues().getFirst());
            }
            if (!errors.isEmpty()) {
                return errorResponse(String.join("; ", errors));
            }
            String filter = projectFilter.strip();
            List<String> available = registry.configuredProjectNames();
            return errorResponse("Project '" + filter + "' not found. Available: " + available);
        }
        if (projects.isEmpty() && errors.isEmpty()) {
            return errorResponse("No projects configured. Start quill with --project <path>.");
        }
        if (projects.isEmpty() && !resolution.issues().isEmpty()) {
            return ProjectAvailabilityResponses.errorNode(resolution.issues());
        }
        if (filtered) {
            errors = List.of();
        }
        if (projects.size() == 1 && errors.isEmpty()) {
            ProjectQueryExecutor.QueryResult result = batch.results().getFirst();
            return result.error() == null
                    ? appendProjectWarnings(result.json(), resolution.issues())
                    : errorResponse("Project '" + result.project() + "': " + result.error());
        }

        ObjectNode root = JSON.createObjectNode();
        appendProjectResults(root, batch.results());
        if (!errors.isEmpty()) {
            Set<String> issueMessages =
                    resolution.issues().stream()
                            .map(ProjectRegistry.ProjectIssue::legacyMessage)
                            .collect(java.util.stream.Collectors.toSet());
            WorkspaceNotices.append(
                    root, errors.stream().filter(error -> !issueMessages.contains(error)).toList());
        }
        if (!resolution.issues().isEmpty()) {
            Set<String> queryable =
                    projects.stream()
                            .map(ProjectRegistry.ProjectEntry::name)
                            .collect(java.util.stream.Collectors.toSet());
            List<ProjectRegistry.ProjectIssue> warnings =
                    resolution.issues().stream()
                            .filter(issue -> queryable.contains(issue.project()))
                            .toList();
            List<ProjectRegistry.ProjectIssue> unavailable =
                    resolution.issues().stream()
                            .filter(issue -> !queryable.contains(issue.project()))
                            .toList();
            ProjectAvailabilityResponses.append(root, "project_warnings", warnings);
            ProjectAvailabilityResponses.append(root, unavailable);
            ProjectAvailabilityResponses.compactUnrelatedWarnings(root);
        }
        return root;
    }

    private static final int EMPTY_PROJECT_EXAMPLES = 5;

    /**
     * Combines per-project answers: projects with results in full; failures and not-found answers
     * counted in skipped_projects; answers with nothing found ({@code total: 0}) collapsed into
     * projects_without_matches. casehub workspace search_classes (2026-11-21): 32 of 33 entries
     * were empty, about 890 characters each. With no result anywhere one empty answer stays whole,
     * as it may explain the empty result.
     */
    static void appendProjectResults(
            ObjectNode root, List<ProjectQueryExecutor.QueryResult> projectResults) {
        List<ProjectQueryExecutor.QueryResult> hits = new ArrayList<>();
        List<ProjectQueryExecutor.QueryResult> empty = new ArrayList<>();
        List<ProjectQueryExecutor.QueryResult> misses = new ArrayList<>();
        for (ProjectQueryExecutor.QueryResult result : projectResults) {
            if (result.error() != null || isNotFoundError(result.json())) misses.add(result);
            else if (emptyResult(result.json())) empty.add(result);
            else hits.add(result);
        }
        List<ProjectQueryExecutor.QueryResult> shown = hits;
        if (shown.isEmpty() && !empty.isEmpty()) shown = List.of(empty.getFirst());
        else if (shown.isEmpty()) shown = misses;

        ArrayNode results = root.putArray("projects");
        for (ProjectQueryExecutor.QueryResult result : shown) {
            ObjectNode wrapper = results.addObject().put("project", result.project());
            try {
                if (result.error() != null) wrapper.put("error", result.error());
                else wrapper.set("data", result.json());
            } catch (Exception error) {
                wrapper.put("error", error.getMessage());
            }
        }
        if (!empty.isEmpty()) {
            ObjectNode collapsed = root.putObject("projects_without_matches");
            collapsed.put("count", empty.size());
            ArrayNode examples = collapsed.putArray("examples");
            empty.stream()
                    .limit(EMPTY_PROJECT_EXAMPLES)
                    .forEach(result -> examples.add(result.project()));
            collapsed.put("has_more", empty.size() > EMPTY_PROJECT_EXAMPLES);
        }
        if (!misses.isEmpty() && shown != misses) root.put("skipped_projects", misses.size());
    }

    /** An answer that found nothing: a list tool's {@code total} of 0. */
    private static boolean emptyResult(ObjectNode answer) {
        return answer != null
                && answer.path("total").isNumber()
                && answer.path("total").asInt() == 0;
    }

    private static ObjectNode appendProjectWarnings(
            ObjectNode root, List<ProjectRegistry.ProjectIssue> issues) {
        // Before the warnings are compacted: the directive takes what it waits for from them.
        org.treblereel.mcp.mcp.support.RefreshWait.describe(root, issues);
        if (!issues.isEmpty())
            ProjectAvailabilityResponses.append(root, "project_warnings", issues);
        return root;
    }

    private static boolean isNotFoundError(ObjectNode answer) {
        return answer != null && ToolResult.isNotFound(answer);
    }

    private static ObjectNode errorResponse(String message) {
        return JSON.createObjectNode().put("error", message);
    }

    private static int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }

    private static Set<String> semanticTerms(String value, Set<String> defaults) {
        if (value == null || value.isBlank()) return defaults;
        Set<String> terms =
                java.util.Arrays.stream(value.split(","))
                        .map(String::strip)
                        .map(term -> term.toLowerCase(java.util.Locale.ROOT))
                        .filter(term -> !term.isBlank())
                        .collect(
                                java.util.stream.Collectors.toCollection(
                                        java.util.LinkedHashSet::new));
        return terms.isEmpty() ? defaults : Set.copyOf(terms);
    }
}

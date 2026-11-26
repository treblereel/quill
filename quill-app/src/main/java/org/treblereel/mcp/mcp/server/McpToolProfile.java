package org.treblereel.mcp.mcp.server;

import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/** Selects a smaller MCP catalog for clients that do not need every Quill capability. */
public final class McpToolProfile {

    private static final Set<String> CORE = Set.of(
            "get_overview", "search_classes", "resolve_entities", "get_symbol_details", "get_context", "plan_change", "verify_change", "change_session",
            "search_symbols", "get_symbol_at_position", "find_usages", "find_symbol_usages", "get_dependencies",
            "find_impacted_tests", "assess_change_risk", "get_build_status",
            "get_build_problems", "get_file_problems", "get_project_dependencies", "list_project_tree",
            "search_files", "get_worktree_status", "list_workspace_repositories",
            "get_workspace_dependencies", "resolve_workspace_entity", "find_workspace_usages",
            "assess_workspace_change_risk");
    private static final Set<String> CODE = union(CORE, Set.of(
            "find_implementations", "get_type_hierarchy", "get_call_hierarchy",
            "trace_state_lifecycle", "analyze_execution_order", "compare_design_impact",
            "find_method_overrides", "find_unused", "find_unused_classes", "find_unused_methods",
            "find_unused_fields", "find_entry_points", "get_module_graph",
            "get_package_graph", "find_architecture_violations", "find_cycles",
            "get_annotated_classes", "find_annotated_symbols", "find_framework_endpoints",
            "inspect_service_descriptors", "find_configuration_references",
            "find_resource_references", "list_external_dependencies",
            "search_external_symbols", "get_external_symbol_details"));
    private static final Set<String> DI = Set.of(
            "get_overview", "search_classes", "resolve_entities", "list_beans",
            "list_injection_points", "get_dependencies", "find_usages",
            "get_annotated_classes", "find_annotated_symbols", "find_framework_endpoints",
            "find_configuration_references", "find_resource_references",
            "inspect_service_descriptors", "get_project_dependencies",
            "search_external_symbols", "get_external_symbol_details");
    private static final Set<String> GIT = Set.of(
            "get_overview", "resolve_entities", "find_git_hotspots", "get_file_history",
            "find_co_changed_files", "get_recent_changes", "assess_change_risk",
            "compare_index", "get_build_status", "get_worktree_status");
    private static final Set<String> COMPACT = Set.of(
            "get_symbol_details", "search_classes", "list_beans",
            "list_injection_points", "get_dependencies", "get_context",
            "get_call_hierarchy", "find_configuration_references");
    // Codex reaches hidden tools through search_tools, and every search is a full model turn: in
    // the cryostat v4 run 75 searches led to only 31 routed calls. These are the tools it routed to
    // in several sessions; listing them costs less than the turns spent finding them. In V41 it
    // still searched 21 times for get_type_hierarchy, find_cycles and search_external_symbols.
    private static final Set<String> CODEX = union(COMPACT, Set.of(
            "change_session", "get_external_symbol_details", "get_project_dependencies",
            "trace_state_lifecycle", "find_usages", "find_entry_points", "get_annotated_classes",
            "get_type_hierarchy", "find_cycles", "search_external_symbols"));
    // Claude loads every listed schema into each request. In 186 cryostat sessions it called
    // get_overview in 2, get_dependencies in 6 and list_beans in 10; execute_tool still reaches them.
    // change_session: the instructions ask for it before an edit, and in caseflows and casehub
    // (2026-11) nearly every Claude session first searched the catalog for it.
    private static final Set<String> CLAUDE = Set.of(
            "get_symbol_details", "search_classes", "list_injection_points", "get_context",
            "get_call_hierarchy", "find_configuration_references", "change_session");
    private static final Set<String> NAMES = Set.of("full", "router", "compact", "codex", "claude", "core", "code", "di", "git");

    private final boolean full;
    private final boolean router;
    private final Set<String> tools;
    private final boolean overview;

    private McpToolProfile(boolean full, boolean router, Set<String> tools) {
        this(full, router, tools, true);
    }

    private McpToolProfile(boolean full, boolean router, Set<String> tools, boolean overview) {
        this.full = full;
        this.router = router;
        this.tools = Set.copyOf(tools);
        this.overview = overview;
    }

    public static McpToolProfile full() {
        return new McpToolProfile(true, false, Set.of());
    }

    public static McpToolProfile parse(String value) {
        if (value == null || value.isBlank()) return full();
        Set<String> names = Arrays.stream(value.split(","))
                .map(String::strip)
                .map(name -> name.toLowerCase(Locale.ROOT))
                .collect(java.util.stream.Collectors.toCollection(LinkedHashSet::new));
        if (names.equals(Set.of("compact"))) return new McpToolProfile(false, true, COMPACT);
        if (names.equals(Set.of("codex"))) return new McpToolProfile(false, true, CODEX);
        if (names.equals(Set.of("claude"))) return new McpToolProfile(false, true, CLAUDE, false);
        for (String routed : List.of("compact", "codex", "claude")) {
            if (names.contains(routed)) {
                throw new IllegalArgumentException("MCP tool profile '" + routed + "' must be used alone");
            }
        }
        if (names.contains("router")) {
            if (names.size() != 1) {
                throw new IllegalArgumentException(
                        "MCP tool profile 'router' cannot be combined with other profiles");
            }
            return new McpToolProfile(false, true, Set.of());
        }
        Set<String> selected = new LinkedHashSet<>();
        for (String name : names) {
            if (!NAMES.contains(name)) {
                throw new IllegalArgumentException("Unknown MCP tool profile '" + name
                        + "'; expected full, router, compact, codex, claude, core, code, di, git, or a comma-separated union");
            }
            if (name.equals("full")) return full();
            selected.addAll(switch (name) {
                case "core" -> CORE;
                case "code" -> CODE;
                case "di" -> DI;
                case "git" -> GIT;
                default -> throw new IllegalStateException(name);
            });
        }
        return new McpToolProfile(false, false, selected);
    }

    boolean includes(String toolName) {
        return full || tools.contains(toolName);
    }

    /** Whether get_overview is listed directly; otherwise it is reached through execute_tool. */
    boolean listsOverview() {
        return full || overview;
    }

    boolean router() {
        return router;
    }

    Set<String> tools() {
        return tools;
    }

    private static Set<String> union(Set<String>... groups) {
        Set<String> result = new LinkedHashSet<>();
        Arrays.stream(groups).forEach(result::addAll);
        return Set.copyOf(result);
    }
}

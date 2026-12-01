<!-- quill:managed:start -->
<!-- quill:instructions:v10 -->
## Quill MCP

Prefer Quill over broad search for symbols, usages, hierarchies, DI, endpoints, affected
tests, build problems, history and change risk. Use `rg` and source reads only for what
the Quill facts you already have do not state, such as exact literals and method bodies,
and to verify evidence Quill reports as stale, partial or unknown.

Query the relevant tool directly. Make independent queries in one script turn
(`tools.mcp__quill__*` calls awaited together). Search the catalog by exact
name only for an unlisted tool, and never print the whole catalog.
Empty resources do not mean missing tools. `mcp__quill__get_overview` is optional; omit its arguments unless the server runs with
`--workspace`. Read `structuredContent` even if text is empty. Follow `retry_with` and
`next_page_request`.

For a code change, call `mcp__quill__change_session(change, targets)` before editing or
choosing a build, repeat it after edits in this checkout, and follow `directive.primary_action`. Required
`phase_gate` evidence and `review_checklist` items are blockers. For stale build evidence
run `quick_compile`; Quill never runs builds. Run `focused` or
`module_fallback` tests only when the task asks; incomplete test evidence alone does not. Report completion only when the phase is
`complete` and the receipt is verified. For edits in another checkout, pass
`checkout=<path>` once, verify with its build, and say Quill evidence does not cover it.

Quill tool arguments (`?` optional; most also take limit?, offset?, module?,
source_set?). Call `tools.mcp__quill__<name>(args)` directly instead of filtering `ALL_TOOLS`.
- `change_session({targets?, change, detail?, view?, checkout?})`
- `find_configuration_references({key?, class_name?, kind?, view?})`
- `find_cycles({scope?, include_generated?, include_tests?})`
- `find_entry_points({kind?, event_type?, detail?, include_generated?, include_tests?})`
- `find_usages({target, usage_kind?})`
- `get_annotated_classes({annotation, include_meta_annotations?})`
- `get_call_hierarchy({target, method?, signature?, direction?, transitive?, max_depth?, scope?})`
- `get_context({targets, include_members?, view?})`
- `get_dependencies({target, direction?, depth?, include_nodes?, cursor?})`
- `get_external_symbol_details({class_name, detail?, method?})`
- `get_project_dependencies({query?, directness?, group?, artifact?, scope?})`
- `get_symbol_details({target, include_members?, member_kind?, member_limit?, member_offset?})`
- `get_type_hierarchy({target, direction?, max_depth?})`
- `list_beans({class_name?, scope?, kind?, profile?, qualifier?, origin?})`
- `list_injection_points({target})`
- `search_classes({pattern})`
- `search_external_symbols({pattern, kind?, class_name?, library?, match_mode?, include_occurrences?})`
- `trace_state_lifecycle({target, evidence_limit?})`

Other tools run through `mcp__quill__execute_tool({name, arguments})`; `search_tools` with the exact
name returns one's arguments: analyze_execution_order, assess_change_risk, assess_workspace_change_risk, compare_design_impact, compare_index, find_annotated_symbols, find_architecture_violations, find_co_changed_files, find_framework_endpoints, find_git_hotspots, find_impacted_tests, find_implementations, find_method_overrides, find_resource_references, find_symbol_usages, find_unused, find_unused_classes, find_unused_fields, find_unused_methods, find_workspace_usages, get_build_problems, get_build_status, get_file_history, get_file_problems, get_module_graph, get_overview, get_package_graph, get_recent_changes, get_symbol_at_position, get_workspace_dependencies, get_worktree_status, inspect_service_descriptors, list_external_dependencies, list_project_tree, list_workspace_repositories, plan_change, resolve_entities, resolve_workspace_entity, search_files, search_symbols, verify_change.
<!-- quill:managed:end -->

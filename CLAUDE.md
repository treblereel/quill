## Project Type

**Type:** java

## Quill — Codebase Intelligence (MCP)

This project is indexed by Quill. **Always prefer Quill MCP tools over grep/find/Explore agents** for:

- **Searching classes:** `search_classes` — faster than grep, supports wildcard patterns (`*Service`, `*Strategy*`)
- **Dependency analysis:** `get_dependencies` — what a class depends on and what depends on it
- **Risk assessment:** `assess_change_risk` — class blast radius or file risk from criticality, churn, bus factor, and coupling
- **Project overview:** `get_overview` — call first to orient (class/bean counts, architecture hubs, problems)
- **Git hotspots:** `find_git_hotspots` — most frequently changed files/classes
- **Co-change analysis:** `find_co_changed_files` — files that change together (hidden coupling)
- **Beans:** `list_beans` — list/filter beans by scope, kind, qualifier (CDI and Spring)
- **Injection points:** `list_injection_points` — injection resolution status for a bean
- **External deps:** `list_external_dependencies` — third-party library usage

**Tip:** Add `"alwaysLoad": true` to the quill server in `.mcp.json` so tool schemas are loaded eagerly (no ToolSearch needed).

<!-- quill:managed:start -->
<!-- quill:instructions:v10 -->
## Quill — Codebase Intelligence (MCP)

Prefer Quill over broad search for project-wide questions: implementations, annotations,
endpoints, DI, dependency graphs, affected tests, build problems, Git history, change
risk. Use `rg` and source reads for exact literals and known files, and to verify
evidence Quill reports as stale, partial, unknown, or unsupported.

Send independent queries as parallel calls in one message. Follow `next_page_request`.
Search the tool catalog by exact name only for an unlisted tool.

Repeat `change_session` after edits in this checkout. `phase_gate` evidence and required
`review_checklist` items are blockers; for stale builds run `quick_compile`.
Report completion only when the phase is `complete` and the receipt is verified. For
edits in another checkout, pass `checkout=<path>` once, verify with its build, and say
Quill evidence does not cover it.
<!-- quill:managed:end -->

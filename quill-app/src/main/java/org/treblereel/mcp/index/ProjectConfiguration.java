package org.treblereel.mcp.index;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.treblereel.mcp.QuillLauncher;
import org.treblereel.mcp.diagnostics.QuillLog;

/** Owns the reversible project configuration installed around an index generation. */
public final class ProjectConfiguration {

    public enum InstructionsState {
        CURRENT,
        MISSING,
        OUTDATED,
        INVALID
    }

    private static final String CLAUDE_BLOCK_START = "<!-- quill:managed:start -->";
    private static final String CLAUDE_BLOCK_END = "<!-- quill:managed:end -->";
    private static final String QUILL_CLAUDE_MD =
            """
            <!-- quill:managed:start -->
            <!-- quill:instructions:v11 -->
            ## Quill — Codebase Intelligence (MCP)

            Prefer Quill over broad search for project-wide questions: implementations, annotations,
            endpoints, DI, dependency graphs, affected tests, build problems, Git history, change
            risk. Use `rg` and source reads for exact literals and known files, and to verify
            evidence Quill reports as stale, partial, unknown, or unsupported.

            Send independent queries as parallel calls in one message. Follow `next_page_request`.
            Search the tool catalog by exact name only for an unlisted tool.

            After edits in this checkout, a build or tests you ran that passed are enough to report
            completion; otherwise repeat `change_session` until its phase is `complete`
            (`phase_gate` and `review_checklist` items block; stale build: `quick_compile`). For
            edits in another checkout, pass `checkout=<path>` once, verify with its build, and say
            Quill evidence does not cover it.
            <!-- quill:managed:end -->
            """;
    private static final String QUILL_AGENTS_MD_TEMPLATE =
            """
            <!-- quill:managed:start -->
            <!-- quill:instructions:v11 -->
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
            choosing a build and follow `directive.primary_action`. After edits in this checkout, a
            build or tests you ran that passed are enough to report completion; otherwise repeat it;
            `phase_gate` and `review_checklist` items block. For stale builds run
            `quick_compile`; Quill never runs builds. Run `focused` or
            `module_fallback` tests only when the task asks; incomplete test evidence alone does not. Report completion only when the phase is
            `complete` and the receipt is verified. For edits in another checkout, pass
            `checkout=<path>` once, verify with its build, and say Quill evidence does not cover it.

            %s<!-- quill:managed:end -->
            """;

    /**
     * The Codex tool argument guide; the CLI supplies it, since this package does not see the tool
     * catalog.
     */
    private static volatile java.util.function.Supplier<String> agentsToolGuide = () -> "";

    public static void useAgentsToolGuide(java.util.function.Supplier<String> guide) {
        agentsToolGuide = guide;
    }

    private static String agentsBlock() {
        return QUILL_AGENTS_MD_TEMPLATE.formatted(agentsToolGuide.get());
    }

    private ProjectConfiguration() {}

    /** Files initialization may create; created ones Git does not track go to the local exclude. */
    public static final java.util.List<String> CREATED_FILES =
            java.util.List.of(
                    ".mcp.json",
                    ".codex/config.toml",
                    ".claude/settings.local.json",
                    ".claude/quill-permissions.json",
                    ".mvn/extensions.xml",
                    "AGENTS.md",
                    "CLAUDE.md");

    /** What existed before initialization wrote anything, per project root. */
    private static final java.util.Map<Path, java.util.Set<String>> BEFORE =
            new java.util.concurrent.ConcurrentHashMap<>();

    public static BuildIntegrationInstaller.Result prepareForIndex(Path root, boolean indexOnly) {
        if (indexOnly) return BuildIntegrationInstaller.Result.NOT_FOUND;
        BEFORE.putIfAbsent(
                root.toAbsolutePath().normalize(), GitLocalExcludes.existing(root, CREATED_FILES));
        ignoreIndexDirectory(root);
        return BuildIntegrationInstaller.install(root);
    }

    public static void finishInitialization(Path root, boolean indexOnly) {
        if (!indexOnly) {
            ensureClaudeMd(root);
            ensureAgentsMd(root);
            ClaudeSettingsInstaller.install(root);
            ensureMcpJson(root);
            PrefetchHooksInstaller.install(root, QuillLauncher.detect());
        }
        ensureCodexConfig(root, indexOnly);
        var before = BEFORE.remove(root.toAbsolutePath().normalize());
        if (!indexOnly && before != null)
            GitLocalExcludes.excludeCreated(root, CREATED_FILES, before);
    }

    /**
     * In a Git repository the index directory goes to the local .git/info/exclude; a tracked
     * .gitignore is never edited. Outside Git, .gitignore as before.
     */
    public static void ignoreIndexDirectory(Path root) {
        if (GitLocalExcludes.isRepository(root)) GitLocalExcludes.add(root, java.util.List.of(".quill/"));
        else ensureGitignore(root);
    }

    public static McpJsonInstaller.Result ensureMcpJson(Path root) {
        try {
            McpJsonInstaller.Result result =
                    McpJsonInstaller.installProject(root, QuillLauncher.detect());
            if (result == McpJsonInstaller.Result.ADDED
                    || result == McpJsonInstaller.Result.REPLACED) {
                QuillLog.info(
                        "Updated " + root.resolve(".mcp.json") + " with the Quill MCP server.");
            } else if (result == McpJsonInstaller.Result.UNSUPPORTED) {
                QuillLog.warn(
                        "could not update "
                                + root.resolve(".mcp.json")
                                + ": unsupported structure");
            }
            return result;
        } catch (IOException error) {
            QuillLog.warn(
                    "could not update " + root.resolve(".mcp.json") + ": " + error.getMessage());
            return McpJsonInstaller.Result.UNSUPPORTED;
        }
    }

    public static CodexConfigInstaller.Result ensureCodexConfig(Path root, boolean indexOnly) {
        if (indexOnly) return CodexConfigInstaller.Result.SKIPPED;
        return CodexConfigInstaller.install(root, QuillLauncher.detect());
    }

    public static void ensureClaudeMd(Path root) {
        ensureInstructions(
                root.resolve("CLAUDE.md"),
                QUILL_CLAUDE_MD,
                "CLAUDE.md with Quill tool instructions");
    }

    public static void ensureAgentsMd(Path root) {
        ensureInstructions(
                root.resolve("AGENTS.md"), agentsBlock(), "AGENTS.md with Quill tool instructions");
    }

    private static void ensureInstructions(Path file, String managedBlock, String description) {
        try {
            if (Files.isSymbolicLink(file) || (Files.exists(file) && !Files.isRegularFile(file))) {
                QuillLog.warn("instructions are not a regular file: " + file);
                return;
            }
            String content = Files.exists(file) ? Files.readString(file) : "";
            int start = content.indexOf(CLAUDE_BLOCK_START);
            int end = start < 0 ? -1 : content.indexOf(CLAUDE_BLOCK_END, start);
            if (!validMarkers(content)) {
                QuillLog.warn(
                        "malformed Quill markers in "
                                + file
                                + "; repair the marker boundaries before refreshing instructions.");
                return;
            }
            String updated;
            if (start >= 0) {
                int after = end + CLAUDE_BLOCK_END.length();
                updated =
                        content.substring(0, start)
                                + managedBlock.strip()
                                + content.substring(after);
            } else {
                String separator = content.isEmpty() || content.endsWith("\n") ? "" : "\n";
                String gap = content.isEmpty() ? "" : "\n";
                updated = content + separator + gap + managedBlock.strip() + "\n";
            }
            if (content.equals(updated)) return;
            Files.writeString(file, updated);
            QuillLog.info("Updated " + description + ".");
        } catch (IOException error) {
            QuillLog.warn("could not update " + file + ": " + error.getMessage());
        }
    }

    public static boolean removeClaudeMd(Path root) throws IOException {
        return removeInstructions(root.resolve("CLAUDE.md"));
    }

    public static boolean removeAgentsMd(Path root) throws IOException {
        return removeInstructions(root.resolve("AGENTS.md"));
    }

    private static boolean removeInstructions(Path file) throws IOException {
        if (!Files.isRegularFile(file)) return false;
        String content = Files.readString(file);
        if (!validMarkers(content)) {
            QuillLog.warn("malformed Quill markers in " + file + "; instructions were preserved.");
            return false;
        }
        int start = content.indexOf(CLAUDE_BLOCK_START);
        if (start < 0) return false;
        int end = content.indexOf(CLAUDE_BLOCK_END, start);
        int after = end + CLAUDE_BLOCK_END.length();
        String updated =
                (content.substring(0, start) + content.substring(after)).replaceFirst("\\s+$", "");
        if (updated.isBlank()) Files.delete(file);
        else Files.writeString(file, updated + "\n");
        return true;
    }

    /**
     * Rewrites a managed block that an older Quill wrote, in CLAUDE.md and AGENTS.md; a missing
     * file or block, an unversioned block and one from a newer Quill stay as they are, so servers
     * of different versions do not undo each other. Returns whether a file changed.
     */
    public static boolean refreshOlderInstructions(Path root) {
        boolean claude = olderVersion(root.resolve("CLAUDE.md"));
        boolean agents = olderVersion(root.resolve("AGENTS.md"));
        if (claude) ensureClaudeMd(root);
        if (agents) ensureAgentsMd(root);
        return claude || agents;
    }

    private static final java.util.regex.Pattern INSTRUCTIONS_VERSION =
            java.util.regex.Pattern.compile("<!-- quill:instructions:v(\\d+) -->");

    private static boolean olderVersion(Path file) {
        if (!Files.isRegularFile(file) || Files.isSymbolicLink(file)) return false;
        try {
            String content = Files.readString(file);
            if (!content.contains(CLAUDE_BLOCK_START) || !validMarkers(content)) return false;
            String block =
                    content.substring(
                            content.indexOf(CLAUDE_BLOCK_START), content.indexOf(CLAUDE_BLOCK_END));
            var found = INSTRUCTIONS_VERSION.matcher(block);
            var current = INSTRUCTIONS_VERSION.matcher(QUILL_CLAUDE_MD);
            return found.find()
                    && current.find()
                    && Integer.parseInt(found.group(1)) < Integer.parseInt(current.group(1));
        } catch (IOException | NumberFormatException unreadable) {
            return false;
        }
    }

    public static InstructionsState inspectClaudeMd(Path root) {
        return inspectInstructions(root.resolve("CLAUDE.md"), QUILL_CLAUDE_MD);
    }

    public static InstructionsState inspectAgentsMd(Path root) {
        return inspectInstructions(root.resolve("AGENTS.md"), agentsBlock());
    }

    private static InstructionsState inspectInstructions(Path file, String expected) {
        if (!Files.isRegularFile(file)) return InstructionsState.MISSING;
        try {
            String content = Files.readString(file);
            boolean start = content.contains(CLAUDE_BLOCK_START);
            boolean end = content.contains(CLAUDE_BLOCK_END);
            if (!start && !end) return InstructionsState.MISSING;
            if (!validMarkers(content)) return InstructionsState.INVALID;
            String block =
                    content.substring(
                            content.indexOf(CLAUDE_BLOCK_START),
                            content.indexOf(CLAUDE_BLOCK_END) + CLAUDE_BLOCK_END.length());
            return block.replace("\r\n", "\n").equals(expected.strip())
                    ? InstructionsState.CURRENT
                    : InstructionsState.OUTDATED;
        } catch (IOException error) {
            return InstructionsState.INVALID;
        }
    }

    public static boolean validMarkers(String content) {
        int start = content.indexOf(CLAUDE_BLOCK_START);
        int end = content.indexOf(CLAUDE_BLOCK_END);
        if (start < 0 && end < 0) return true;
        return start >= 0
                && end > start
                && content.indexOf(CLAUDE_BLOCK_START, start + CLAUDE_BLOCK_START.length()) < 0
                && content.indexOf(CLAUDE_BLOCK_END, end + CLAUDE_BLOCK_END.length()) < 0;
    }

    private static void ensureGitignore(Path root) {
        Path gitignore = root.resolve(".gitignore");
        String entry = ".quill/";
        try {
            if (Files.exists(gitignore)) {
                String content = Files.readString(gitignore);
                if (content.contains(entry)) return;
                String separator = content.endsWith("\n") ? "" : "\n";
                Files.writeString(gitignore, content + separator + entry + "\n");
            } else {
                Files.writeString(gitignore, entry + "\n");
            }
        } catch (IOException ignored) {
            // Best effort; failure to update ignore rules must not invalidate the index.
        }
    }
}

package org.treblereel.mcp.index;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ProjectConfigurationTest {

    static {
        ProjectConfiguration.useAgentsToolGuide(org.treblereel.mcp.mcp.server.CodexToolGuide::text);
    }

    @TempDir Path root;

    /**
     * caseflows kept instructions v5 for days because only `client refresh` rewrote the block; a
     * server start now refreshes a block an older Quill wrote.
     */
    @Test
    void aBlockFromAnOlderQuillIsRefreshedAndTheUsersTextKept() throws Exception {
        String old = "<!-- quill:managed:start -->\n<!-- quill:instructions:v5 -->\nold\n"
                + "<!-- quill:managed:end -->\n";
        Files.writeString(root.resolve("CLAUDE.md"), "# Mine\n\n" + old);
        Files.writeString(root.resolve("AGENTS.md"), old + "\n# Also mine\n");

        assertTrue(ProjectConfiguration.refreshOlderInstructions(root));

        assertEquals(
                ProjectConfiguration.InstructionsState.CURRENT,
                ProjectConfiguration.inspectClaudeMd(root));
        assertEquals(
                ProjectConfiguration.InstructionsState.CURRENT,
                ProjectConfiguration.inspectAgentsMd(root));
        assertTrue(Files.readString(root.resolve("CLAUDE.md")).startsWith("# Mine\n"));
        assertTrue(Files.readString(root.resolve("AGENTS.md")).contains("# Also mine"));
    }

    @Test
    void aStartLeavesNewerUnversionedAndAbsentInstructionsAlone() throws Exception {
        String newer = "<!-- quill:managed:start -->\n<!-- quill:instructions:v999 -->\nnew\n"
                + "<!-- quill:managed:end -->\n";
        String unversioned = "<!-- quill:managed:start -->\nhand\n<!-- quill:managed:end -->\n";
        Files.writeString(root.resolve("CLAUDE.md"), newer);
        Files.writeString(root.resolve("AGENTS.md"), unversioned);

        assertFalse(ProjectConfiguration.refreshOlderInstructions(root));
        assertEquals(newer, Files.readString(root.resolve("CLAUDE.md")));
        assertEquals(unversioned, Files.readString(root.resolve("AGENTS.md")));

        Path empty = Files.createDirectories(root.resolve("empty"));
        Files.writeString(empty.resolve("CLAUDE.md"), "# No block\n");
        assertFalse(ProjectConfiguration.refreshOlderInstructions(empty));
        assertEquals("# No block\n", Files.readString(empty.resolve("CLAUDE.md")));
        assertFalse(Files.exists(empty.resolve("AGENTS.md")));
    }

    @Test
    void refreshesManagedClaudeInstructionsWithoutDuplicatingThem() throws Exception {
        Path claude = root.resolve("CLAUDE.md");
        Files.writeString(claude, "# User instructions\n");

        ProjectConfiguration.ensureClaudeMd(root);
        String installed = Files.readString(claude);
        assertEquals(
                ProjectConfiguration.InstructionsState.CURRENT,
                ProjectConfiguration.inspectClaudeMd(root));
        assertTrue(installed.contains("exact name only for an unlisted tool"));
        assertTrue(installed.contains("`next_page_request`"));
        // AQ-049/CQ-049 (20261123): every patch session ended with one or two change_session turns
        // after its own passing build, each re-reading the whole context.
        String claudeFlat = installed.replaceAll("\\s+", " ");
        assertTrue(
                claudeFlat.contains(
                        "After edits in this checkout, a build or tests you ran that passed are"
                                + " enough to report completion"),
                installed);
        assertTrue(claudeFlat.contains("otherwise repeat `change_session`"), installed);
        assertTrue(installed.contains("`phase_gate`"));
        assertTrue(installed.contains("`review_checklist`"));
        String flat = installed.replaceAll("\\s+", " ");
        assertTrue(
                flat.contains(
                        "For edits in another checkout, pass `checkout=<path>` once, verify with its build"));
        assertTrue(flat.contains("say Quill evidence does not cover it"));
        assertTrue(installed.contains("`quick_compile`"));
        for (String duplicate :
                java.util.List.of(
                        "`structuredContent`",
                        "before editing",
                        "`directive.primary_action`",
                        "never runs builds",
                        "Query the relevant tool directly")) {
            assertFalse(
                    installed.contains(duplicate),
                    "Server instructions already say this: " + duplicate);
        }
        assertTrue(
                installed.length() < 1000,
                "Instructions load into every session: " + installed.length());
        assertEquals(1, occurrences(installed, "<!-- quill:managed:start -->"));

        Files.writeString(
                claude, installed.replace("Send independent queries", "obsolete instructions"));
        assertEquals(
                ProjectConfiguration.InstructionsState.OUTDATED,
                ProjectConfiguration.inspectClaudeMd(root));
        ProjectConfiguration.ensureClaudeMd(root);

        String refreshed = Files.readString(claude);
        assertTrue(refreshed.startsWith("# User instructions\n"));
        assertTrue(refreshed.contains("Send independent queries"));
        assertFalse(refreshed.contains("obsolete instructions"));
        assertEquals(1, occurrences(refreshed, "<!-- quill:managed:start -->"));
    }

    @Test
    void removalPreservesUserInstructionsAndDeletesQuillOnlyFile() throws Exception {
        Path claude = root.resolve("CLAUDE.md");
        Files.writeString(claude, "# User instructions\n");
        ProjectConfiguration.ensureClaudeMd(root);

        assertTrue(ProjectConfiguration.removeClaudeMd(root));
        assertEquals("# User instructions\n", Files.readString(claude));

        Files.delete(claude);
        ProjectConfiguration.ensureClaudeMd(root);
        assertTrue(ProjectConfiguration.removeClaudeMd(root));
        assertFalse(Files.exists(claude));
        assertEquals(
                ProjectConfiguration.InstructionsState.MISSING,
                ProjectConfiguration.inspectClaudeMd(root));
    }

    @Test
    void managesCodexInstructionsWithoutOverwritingUserContent() throws Exception {
        Path agents = root.resolve("AGENTS.md");
        Files.writeString(agents, "# User instructions\n");

        ProjectConfiguration.ensureAgentsMd(root);

        String installed = Files.readString(agents);
        assertTrue(
                installed.contains("`mcp__quill__change_session(change, targets)` before editing"));
        assertTrue(installed.contains("Empty resources do not mean missing tools"));
        assertTrue(installed.startsWith("# User instructions\n"));
        assertTrue(installed.contains("`mcp__quill__get_overview`"));
        assertTrue(installed.contains("never print the whole catalog"));
        assertTrue(installed.contains("only when the task asks"));
        assertTrue(installed.contains("incomplete test evidence alone does not"));
        assertTrue(installed.contains("`--workspace`"));
        assertTrue(installed.contains("`retry_with`"));
        assertTrue(installed.contains("`next_page_request`"));
        assertTrue(installed.contains("`structuredContent`"));
        assertTrue(installed.contains("`tools.mcp__quill__*`"));
        assertTrue(installed.contains("`directive.primary_action`"));
        assertTrue(installed.contains("`phase_gate`"));
        assertTrue(installed.contains("`review_checklist`"));
        String flat = installed.replaceAll("\\s+", " ");
        assertTrue(flat.contains("Report completion only when the phase is `complete`"));
        assertTrue(
                flat.contains(
                        "After edits in this checkout, a build or tests you ran that passed are"
                                + " enough to report completion; otherwise repeat it"),
                installed);
        assertTrue(flat.contains("pass `checkout=<path>` once, verify with its build"));
        assertTrue(installed.contains("`quick_compile`"));
        assertTrue(installed.contains("never runs builds"));
        // Instructions load into every session. The tool arguments (about 2.4 KB) are the only
        // place Codex
        // reads them: it defers MCP schemas and spent 206 of 547 V41 script cells filtering
        // ALL_TOOLS.
        assertTrue(
                installed.length() < 4000,
                "Instructions load into every session: " + installed.length());
        assertEquals(
                ProjectConfiguration.InstructionsState.CURRENT,
                ProjectConfiguration.inspectAgentsMd(root));
        assertTrue(ProjectConfiguration.removeAgentsMd(root));
        assertEquals("# User instructions\n", Files.readString(agents));
    }

    @Test
    void detectsAndRefreshesOutdatedManagedInstructions() throws Exception {
        Path agents = root.resolve("AGENTS.md");
        Files.writeString(
                agents,
                """
                # User instructions

                <!-- quill:managed:start -->
                ## Quill MCP
                Old guidance.
                <!-- quill:managed:end -->
                """);

        assertEquals(
                ProjectConfiguration.InstructionsState.OUTDATED,
                ProjectConfiguration.inspectAgentsMd(root));

        ProjectConfiguration.ensureAgentsMd(root);

        String refreshed = Files.readString(agents);
        assertEquals(
                ProjectConfiguration.InstructionsState.CURRENT,
                ProjectConfiguration.inspectAgentsMd(root));
        assertTrue(refreshed.contains("# User instructions"));
        assertTrue(refreshed.contains("<!-- quill:instructions:v11 -->"));
        assertTrue(refreshed.contains("`list_beans({class_name?"), refreshed);
        assertFalse(refreshed.contains("Old guidance."));
    }

    /**
     * Cryostat full-20261118: "source reads for ... known files" sent Codex to read whole files a
     * prefetch packet had just described (sed -n '1,240p' on the packet's target), 21% of its
     * steps.
     */
    @Test
    void agentsInstructionsLimitSourceReadsToWhatQuillFactsDoNotState() throws Exception {
        ProjectConfiguration.ensureAgentsMd(root);
        String text = Files.readString(root.resolve("AGENTS.md")).replaceAll("\\s+", " ");
        assertFalse(text.contains("known files"), text);
        assertTrue(
                text.contains("only for what the Quill facts you already have do not state"), text);
    }

    @Test
    void previousClaudeBlockIsReplacedWithoutTouchingUserText() throws Exception {
        Path claude = root.resolve("CLAUDE.md");
        Files.writeString(
                claude,
                """
                # User head

                <!-- quill:managed:start -->
                <!-- quill:instructions:v6 -->
                For a code change, call `change_session` before editing.
                <!-- quill:managed:end -->

                # User tail
                """);
        assertEquals(
                ProjectConfiguration.InstructionsState.OUTDATED,
                ProjectConfiguration.inspectClaudeMd(root));

        ProjectConfiguration.ensureClaudeMd(root);

        String refreshed = Files.readString(claude);
        assertEquals(
                ProjectConfiguration.InstructionsState.CURRENT,
                ProjectConfiguration.inspectClaudeMd(root));
        assertTrue(refreshed.startsWith("# User head\n"));
        assertTrue(refreshed.endsWith("# User tail\n"));
        assertTrue(refreshed.contains("<!-- quill:instructions:v11 -->"));
        assertFalse(refreshed.contains("<!-- quill:instructions:v6 -->"));
    }

    private static int occurrences(String value, String token) {
        return value.split(java.util.regex.Pattern.quote(token), -1).length - 1;
    }

    @Test
    void malformedBoundariesNeverOverwriteOrDeleteUserText() throws Exception {
        for (String content :
                java.util.List.of(
                        "<!-- quill:managed:start -->\nUser tail\n",
                        "<!-- quill:managed:end -->\n<!-- quill:managed:start -->\nUser tail\n",
                        "<!-- quill:managed:start --><!-- quill:managed:start -->"
                                + "User tail<!-- quill:managed:end -->")) {
            Path file = root.resolve("AGENTS.md");
            Files.writeString(file, content);
            assertEquals(
                    ProjectConfiguration.InstructionsState.INVALID,
                    ProjectConfiguration.inspectAgentsMd(root));
            ProjectConfiguration.ensureAgentsMd(root);
            assertEquals(content, Files.readString(file));
            assertFalse(ProjectConfiguration.removeAgentsMd(root));
            assertEquals(content, Files.readString(file));
        }
    }

    @Test
    void versionMarkerCannotAttestModifiedContentOrAnExternalBlock() throws Exception {
        ProjectConfiguration.ensureClaudeMd(root);
        Path file = root.resolve("CLAUDE.md");
        String content = Files.readString(file);
        Files.writeString(file, content.replace("review_checklist", "obsolete"));
        assertEquals(
                ProjectConfiguration.InstructionsState.OUTDATED,
                ProjectConfiguration.inspectClaudeMd(root));
        Files.writeString(
                file,
                "<!-- quill:instructions:v2 -->\n"
                        + "<!-- quill:managed:start -->\nOld instructions\n<!-- quill:managed:end -->\n");
        assertEquals(
                ProjectConfiguration.InstructionsState.OUTDATED,
                ProjectConfiguration.inspectClaudeMd(root));
    }
}

package org.treblereel.mcp.command;

import org.treblereel.mcp.index.ClaudeSettingsInstaller;
import org.treblereel.mcp.index.McpJsonInstaller;
import org.treblereel.mcp.index.ProjectConfiguration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import picocli.CommandLine;

class DoctorCommandTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void separatesMcpRegistrationFromPermissionPolicies(@TempDir Path project) throws Exception {
        Files.writeString(project.resolve("pom.xml"), "<project/>");
        McpJsonInstaller.installProject(project, null);
        ClaudeSettingsInstaller.install(project);
        var initial = checksById(JSON.readTree(DoctorCommand.toJson(DoctorCommand.inspect(project))));
        assertEquals("pass", initial.get("claude_approval").path("status").asText());
        assertEquals("info", initial.get("claude_tool_permissions").path("status").asText());
        assertTrue(initial.get("claude_tool_permissions").path("action").asText().contains("permissions grant"));
        assertTrue(ClaudeSettingsInstaller.allowTools(project,
                org.treblereel.mcp.mcp.server.ReadOnlyToolNames.all()));
        var granted = checksById(JSON.readTree(DoctorCommand.toJson(DoctorCommand.inspect(project))));
        assertEquals("pass", granted.get("claude_tool_permissions").path("status").asText());
        Path local = project.resolve(".claude/settings.local.json");
        var settings = JSON.readTree(local.toFile());
        ((com.fasterxml.jackson.databind.node.ObjectNode) settings.path("permissions"))
                .putArray("deny").add("mcp__*");
        Files.writeString(local, settings.toString());
        var denied = checksById(JSON.readTree(DoctorCommand.toJson(DoctorCommand.inspect(project))));
        assertEquals("warning", denied.get("claude_tool_permissions").path("status").asText());
        assertTrue(denied.get("claude_tool_permissions").path("message").asText().contains("do not override"));
        assertTrue(denied.get("claude_permission_scope").path("message").asText().contains("not checked"));
    }

    @Test
    void jsonReportHasStableSchemaAndActionableFailures(@TempDir Path project) throws Exception {
        Files.writeString(project.resolve("pom.xml"), "<project/>");
        ProjectConfiguration.ensureClaudeMd(project);
        ProjectConfiguration.ensureAgentsMd(project);
        ClaudeSettingsInstaller.install(project);
        McpJsonInstaller.installProject(project, null);
        StringWriter output = new StringWriter();
        CommandLine cli = new CommandLine(new DoctorCommand());
        cli.setOut(new PrintWriter(output));

        int exitCode = cli.execute("--project", project.toString(), "--json");

        assertEquals(CommandLine.ExitCode.SOFTWARE, exitCode);
        JsonNode report = JSON.readTree(output.toString());
        assertEquals(1, report.path("schema_version").asInt());
        assertEquals(project.toAbsolutePath().normalize().toString(),
                report.path("project_root").asText());
        assertEquals("error", report.path("overall").asText());
        assertTrue(report.path("summary").path("errors").asInt() >= 2);

        Map<String, JsonNode> checks = checksById(report);
        assertEquals("error", checks.get("compiled_outputs").path("status").asText());
        assertTrue(checks.get("compiled_outputs").hasNonNull("action"));
        assertEquals("error", checks.get("index").path("status").asText());
        assertEquals("warning", checks.get("build_integration").path("status").asText());
        assertEquals("warning", checks.get("gitignore").path("status").asText());
        assertEquals("pass", checks.get("claude_instructions").path("status").asText());
        assertEquals("pass", checks.get("codex_instructions").path("status").asText());
        assertEquals("pass", checks.get("claude_approval").path("status").asText());
        assertEquals("pass", checks.get("claude_eager_loading").path("status").asText());
        assertTrue(checks.get("claude_tool_profile").path("message").asText()
                .contains("`claude`"));
    }

    @Test
    void textReportUsesReadableSeverityAndOverallResult(@TempDir Path project) throws Exception {
        Files.writeString(project.resolve("pom.xml"), "<project/>");
        StringWriter output = new StringWriter();
        CommandLine cli = new CommandLine(new DoctorCommand());
        cli.setOut(new PrintWriter(output));

        int exitCode = cli.execute("--project", project.toString());

        assertEquals(CommandLine.ExitCode.SOFTWARE, exitCode);
        assertTrue(output.toString().contains("[ERROR] compiled_outputs:"));
        assertTrue(output.toString().contains("Action:"));
        assertTrue(output.toString().contains("Overall: ERROR"));
    }

    @Test
    void reportsMissingAbsoluteClientLauncher(@TempDir Path project) throws Exception {
        Files.writeString(project.resolve("pom.xml"), "<project/>");
        Path codex = Files.createDirectories(project.resolve(".codex")).resolve("config.toml");
        String missing = project.resolve("missing/quill").toAbsolutePath().toString()
                .replace('\\', '/');
        Files.writeString(codex, """
                [mcp_servers.quill]
                command = "%s"
                args = ["--mcp"]
                """.formatted(missing));

        DoctorCommand.Report report = DoctorCommand.inspect(project);
        DoctorCommand.Check launcher = report.checks().stream()
                .filter(check -> check.id().equals("mcp_launcher"))
                .findFirst().orElseThrow();

        assertEquals(DoctorCommand.Status.ERROR, launcher.status());
        assertTrue(launcher.message().contains(missing));
        assertTrue(launcher.action().contains("Repair"));
        DoctorCommand.Check activation = report.checks().stream()
                .filter(check -> check.id().equals("codex_activation"))
                .findFirst().orElseThrow();
        assertEquals(DoctorCommand.Status.INFO, activation.status());
        assertTrue(activation.message().contains("activation was not checked"));
        assertTrue(activation.action().contains("projects inline-table override"));
        assertTrue(activation.action().contains("not a quoted dotted key"));
        assertTrue(activation.action().contains("trusted user profile"));
    }

    private static Map<String, JsonNode> checksById(JsonNode report) {
        Map<String, JsonNode> checks = new HashMap<>();
        report.path("checks").forEach(check -> checks.put(check.path("id").asText(), check));
        return checks;
    }

    /**
     * Real use (caseflows, 2026-11): CLAUDE.md kept a hand-written Quill section above the managed
     * block that told agents to load Quill tools through ToolSearch (they were loaded eagerly) and
     * to use a server named quill-caseflows, which .mcp.json did not define.
     */
    @Test
    void reportsHandWrittenQuillInstructionsAndUnknownServerNames(@TempDir Path project) throws Exception {
        Files.writeString(project.resolve("pom.xml"), "<project/>");
        Files.writeString(
                project.resolve("CLAUDE.md"),
                "## Quill routing\n\nUse `quill-caseflows` for files of this project.\n\n");
        ProjectConfiguration.ensureClaudeMd(project);
        McpJsonInstaller.installProject(project, null);
        // Codex defines that name, but CLAUDE.md is read by Claude, whose .mcp.json does not.
        Files.createDirectories(project.resolve(".codex"));
        Files.writeString(
                project.resolve(".codex/config.toml"),
                "[mcp_servers.quill-caseflows]\ncommand = \"quill\"\n[mcp_servers.quill-caseflows.tools.get_overview]\n");

        var checks = checksById(JSON.readTree(DoctorCommand.toJson(DoctorCommand.inspect(project))));

        JsonNode outside = checks.get("quill_instructions_outside_block");
        assertEquals("warning", outside.path("status").asText(), outside.toString());
        assertTrue(outside.path("message").asText().contains("CLAUDE.md:1"), outside.toString());
        JsonNode names = checks.get("mcp_server_names");
        assertEquals("warning", names.path("status").asText(), names.toString());
        assertTrue(names.path("message").asText().contains("quill-caseflows"), names.toString());
    }

    /** Only the managed block mentions Quill and the server it names exists: both checks pass. */
    @Test
    void managedInstructionsAloneRaiseNoInstructionWarnings(@TempDir Path project) throws Exception {
        Files.writeString(project.resolve("pom.xml"), "<project/>");
        Files.writeString(project.resolve("CLAUDE.md"), "# My project\n\nBuild with Maven.\n");
        ProjectConfiguration.ensureClaudeMd(project);
        McpJsonInstaller.installProject(project, null);

        var checks = checksById(JSON.readTree(DoctorCommand.toJson(DoctorCommand.inspect(project))));

        assertEquals("pass", checks.get("quill_instructions_outside_block").path("status").asText());
        assertEquals("pass", checks.get("mcp_server_names").path("status").asText());
    }

    /** quill init lists .quill/ in the repository's local exclude instead of .gitignore. */
    @Test
    void theLocalGitExcludeCountsAsIgnoringTheIndex(@TempDir Path project) throws Exception {
        Files.writeString(project.resolve("pom.xml"), "<project/>");
        try (var ignored = org.eclipse.jgit.api.Git.init().setDirectory(project.toFile()).call()) {
            ProjectConfiguration.ignoreIndexDirectory(project);
        }

        var checks = checksById(JSON.readTree(DoctorCommand.toJson(DoctorCommand.inspect(project))));

        assertEquals("pass", checks.get("gitignore").path("status").asText(), checks.get("gitignore").toString());
    }
}

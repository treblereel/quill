package org.treblereel.mcp;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Path;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.Callable;
import org.treblereel.mcp.command.CleanCommand;
import org.treblereel.mcp.command.ClientCommand;
import org.treblereel.mcp.command.DoctorCommand;
import org.treblereel.mcp.command.InitCommand;
import org.treblereel.mcp.command.PrefetchCommand;
import org.treblereel.mcp.command.StatusCommand;
import org.treblereel.mcp.command.UpdateCommand;
import org.treblereel.mcp.command.WorkspaceCommand;
import org.treblereel.mcp.diagnostics.DebugTrace;
import org.treblereel.mcp.diagnostics.UxTelemetry;
import org.treblereel.mcp.mcp.project.ProjectRegistry;
import org.treblereel.mcp.mcp.server.McpStdioServer;
import org.treblereel.mcp.mcp.server.McpToolProfile;
import org.treblereel.mcp.workspace.WorkspaceLock;
import org.treblereel.mcp.workspace.WorkspaceProjectScope;
import picocli.CommandLine;
import picocli.CommandLine.Command;
import picocli.CommandLine.IVersionProvider;
import picocli.CommandLine.Option;

@Command(
        name = "quill",
        mixinStandardHelpOptions = true,
        versionProvider = QuillTopCommand.VersionProvider.class,
        subcommands = {
            InitCommand.class,
            UpdateCommand.class,
            StatusCommand.class,
            DoctorCommand.class,
            CleanCommand.class,
            WorkspaceCommand.class,
            ClientCommand.class,
            PrefetchCommand.class
        })
public class QuillTopCommand implements Callable<Integer> {

    static {
        org.treblereel.mcp.index.ProjectConfiguration.useAgentsToolGuide(
                org.treblereel.mcp.mcp.server.CodexToolGuide::text);
    }

    @Option(names = "--kotlin-semantic-worker", hidden = true)
    boolean kotlinSemanticWorker;

    @Option(names = "--mcp", description = "Start an MCP server (stdio transport)")
    boolean mcp;

    @Option(names = "--project", description = "Project path(s) to serve via MCP (repeatable)")
    List<Path> projects;

    @Option(names = "--workspace", description = "Initialized workspace root to serve via MCP")
    Path workspace;

    @Option(
            names = "--tools",
            description =
                    "MCP tool profiles: full, router, compact, codex, claude, core, code, di, git; "
                            + "comma-separated unions are allowed (default: compact)")
    String toolProfiles = "compact";

    @Option(
            names = "--debug",
            description =
                    "Write structured MCP diagnostics to stderr and .quill/debug, and every MCP request/response to .quill/debug/sessions")
    boolean debug;

    @Option(
            names = "--debug-directory",
            description =
                    "Root directory for .quill/debug (defaults to the served workspace or project)")
    Path debugDirectory;

    @Option(
            names = "--telemetry",
            description = "Record local, content-free MCP UX metrics in .quill/telemetry")
    boolean telemetry;

    public static void main(String[] args) {
        CommandLine commandLine = new CommandLine(new QuillTopCommand());
        commandLine.setExecutionExceptionHandler(
                (error, command, parseResult) -> {
                    command.getErr().println("[quill] " + rootMessage(error));
                    return CommandLine.ExitCode.SOFTWARE;
                });
        int exitCode = commandLine.execute(args);
        if (exitCode != 0) System.exit(exitCode);
    }

    private static String rootMessage(Throwable error) {
        Throwable current = error;
        while (current.getCause() != null && current.getCause() != current) {
            current = current.getCause();
        }
        String message = current.getMessage();
        return message == null || message.isBlank() ? current.getClass().getSimpleName() : message;
    }

    public static final class VersionProvider implements IVersionProvider {
        @Override
        public String[] getVersion() {
            return new String[] {"quill " + version()};
        }
    }

    public static String version() {
        String version = QuillTopCommand.class.getPackage().getImplementationVersion();
        if (version == null) version = property("version");
        return version == null ? "dev" : version;
    }

    public static String property(String name) {
        try (InputStream in = QuillTopCommand.class.getResourceAsStream("/quill.properties")) {
            if (in == null) return null;
            Properties properties = new Properties();
            properties.load(in);
            return properties.getProperty(name);
        } catch (IOException ignored) {
            return null;
        }
    }

    @Override
    public Integer call() throws Exception {
        if (kotlinSemanticWorker) {
            return new ProcessBuilder(org.treblereel.mcp.kotlin.KotlinRuntime.workerCommand())
                    .inheritIO()
                    .start()
                    .waitFor();
        }
        if (mcp) {
            DebugTrace.configure(debug || debugEnvironmentEnabled(), diagnosticRoot());
            org.treblereel.mcp.diagnostics.SessionCapture.configure(
                    debug || debugEnvironmentEnabled(), diagnosticRoot());
            org.treblereel.mcp.diagnostics.SessionCapture.started(
                    java.util.Map.of(
                            "version", version(),
                            "mode", workspace != null ? "workspace" : "project",
                            "tools", toolProfiles == null ? "default" : toolProfiles));
            // A client that terminates the server instead of closing stdin still leaves an end
            // line.
            Runtime.getRuntime()
                    .addShutdownHook(
                            new Thread(
                                    () ->
                                            org.treblereel.mcp.diagnostics.SessionCapture.ended(
                                                    "shutdown_signal"),
                                    "quill-session-end"));
            if (debug) org.treblereel.mcp.diagnostics.QuillLog.enableDebug();
            UxTelemetry.configure(
                    telemetry || telemetryEnvironmentEnabled(), diagnosticRoot(), toolProfiles);
            ProjectRegistry registry;
            WorkspaceLock workspaceLock = null;
            if (workspace != null) {
                if (projects != null && !projects.isEmpty()) {
                    throw new IllegalArgumentException(
                            "--workspace cannot be combined with --project");
                }
                WorkspaceProjectScope workspaceScope = new WorkspaceProjectScope(workspace);
                workspaceLock = WorkspaceLock.tryAcquireShared(workspaceScope.root());
                if (workspaceLock == null) {
                    throw new IllegalStateException(
                            "Workspace is being cleared: " + workspaceScope.root());
                }
                registry = new ProjectRegistry(workspaceScope);
            } else {
                registry = new ProjectRegistry();
                if (projects != null && !projects.isEmpty()) {
                    for (Path p : projects) registry.register(p);
                } else {
                    registry.register(null);
                }
            }
            try (WorkspaceLock lock = workspaceLock) {
                McpStdioServer.start(
                        registry, System.in, System.out, McpToolProfile.parse(toolProfiles));
                org.treblereel.mcp.diagnostics.SessionCapture.ended("stdin_eof");
            } catch (RuntimeException failure) {
                org.treblereel.mcp.diagnostics.SessionCapture.ended(
                        "failed: " + failure.getClass().getSimpleName());
                throw failure;
            }
            return CommandLine.ExitCode.OK;
        }
        System.err.println(
                "Use a subcommand (init, update, status, doctor, clean, workspace, client)"
                        + " or --mcp to start the MCP server.");
        System.err.println("Run 'quill --help' for more information.");
        return CommandLine.ExitCode.USAGE;
    }

    private Path diagnosticRoot() {
        if (debugDirectory != null) return debugDirectory;
        if (workspace != null) return workspace;
        if (projects != null && projects.size() == 1) return projects.getFirst();
        return Path.of("");
    }

    private static boolean debugEnvironmentEnabled() {
        String value = System.getenv("QUILL_DEBUG");
        return value != null
                && (value.equals("1")
                        || value.equalsIgnoreCase("true")
                        || value.equalsIgnoreCase("yes"));
    }

    private static boolean telemetryEnvironmentEnabled() {
        String value = System.getenv("QUILL_TELEMETRY");
        return value != null
                && (value.equals("1")
                        || value.equalsIgnoreCase("true")
                        || value.equalsIgnoreCase("yes"));
    }
}

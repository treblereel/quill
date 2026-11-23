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

    @Option(names = "--daemon", hidden = true)
    boolean daemon;

    @Option(
            names = "--standalone",
            description =
                    "Serve MCP from this process alone instead of sharing one daemon per root"
                            + " (also QUILL_DAEMON=0)")
    boolean standalone;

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
        if (daemon) return runDaemon();
        if (mcp && servedByDaemon()) return CommandLine.ExitCode.OK;
        if (mcp) {
            serveStandalone(System.in, System.out);
            return CommandLine.ExitCode.OK;
        }
        System.err.println(
                "Use a subcommand (init, update, status, doctor, clean, workspace, client)"
                        + " or --mcp to start the MCP server.");
        System.err.println("Run 'quill --help' for more information.");
        return CommandLine.ExitCode.USAGE;
    }

    /** Today's server: this process owns the registry and answers the client itself. */
    private void serveStandalone(InputStream in, java.io.OutputStream out) throws IOException {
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
        Served served = openRegistry();
        ProjectRegistry registry = served.registry();
        try (WorkspaceLock lock = served.lock()) {
            McpStdioServer.start(registry, in, out, McpToolProfile.parse(toolProfiles));
            org.treblereel.mcp.diagnostics.SessionCapture.ended("stdin_eof");
        } catch (RuntimeException failure) {
            org.treblereel.mcp.diagnostics.SessionCapture.ended(
                    "failed: " + failure.getClass().getSimpleName());
            throw failure;
        }
    }

    /** The registry of the served roots, with the workspace lock that keeps them from removal. */
    private record Served(ProjectRegistry registry, WorkspaceLock lock) {}

    private Served openRegistry() throws IOException {
        if (workspace != null) {
            if (projects != null && !projects.isEmpty()) {
                throw new IllegalArgumentException("--workspace cannot be combined with --project");
            }
            WorkspaceProjectScope workspaceScope = new WorkspaceProjectScope(workspace);
            WorkspaceLock workspaceLock = WorkspaceLock.tryAcquireShared(workspaceScope.root());
            if (workspaceLock == null) {
                throw new IllegalStateException(
                        "Workspace is being cleared: " + workspaceScope.root());
            }
            return new Served(new ProjectRegistry(workspaceScope), workspaceLock);
        }
        ProjectRegistry registry = new ProjectRegistry();
        if (projects != null && !projects.isEmpty()) {
            for (Path p : projects) registry.register(p);
        } else {
            registry.register(null);
        }
        return new Served(registry, null);
    }

    /**
     * Runs this session through the daemon shared by every Quill of the same root and build,
     * starting it if needed. False when this process must serve on its own: asked to, no single
     * root, or no daemon answered in time.
     */
    private boolean servedByDaemon() {
        if (workspace != null && projects != null && !projects.isEmpty()) return false;
        var reason =
                org.treblereel.mcp.daemon.DaemonProxy.standaloneReason(
                        standalone,
                        System::getenv,
                        System.getProperty("os.name"),
                        workspace,
                        projects);
        if (reason.isPresent()) return false;
        try {
            var key =
                    org.treblereel.mcp.daemon.DaemonKey.of(
                            workspace,
                            projects,
                            org.treblereel.mcp.daemon.DaemonLauncher.selfIdentity(),
                            version());
            if (key.isEmpty()) return false;
            var hello =
                    new org.treblereel.mcp.daemon.DaemonHello(
                            "",
                            toolProfiles,
                            debug || debugEnvironmentEnabled(),
                            diagnosticRoot().toAbsolutePath().normalize().toString(),
                            telemetry || telemetryEnvironmentEnabled(),
                            ProcessHandle.current().pid(),
                            version(),
                            false);
            java.time.Duration timeout =
                    java.time.Duration.ofSeconds(seconds("QUILL_DAEMON_START_SECONDS", 10));
            List<String> rootOptions =
                    List.of(
                            workspace != null ? "--workspace" : "--project",
                            key.get().root().toString());
            var outcome =
                    org.treblereel.mcp.daemon.DaemonProxy.run(
                            key.get(),
                            hello,
                            System.in,
                            System.out,
                            timeout,
                            () ->
                                    org.treblereel.mcp.daemon.DaemonLauncher.start(
                                            key.get(), rootOptions),
                            this::standaloneSession);
            if (outcome == org.treblereel.mcp.daemon.DaemonProxy.Outcome.SERVED) return true;
            System.err.println(
                    "[quill] Daemon unavailable (none answered within "
                            + timeout.toSeconds()
                            + " s); serving standalone.");
        } catch (RuntimeException unavailable) {
            System.err.println(
                    "[quill] Daemon unavailable ("
                            + rootMessage(unavailable)
                            + "); serving standalone.");
        }
        return false;
    }

    /**
     * The last resort of a proxy that lost its daemon for good: this process becomes the server for
     * the rest of the session, behind a pair of pipes.
     */
    private org.treblereel.mcp.daemon.DaemonProxy.StandaloneSession standaloneSession() {
        try {
            var toServer = new java.io.PipedOutputStream();
            var serverIn = new java.io.PipedInputStream(toServer, 1 << 16);
            var fromServer = new java.io.PipedInputStream(1 << 16);
            var serverOut = new java.io.PipedOutputStream(fromServer);
            System.err.println("[quill] Daemon lost; serving the rest of the session standalone.");
            Thread server =
                    new Thread(
                            () -> {
                                try (serverOut) {
                                    serveStandalone(serverIn, serverOut);
                                } catch (IOException | RuntimeException failed) {
                                    System.err.println("[quill] " + rootMessage(failed));
                                }
                            },
                            "quill-standalone");
            server.setDaemon(true);
            server.start();
            return new org.treblereel.mcp.daemon.DaemonProxy.StandaloneSession() {
                @Override
                public java.io.OutputStream toServer() {
                    return toServer;
                }

                @Override
                public InputStream fromServer() {
                    return fromServer;
                }
            };
        } catch (IOException failed) {
            return null;
        }
    }

    /** The one working process of a root: serves every session that connects, exits when unused. */
    private Integer runDaemon() throws Exception {
        var key =
                org.treblereel.mcp.daemon.DaemonKey.of(
                                workspace,
                                projects,
                                org.treblereel.mcp.daemon.DaemonLauncher.selfIdentity(),
                                version())
                        .orElseThrow(
                                () ->
                                        new IllegalArgumentException(
                                                "--daemon needs one --workspace or --project root"));
        // Before anything else: a signal to the starter's process group must not reach the daemon.
        org.treblereel.mcp.daemon.DaemonLauncher.leaveStarterSession();
        Served served = openRegistry();
        try (WorkspaceLock lock = served.lock()) {
            var server =
                    org.treblereel.mcp.daemon.DaemonServer.open(
                            key,
                            served.registry(),
                            version(),
                            java.time.Duration.ofSeconds(seconds("QUILL_DAEMON_IDLE_SECONDS", 60)));
            if (server.isEmpty()) {
                // Another daemon already serves this root and build.
                served.registry().close();
                return CommandLine.ExitCode.OK;
            }
            Runtime.getRuntime()
                    .addShutdownHook(new Thread(server.get()::close, "quill-daemon-stop"));
            try (AutoCloseable runtime = McpStdioServer.sharedRuntime(served.registry())) {
                server.get().awaitExit();
            }
        }
        return CommandLine.ExitCode.OK;
    }

    private static long seconds(String name, long fallback) {
        try {
            String value = System.getenv(name);
            long parsed = value == null ? fallback : Long.parseLong(value.trim());
            return parsed > 0 ? parsed : fallback;
        } catch (NumberFormatException invalid) {
            return fallback;
        }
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

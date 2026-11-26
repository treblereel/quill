package org.treblereel.mcp.mcp.server;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.modelcontextprotocol.json.jackson2.JacksonMcpJsonMapper;
import io.modelcontextprotocol.json.schema.JsonSchemaValidator.ValidationResponse;
import io.modelcontextprotocol.server.McpServer;
import io.modelcontextprotocol.server.transport.StdioServerTransportProvider;
import io.modelcontextprotocol.spec.McpSchema.ServerCapabilities;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import org.treblereel.mcp.QuillTopCommand;
import org.treblereel.mcp.mcp.project.ProjectRegistry;
import org.treblereel.mcp.mcp.semantic.JavaSemanticQueries;
import org.treblereel.mcp.mcp.semantic.KotlinSemanticQueries;
import org.treblereel.mcp.mcp.tools.QuillTools;
import reactor.core.scheduler.Scheduler;
import reactor.core.scheduler.Schedulers;

public final class McpStdioServer {

    static final int DEFAULT_MAX_CONCURRENT_REQUESTS =
            org.treblereel.mcp.db.ReadConcurrency.DEFAULT_REQUESTS;
    static final int DEFAULT_MAX_QUEUED_REQUESTS_PER_WORKER = 64;
    static final Duration DEFAULT_REQUEST_TIMEOUT = Duration.ofSeconds(30);
    static final Duration SHUTDOWN_TIMEOUT = Duration.ofSeconds(5);

    private McpStdioServer() {}

    public static void start(ProjectRegistry registry, InputStream input, OutputStream output) {
        start(registry, input, output, McpToolProfile.full());
    }

    public static void start(
            ProjectRegistry registry,
            InputStream input,
            OutputStream output,
            McpToolProfile profile) {
        registry.prewarmAsync();
        startServer(
                new QuillTools(registry),
                QuillTools.class,
                input,
                output,
                positiveEnvironmentDuration("QUILL_MCP_REQUEST_TIMEOUT", DEFAULT_REQUEST_TIMEOUT),
                profile,
                registry,
                org.treblereel.mcp.diagnostics.SessionCapture.Session.process(),
                true);
    }

    /**
     * What the sessions of a shared daemon have in common: the registry's warm-ups and the semantic
     * workers. Closing it closes the registry and those workers, as a stdio server does at its end.
     */
    public static AutoCloseable sharedRuntime(ProjectRegistry registry) {
        var lock = new Object();
        var stopped = new java.util.concurrent.atomic.AtomicBoolean();
        var stopWarmups = new java.util.ArrayList<Runnable>();
        registry.prewarmAsync()
                .thenRun(
                        () -> {
                            synchronized (lock) {
                                if (stopped.get()) return;
                                stopWarmups.add(KotlinSemanticQueries.startWarmup(registry));
                                stopWarmups.add(JavaSemanticQueries.startWarmup(registry));
                            }
                        });
        return () -> {
            synchronized (lock) {
                stopped.set(true);
                stopWarmups.forEach(Runnable::run);
            }
            registry.close();
            KotlinSemanticQueries.closeWarmup();
            JavaSemanticQueries.close();
            org.treblereel.mcp.kotlin.KotlinWorkerClient.shared().close();
        };
    }

    /**
     * Runs one MCP session over a registry it does not own, until {@code input} ends: the shared
     * daemon's connections. The registry, its warm-ups and the shared workers outlive the session;
     * its traffic goes to a capture file of its own.
     */
    public static void serve(
            ProjectRegistry registry,
            InputStream input,
            OutputStream output,
            McpToolProfile profile,
            org.treblereel.mcp.diagnostics.SessionDiagnostics diagnostics) {
        serve(registry, input, output, profile, diagnostics, capture -> {});
    }

    /** As above; {@code opened} learns the session's capture, so its holder can end it. */
    public static void serve(
            ProjectRegistry registry,
            InputStream input,
            OutputStream output,
            McpToolProfile profile,
            org.treblereel.mcp.diagnostics.SessionDiagnostics diagnostics,
            java.util.function.Consumer<org.treblereel.mcp.diagnostics.SessionCapture.Session>
                    opened) {
        try (var capture =
                org.treblereel.mcp.diagnostics.SessionCapture.Session.open(
                        diagnostics.debug(), diagnostics.debugRoot())) {
            capture.started(diagnostics.details());
            opened.accept(capture);
            String reason = "stdin_eof";
            try {
                startServer(
                        new QuillTools(registry),
                        QuillTools.class,
                        input,
                        output,
                        positiveEnvironmentDuration(
                                "QUILL_MCP_REQUEST_TIMEOUT", DEFAULT_REQUEST_TIMEOUT),
                        profile,
                        registry,
                        capture,
                        false);
            } catch (RuntimeException failure) {
                reason = "failed: " + failure.getClass().getSimpleName();
                throw failure;
            } finally {
                capture.ended(reason);
            }
        }
    }

    static void start(
            Object tools,
            Class<?> toolType,
            InputStream input,
            OutputStream output,
            Duration requestTimeout) {
        startServer(
                tools,
                toolType,
                input,
                output,
                requestTimeout,
                McpToolProfile.full(),
                null,
                org.treblereel.mcp.diagnostics.SessionCapture.Session.process(),
                true);
    }

    private static void startServer(
            Object tools,
            Class<?> toolType,
            InputStream input,
            OutputStream output,
            Duration requestTimeout,
            McpToolProfile profile,
            ProjectRegistry registry,
            org.treblereel.mcp.diagnostics.SessionCapture.Session capture,
            boolean owner) {
        CountDownLatch eof = new CountDownLatch(1);
        InputStream serverInput = new EofAwareInputStream(input, eof);
        var mapper = new JacksonMcpJsonMapper(new ObjectMapper());
        Scheduler toolScheduler =
                Schedulers.newBoundedElastic(
                        // The same limit sizes each generation's reader pool.
                        org.treblereel.mcp.db.ReadConcurrency.requests(),
                        positiveEnvironmentValue(
                                "QUILL_MCP_MAX_QUEUED_PER_WORKER",
                                DEFAULT_MAX_QUEUED_REQUESTS_PER_WORKER),
                        "quill-mcp");
        Scheduler responseScheduler = Schedulers.newSingle("quill-mcp-response");
        // Each stdin line goes to the protocol era it belongs to; both write whole lines to output.
        var router = new StdioProtocolRouter(serverInput, output, new ObjectMapper());
        var transport =
                new StdioServerTransportProvider(
                        mapper, router.legacyInput(), router.legacyOutput()) {
                    @Override
                    public void setSessionFactory(
                            io.modelcontextprotocol.spec.McpServerSession.Factory factory) {
                        super.setSessionFactory(
                                delegate -> {
                                    var serialized =
                                            new io.modelcontextprotocol.spec.McpServerTransport() {
                                                @Override
                                                public reactor.core.publisher.Mono<Void>
                                                        sendMessage(
                                                                io.modelcontextprotocol.spec
                                                                                .McpSchema
                                                                                .JSONRPCMessage
                                                                        message) {
                                                    // Catalog, handshake and tool responses share
                                                    // the SDK's single-producer sink.
                                                    return reactor.core.publisher.Mono.defer(
                                                                    () -> {
                                                                        capture.outgoing(message);
                                                                        return delegate.sendMessage(
                                                                                message);
                                                                    })
                                                            .subscribeOn(responseScheduler);
                                                }

                                                @Override
                                                public <T> T unmarshalFrom(
                                                        Object data,
                                                        io.modelcontextprotocol.json.TypeRef<T>
                                                                type) {
                                                    return delegate.unmarshalFrom(data, type);
                                                }

                                                @Override
                                                public reactor.core.publisher.Mono<Void>
                                                        closeGracefully() {
                                                    return delegate.closeGracefully();
                                                }

                                                @Override
                                                public void close() {
                                                    delegate.close();
                                                }
                                            };
                                    return new CancellableMcpSession(
                                            factory.create(serialized),
                                            serialized,
                                            requestTimeout,
                                            capture);
                                });
                    }
                };
        var specifications =
                McpToolCatalog.create(
                        tools, toolType, toolScheduler, responseScheduler, requestTimeout, profile);

        String instructions =
                serverInstructions(
                        profile, tools instanceof QuillTools quill ? quill.workspaceMode() : null);
        var server =
                McpServer.async(transport)
                        .serverInfo("quill", QuillTopCommand.version())
                        .instructions(instructions)
                        .capabilities(ServerCapabilities.builder().tools(false).build())
                        .tools(specifications)
                        .requestTimeout(requestTimeout)
                        .jsonSchemaValidator((schema, value) -> ValidationResponse.asValid(""))
                        // McpToolCatalog performs the small set of validations Quill needs.
                        // Avoiding the generic JSON Schema engine removes four otherwise
                        // unused libraries and their transitive native-image metadata.
                        .validateToolInputs(false)
                        .build();
        router.observeModern(
                line -> captureModern(capture, mapper, line, true),
                line -> captureModern(capture, mapper, line, false));
        var modern =
                ModernMcpServer.start(
                        specifications, mapper, QuillTopCommand.version(), instructions, router);
        router.start();
        var startupLock = new Object();
        var stopped = new java.util.concurrent.atomic.AtomicBoolean();
        var stopWarmups = new java.util.ArrayList<Runnable>();
        if (owner && registry != null)
            registry.prewarmAsync()
                    .thenRun(
                            () -> {
                                synchronized (startupLock) {
                                    if (stopped.get()) return;
                                    stopWarmups.add(KotlinSemanticQueries.startWarmup(registry));
                                    stopWarmups.add(JavaSemanticQueries.startWarmup(registry));
                                }
                            });
        try {
            eof.await();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } finally {
            synchronized (startupLock) {
                stopped.set(true);
                stopWarmups.forEach(Runnable::run);
            }
            try {
                // Cancelling the worker scheduler first interrupts active blocking tool calls and
                // prevents an abandoned client from keeping the stdio process alive indefinitely.
                toolScheduler.dispose();
                modern.close(SHUTDOWN_TIMEOUT);
                server.closeGracefully().block(SHUTDOWN_TIMEOUT);
            } finally {
                responseScheduler.dispose();
                // A session of the shared daemon leaves the registry and the workers to it.
                if (owner) {
                    if (registry != null) registry.close();
                    KotlinSemanticQueries.closeWarmup();
                    JavaSemanticQueries.close();
                    org.treblereel.mcp.kotlin.KotlinWorkerClient.shared().close();
                }
            }
        }
    }

    /** Records a modern-era line the way the legacy session records its own messages. */
    private static void captureModern(
            org.treblereel.mcp.diagnostics.SessionCapture.Session capture,
            JacksonMcpJsonMapper mapper,
            String line,
            boolean incoming) {
        if (capture.file() == null) return;
        try {
            var message =
                    io.modelcontextprotocol.spec.McpSchema.deserializeJsonRpcMessage(mapper, line);
            if (!incoming) {
                capture.outgoing(message);
                return;
            }
            capture.incoming(message);
            if (message
                            instanceof
                            io.modelcontextprotocol.spec.McpSchema.JSONRPCNotification notification
                    && "notifications/cancelled".equals(notification.method())
                    && notification.params() instanceof java.util.Map<?, ?> params)
                capture.cancelled(params.get("requestId"));
        } catch (java.io.IOException | RuntimeException unreadable) {
            org.treblereel.mcp.diagnostics.QuillLog.swallowed(unreadable);
        }
    }

    static String serverInstructions(McpToolProfile profile) {
        return serverInstructions(profile, null);
    }

    static String serverInstructions(McpToolProfile profile, Boolean workspaceMode) {
        String instructions =
                "Quill supplies read-only code intelligence for indexed JVM projects. "
                        + "Known targets can be queried directly. ";
        if (profile.listsOverview())
            instructions +=
                    workspaceMode == null
                            ? "For get_overview, use view=compact only if launch arguments confirm --workspace; otherwise omit arguments. "
                            : workspaceMode
                                    ? "Server mode: workspace (--workspace). For inventory, use get_overview view=compact, then select a project for full details. "
                                    : "Server mode: single_project (no --workspace). If using get_overview, call without arguments, not view=compact. ";
        instructions +=
                "Follow retry_with on mode errors. Read structuredContent even when text is empty. ";
        if (profile.router() || profile.includes("change_session")) {
            instructions +=
                    "For a code change, query change_session(change, targets) "
                            + "before editing or choosing a build, then follow directive.primary_action and "
                            + "phase_gate. ";
        }
        instructions +=
                "Quill never runs builds or tests. This server exposes tools, not resources.";
        if (profile.router()) {
            if (!profile.tools().isEmpty()) {
                return instructions
                        + " For other operations, use catalog discovery, then execute_tool.";
            }
            return instructions
                    + " Obtain query schemas through catalog discovery, then execute_tool.";
        }
        return instructions
                + " If a query is not in this profile, use the available specialized tools.";
    }

    private static int positiveEnvironmentValue(String name, int fallback) {
        String configured = System.getenv(name);
        if (configured == null || configured.isBlank()) return fallback;
        try {
            int value = Integer.parseInt(configured);
            return value > 0 ? value : fallback;
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }

    static Duration positiveDurationValue(String configured, Duration fallback) {
        if (configured == null || configured.isBlank()) return fallback;
        try {
            long seconds = Long.parseLong(configured.trim());
            return seconds > 0 ? Duration.ofSeconds(seconds) : fallback;
        } catch (NumberFormatException | ArithmeticException ignored) {
            return fallback;
        }
    }

    private static Duration positiveEnvironmentDuration(String name, Duration fallback) {
        return positiveDurationValue(System.getenv(name), fallback);
    }

    private static final class EofAwareInputStream extends FilterInputStream {
        private final CountDownLatch eof;

        private EofAwareInputStream(InputStream delegate, CountDownLatch eof) {
            super(delegate);
            this.eof = eof;
        }

        @Override
        public int read() throws IOException {
            try {
                return signal(super.read());
            } catch (IOException failure) {
                // A broken input never reaches EOF; the server must still stop instead of waiting
                // forever.
                eof.countDown();
                throw failure;
            }
        }

        @Override
        public int read(byte[] bytes, int offset, int length) throws IOException {
            try {
                return signal(super.read(bytes, offset, length));
            } catch (IOException failure) {
                eof.countDown();
                throw failure;
            }
        }

        @Override
        public void close() throws IOException {
            try {
                super.close();
            } finally {
                eof.countDown();
            }
        }

        private int signal(int result) {
            if (result < 0) eof.countDown();
            return result;
        }
    }
}

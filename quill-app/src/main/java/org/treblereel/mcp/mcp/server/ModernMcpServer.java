package org.treblereel.mcp.mcp.server;

import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.json.schema.JsonSchemaValidator.ValidationResponse;
import io.modelcontextprotocol.modern.McpSchema.CacheScope;
import io.modelcontextprotocol.modern.McpSchema.CallToolResult;
import io.modelcontextprotocol.modern.McpSchema.Implementation;
import io.modelcontextprotocol.modern.McpSchema.TextContent;
import io.modelcontextprotocol.modern.McpSchema.Tool;
import io.modelcontextprotocol.modern.server.McpAsyncResponse;
import io.modelcontextprotocol.modern.server.McpRequestContext;
import io.modelcontextprotocol.modern.server.McpServer;
import io.modelcontextprotocol.modern.server.feature.McpAsyncTool;
import io.modelcontextprotocol.modern.server.feature.McpAsyncToolRepository;
import io.modelcontextprotocol.modern.server.feature.ToolsFeature;
import io.modelcontextprotocol.modern.server.feature.ToolsPage;
import io.modelcontextprotocol.modern.server.transport.StdioMcpTransport;
import io.modelcontextprotocol.server.McpServerFeatures.AsyncToolSpecification;
import io.modelcontextprotocol.spec.McpSchema;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.treblereel.mcp.diagnostics.QuillLog;
import org.treblereel.mcp.diagnostics.SessionCapture;
import reactor.core.publisher.Mono;

/**
 * The MCP 2026-07-28 side of the stdio server: server/discover, then tools/list and tools/call
 * carrying their protocol version in {@code _meta}, with no initialize. Each tool runs the same
 * handler as on the legacy side, so timeouts, preparation waits and telemetry stay one code path;
 * only the request and result records are converted.
 */
final class ModernMcpServer {
    /** Reactor context key for the client name, which the legacy side takes from initialize. */
    static final String CLIENT = "quill.client";

    private final McpServer server;
    private final StdioMcpTransport transport;

    private ModernMcpServer(McpServer server, StdioMcpTransport transport) {
        this.server = server;
        this.transport = transport;
    }

    static ModernMcpServer start(
            List<AsyncToolSpecification> specifications,
            McpJsonMapper mapper,
            String version,
            String instructions,
            StdioProtocolRouter router) {
        McpServer server =
                McpServer.builder()
                        .serverInfo(new Implementation("quill", null, version, null, null, null))
                        .instructions(instructions)
                        .jsonMapper(mapper)
                        .feature(
                                ToolsFeature.ofAsync(
                                        repository(specifications, mapper),
                                        mapper,
                                        // McpToolCatalog validates arguments itself, as on the
                                        // legacy side (no JSON Schema engine in the image).
                                        (schema, value) -> ValidationResponse.asValid(""),
                                        0L,
                                        CacheScope.PRIVATE))
                        .build();
        StdioMcpTransport transport =
                new StdioMcpTransport(server, mapper, router.modernInput(), router.modernOutput());
        transport.start().subscribe(ignored -> {}, QuillLog::swallowed);
        return new ModernMcpServer(server, transport);
    }

    static McpAsyncToolRepository repository(
            List<AsyncToolSpecification> specifications, McpJsonMapper mapper) {
        Map<String, McpAsyncTool> tools = new LinkedHashMap<>();
        for (AsyncToolSpecification specification : specifications) {
            Tool definition = mapper.convertValue(specification.tool(), Tool.class);
            tools.put(
                    definition.name(),
                    McpAsyncTool.of(
                            definition,
                            (context, request) ->
                                    specification
                                            .callHandler()
                                            .apply(
                                                    null,
                                                    new McpSchema.CallToolRequest(
                                                            request.name(),
                                                            request.arguments() == null
                                                                    ? Map.of()
                                                                    : request.arguments(),
                                                            request.meta()))
                                            .contextWrite(
                                                    reactor ->
                                                            withClient(
                                                                    reactor.put(
                                                                            SessionCapture.RPC_ID,
                                                                            context.requestId()),
                                                                    context))
                                            .map(
                                                    result ->
                                                            McpAsyncResponse.result(
                                                                    converted(mapper, result)))));
        }
        List<Tool> listed = tools.values().stream().map(McpAsyncTool::definition).toList();
        return new McpAsyncToolRepository() {
            @Override
            public Mono<ToolsPage> list(McpRequestContext context, String cursor) {
                return Mono.just(ToolsPage.of(listed));
            }

            @Override
            public Mono<McpAsyncTool> find(McpRequestContext context, String name) {
                return Mono.justOrEmpty(tools.get(name));
            }
        };
    }

    /**
     * The SDK fills an empty content list with the serialized structuredContent, which would send
     * every structured answer twice; the legacy side sends one empty text block instead.
     */
    static CallToolResult converted(McpJsonMapper mapper, McpSchema.CallToolResult result) {
        CallToolResult modern = mapper.convertValue(result, CallToolResult.class);
        if (!modern.content().isEmpty() || modern.structuredContent() == null) return modern;
        return new CallToolResult(
                List.of(TextContent.builder("").build()),
                modern.structuredContent(),
                modern.isError(),
                modern.resultType(),
                modern.meta());
    }

    private static reactor.util.context.Context withClient(
            reactor.util.context.Context reactor, McpRequestContext context) {
        var client = context.clientInfo();
        return client == null
                ? reactor
                : reactor.put(CLIENT, client.name() + "/" + client.version());
    }

    void close(Duration timeout) {
        try {
            transport.closeGracefully().block(timeout);
        } catch (RuntimeException slow) {
            QuillLog.swallowed(slow);
        } finally {
            server.closeGracefully();
        }
    }
}

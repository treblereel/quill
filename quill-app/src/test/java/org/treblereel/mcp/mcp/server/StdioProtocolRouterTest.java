package org.treblereel.mcp.mcp.server;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import org.junit.jupiter.api.Test;
import org.treblereel.mcp.mcp.server.StdioProtocolRouter.Route;

/** Which protocol era each stdin line belongs to (MCP 2026-07-28 next to 2025-11-25). */
class StdioProtocolRouterTest {
    private static final String MODERN_META =
            "\"_meta\":{\"io.modelcontextprotocol/protocolVersion\":\"2026-07-28\","
                    + "\"io.modelcontextprotocol/clientCapabilities\":{}}";

    private static StdioProtocolRouter router() {
        return new StdioProtocolRouter(
                new ByteArrayInputStream(new byte[0]),
                new ByteArrayOutputStream(),
                new ObjectMapper());
    }

    @Test
    void requestsCarryingAModernVersionGoToTheModernServer() {
        var router = router();
        assertEquals(
                Route.MODERN,
                router.route(
                        "{\"jsonrpc\":\"2.0\",\"id\":\"server-discover-probe-1\",\"method\":\"server/discover\",\"params\":{"
                                + MODERN_META
                                + "}}"));
        assertEquals(
                Route.MODERN,
                router.route(
                        "{\"jsonrpc\":\"2.0\",\"id\":7,\"method\":\"tools/call\",\"params\":{\"name\":\"x\","
                                + MODERN_META
                                + "}}"));
    }

    @Test
    void legacyTrafficStaysOnTheLegacyServer() {
        var router = router();
        assertEquals(
                Route.LEGACY,
                router.route(
                        "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{\"protocolVersion\":\"2025-11-25\",\"capabilities\":{},\"clientInfo\":{\"name\":\"c\",\"version\":\"1\"}}}"));
        assertEquals(
                Route.LEGACY,
                router.route("{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}"));
        assertEquals(
                Route.LEGACY,
                router.route(
                        "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/call\",\"params\":{\"name\":\"x\",\"_meta\":{\"progressToken\":\"p\"}}}"));
        // A client's answer to a server request, and lines the legacy transport reports itself.
        assertEquals(Route.LEGACY, router.route("{\"jsonrpc\":\"2.0\",\"id\":5,\"result\":{}}"));
        assertEquals(Route.LEGACY, router.route("not json"));
        assertEquals(Route.LEGACY, router.route("[1,2]"));
    }

    @Test
    void cancellationFollowsTheRequestItCancels() {
        var router = router();
        router.route(
                "{\"jsonrpc\":\"2.0\",\"id\":7,\"method\":\"tools/call\",\"params\":{\"name\":\"x\","
                        + MODERN_META
                        + "}}");
        router.route(
                "{\"jsonrpc\":\"2.0\",\"id\":\"7\",\"method\":\"tools/call\",\"params\":{\"name\":\"x\"}}");
        assertEquals(
                Route.MODERN,
                router.route(
                        "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/cancelled\",\"params\":{\"requestId\":7}}"));
        // The string id "7" is another request, sent with the legacy protocol.
        assertEquals(
                Route.LEGACY,
                router.route(
                        "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/cancelled\",\"params\":{\"requestId\":\"7\"}}"));
        assertEquals(
                Route.LEGACY,
                router.route(
                        "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/cancelled\",\"params\":{\"requestId\":99}}"));
    }

    @Test
    void aCancelledModernIdIsForgotten() {
        // The SDK sends no response for a cancelled request, so the cancel itself frees the id.
        var router = router();
        router.route(
                "{\"jsonrpc\":\"2.0\",\"id\":7,\"method\":\"tools/call\",\"params\":{\"name\":\"x\","
                        + MODERN_META
                        + "}}");
        String cancel =
                "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/cancelled\",\"params\":{\"requestId\":7}}";
        assertEquals(Route.MODERN, router.route(cancel));
        assertEquals(Route.LEGACY, router.route(cancel));
    }

    @Test
    void anAnsweredModernIdNoLongerClaimsCancellations() {
        var router = router();
        router.route(
                "{\"jsonrpc\":\"2.0\",\"id\":7,\"method\":\"tools/call\",\"params\":{\"name\":\"x\","
                        + MODERN_META
                        + "}}");
        router.answered("{\"jsonrpc\":\"2.0\",\"id\":7,\"result\":{}}");
        assertEquals(
                Route.LEGACY,
                router.route(
                        "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/cancelled\",\"params\":{\"requestId\":7}}"));
    }
}

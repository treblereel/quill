package org.treblereel.mcp.diagnostics;

import java.nio.file.Path;
import java.util.Map;

/**
 * What one MCP session asked for in diagnostics: whether to capture its traffic, under which root,
 * and the details its session_start line carries (tool profile, mode, version).
 */
public record SessionDiagnostics(boolean debug, Path debugRoot, Map<String, String> details) {

    public SessionDiagnostics {
        details = details == null ? Map.of() : Map.copyOf(details);
    }

    public static SessionDiagnostics off() {
        return new SessionDiagnostics(false, null, Map.of());
    }
}

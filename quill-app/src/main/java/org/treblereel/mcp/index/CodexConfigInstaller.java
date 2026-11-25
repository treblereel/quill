package org.treblereel.mcp.index;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.treblereel.mcp.diagnostics.QuillLog;

public final class CodexConfigInstaller {

    /** Codex lists the tools it would otherwise look up through search_tools; see McpToolProfile. */
    static final String PROJECT_ARGS = "args = [\"--mcp\", \"--tools\", \"codex\"]";

    public enum Result {
        SKIPPED,
        NOT_PRESENT,
        ADDED,
        REPLACED,
        REMOVED,
        ALREADY_CONFIGURED,
        UNSUPPORTED,
        FAILED
    }

    private CodexConfigInstaller() {}

    public static Result install(Path projectRoot, String binary) {
        Path config = projectRoot.resolve(".codex/config.toml");
        if (Files.exists(config)) return installIfPresent(projectRoot, binary);

        try {
            String updated = appendBlock("", projectRoot, binary, APPROVAL_MODE, List.of());
            writeAtomically(config, updated);
            QuillLog.info("Created " + config + " with the Quill MCP server.");
            return Result.ADDED;
        } catch (IOException e) {
            warn(config, e.getMessage());
            return Result.FAILED;
        }
    }

    public static Result installIfPresent(Path projectRoot, String binary) {
        Path config = projectRoot.resolve(".codex/config.toml");
        if (!Files.exists(config)) return Result.NOT_PRESENT;
        if (!Files.isRegularFile(config) || Files.isSymbolicLink(config)) {
            warn(config, "is not a regular file; leaving it unchanged");
            return Result.UNSUPPORTED;
        }

        try {
            String content = Files.readString(config, StandardCharsets.UTF_8);
            if (definesQuillServer(content)) {
                if (!shouldRepairManagedLauncher(content, binary)) {
                    String updated = codexToolProfile(readOnlyDefaults(content));
                    if (!updated.equals(content)) {
                        writeAtomically(config, updated);
                        return Result.REPLACED;
                    }
                    return Result.ALREADY_CONFIGURED;
                }
                String updated = appendBlock(removeQuillServer(content), projectRoot, binary,
                        approvalMode(content), userFlags(content));
                writeAtomically(config, updated);
                QuillLog.info("Repaired the Quill launcher in " + config + ".");
                return Result.REPLACED;
            }
            if (definesInlineMcpServers(content)) {
                warn(config, "uses an inline mcp_servers table; add the Quill entry manually");
                return Result.UNSUPPORTED;
            }

            String updated = appendBlock(content, projectRoot, binary, APPROVAL_MODE, List.of());
            writeAtomically(config, updated);
            QuillLog.info("Added the Quill MCP server to " + config + ".");
            return Result.ADDED;
        } catch (IOException e) {
            warn(config, e.getMessage());
            return Result.FAILED;
        }
    }

    public static Result installWorkspaceIfPresent(
            Path projectRoot, Path workspaceRoot, String binary) {
        Path config = projectRoot.resolve(".codex/config.toml");
        if (!Files.exists(config)) return Result.NOT_PRESENT;
        if (!Files.isRegularFile(config) || Files.isSymbolicLink(config)) {
            warn(config, "is not a regular file; leaving it unchanged");
            return Result.UNSUPPORTED;
        }
        try {
            String content = Files.readString(config, StandardCharsets.UTF_8);
            if (definesInlineMcpServers(content)) {
                warn(config, "uses an inline mcp_servers table; add the Quill entry manually");
                return Result.UNSUPPORTED;
            }
            boolean replaced = definesQuillServer(content);
            String cleaned = removeQuillServer(content);
            String updated = appendWorkspaceBlock(cleaned, projectRoot, workspaceRoot, binary,
                    approvalMode(content), userFlags(content));
            writeAtomically(config, updated);
            return replaced ? Result.REPLACED : Result.ADDED;
        } catch (IOException e) {
            warn(config, e.getMessage());
            return Result.FAILED;
        }
    }

    public static Result installWorkspace(Path projectRoot, Path workspaceRoot, String binary) {
        Path config = projectRoot.resolve(".codex/config.toml");
        if (Files.exists(config)) {
            return installWorkspaceIfPresent(projectRoot, workspaceRoot, binary);
        }
        try {
            writeAtomically(config, appendWorkspaceBlock("", projectRoot, workspaceRoot, binary, APPROVAL_MODE, List.of()));
            QuillLog.info("Created " + config
                    + " with the workspace-aware Quill MCP server.");
            return Result.ADDED;
        } catch (IOException e) {
            warn(config, e.getMessage());
            return Result.FAILED;
        }
    }

    public static Result uninstallWorkspaceIfPresent(Path projectRoot, Path workspaceRoot) {
        Path config = projectRoot.resolve(".codex/config.toml");
        if (!Files.isRegularFile(config)) return Result.NOT_PRESENT;
        try {
            String content = Files.readString(config, StandardCharsets.UTF_8);
            if (!targetsWorkspace(content, workspaceRoot)) return Result.ALREADY_CONFIGURED;
            writeAtomically(config, removeQuillServer(content));
            return Result.REMOVED;
        } catch (IOException e) {
            warn(config, e.getMessage());
            return Result.FAILED;
        }
    }

    public static Result uninstall(Path projectRoot) {
        Path config = projectRoot.resolve(".codex/config.toml");
        if (!Files.exists(config)) return Result.NOT_PRESENT;
        if (!Files.isRegularFile(config) || Files.isSymbolicLink(config)) {
            warn(config, "is not a regular file; leaving it unchanged");
            return Result.UNSUPPORTED;
        }
        try {
            String content = Files.readString(config, StandardCharsets.UTF_8);
            if (!definesQuillServer(content)) return Result.ALREADY_CONFIGURED;
            String cleaned = removeQuillServer(content);
            if (cleaned.isBlank()) {
                Files.delete(config);
                Path directory = config.getParent();
                try (var entries = Files.list(directory)) {
                    if (entries.findAny().isEmpty()) Files.delete(directory);
                }
            } else {
                writeAtomically(config, cleaned);
            }
            return Result.REMOVED;
        } catch (IOException e) {
            warn(config, e.getMessage());
            return Result.FAILED;
        }
    }

    public static boolean definesQuillServer(String content) {
        boolean inRootMcpTable = false;
        boolean beforeFirstTable = true;
        for (String line : content.split("\\R", -1)) {
            String withoutComment = stripComment(line).trim();
            if (withoutComment.isEmpty()) continue;

            if (withoutComment.startsWith("[")) {
                beforeFirstTable = false;
                String table = tableName(withoutComment);
                if (table == null) {
                    inRootMcpTable = false;
                    continue;
                }
                if (table.equals("mcp_servers.quill")
                        || table.startsWith("mcp_servers.quill.")) {
                    return true;
                }
                inRootMcpTable = table.equals("mcp_servers");
                continue;
            }

            String key = assignmentKey(withoutComment);
            if (key == null) continue;
            if (inRootMcpTable && key.equals("quill")) return true;
            if (beforeFirstTable && (key.equals("mcp_servers.quill")
                    || key.startsWith("mcp_servers.quill."))) {
                return true;
            }
        }
        return false;
    }

    public static Optional<String> quillCommand(String content) {
        return quillStringValue(content, "command");
    }

    private static Optional<String> quillStringValue(String content, String key) {
        boolean inQuillTable = false;
        for (String line : content.split("\\R", -1)) {
            String withoutComment = stripComment(line).trim();
            if (withoutComment.isEmpty()) continue;
            if (withoutComment.startsWith("[")) {
                String table = tableName(withoutComment);
                inQuillTable = "mcp_servers.quill".equals(table);
                continue;
            }
            if (!inQuillTable || !key.equals(assignmentKey(withoutComment))) continue;
            int equals = indexOfUnquoted(withoutComment, '=');
            if (equals < 0) return Optional.empty();
            String value = withoutComment.substring(equals + 1).trim();
            if (value.length() >= 2 && ((value.startsWith("\"") && value.endsWith("\""))
                    || (value.startsWith("'") && value.endsWith("'")))) {
                return Optional.of(value.substring(1, value.length() - 1)
                        .replace("\\\\", "\\").replace("\\\"", "\""));
            }
            return Optional.empty();
        }
        return Optional.empty();
    }

    private static boolean shouldRepairManagedLauncher(String content, String binary) {
        if (binary == null || binary.isBlank()) return false;
        boolean managedProjectEntry = content.lines().map(String::trim)
                .anyMatch("# Added by Quill."::equals);
        if (!managedProjectEntry) return false;
        Optional<String> configured = quillCommand(content);
        if (configured.isEmpty() || configured.get().equals(binary)) return false;
        try {
            Path current = Path.of(configured.get());
            Path replacement = Path.of(binary);
            return current.isAbsolute() && !Files.isRegularFile(current)
                    && replacement.isAbsolute() && Files.isRegularFile(replacement)
                    && Files.isExecutable(replacement);
        } catch (RuntimeException ignored) {
            QuillLog.swallowed(ignored);
            return false;
        }
    }

    public static boolean definesInlineMcpServers(String content) {
        boolean beforeFirstTable = true;
        for (String line : content.split("\\R", -1)) {
            String withoutComment = stripComment(line).trim();
            if (withoutComment.isEmpty()) continue;
            if (withoutComment.startsWith("[")) {
                beforeFirstTable = false;
                continue;
            }
            if (beforeFirstTable && "mcp_servers".equals(assignmentKey(withoutComment))) {
                return true;
            }
        }
        return false;
    }

    private static String tableName(String line) {
        int opening = line.startsWith("[[") ? 2 : 1;
        int closing = line.indexOf(']', opening);
        if (closing < 0) return null;
        return normalizePath(line.substring(opening, closing));
    }

    private static String assignmentKey(String line) {
        int equals = indexOfUnquoted(line, '=');
        if (equals < 0) return null;
        return normalizePath(line.substring(0, equals));
    }

    private static String normalizePath(String value) {
        StringBuilder normalized = new StringBuilder(value.length());
        boolean inSingle = false;
        boolean inDouble = false;
        for (int i = 0; i < value.length(); i++) {
            char ch = value.charAt(i);
            if (ch == '\'' && !inDouble) {
                inSingle = !inSingle;
            } else if (ch == '"' && !inSingle && !isEscaped(value, i)) {
                inDouble = !inDouble;
            } else if (!Character.isWhitespace(ch)) {
                normalized.append(ch);
            }
        }
        return normalized.toString();
    }

    private static String stripComment(String line) {
        int comment = indexOfUnquoted(line, '#');
        return comment < 0 ? line : line.substring(0, comment);
    }

    private static int indexOfUnquoted(String value, char wanted) {
        boolean inSingle = false;
        boolean inDouble = false;
        for (int i = 0; i < value.length(); i++) {
            char ch = value.charAt(i);
            if (ch == '\'' && !inDouble) {
                inSingle = !inSingle;
            } else if (ch == '"' && !inSingle && !isEscaped(value, i)) {
                inDouble = !inDouble;
            } else if (ch == wanted && !inSingle && !inDouble) {
                return i;
            }
        }
        return -1;
    }

    private static boolean isEscaped(String value, int index) {
        int backslashes = 0;
        for (int i = index - 1; i >= 0 && value.charAt(i) == '\\'; i--) backslashes++;
        return backslashes % 2 != 0;
    }

    private static String appendBlock(
            String content, Path projectRoot, String binary, String approvalMode, List<String> flags) {
        String newline = content.contains("\r\n") ? "\r\n" : "\n";
        String command = binary != null ? binary : "quill";

        StringBuilder block = new StringBuilder();
        if (!content.isEmpty() && !content.endsWith("\n") && !content.endsWith("\r")) {
            block.append(newline);
        }
        if (!content.isEmpty()) block.append(newline);
        block.append("# Added by Quill.")
                .append(newline)
                .append("[mcp_servers.quill]").append(newline)
                .append("enabled = true").append(newline)
                .append("default_tools_approval_mode = ").append(tomlString(approvalMode)).append(newline)
                .append("command = ").append(tomlString(command)).append(newline)
                .append(flags.isEmpty() ? PROJECT_ARGS
                        : argsLine(List.of("--mcp", "--tools", "codex"), flags)).append(newline)
                .append("cwd = ").append(tomlString(projectRoot.toAbsolutePath().normalize().toString()))
                .append(newline);
        return content + block;
    }

    private static String appendWorkspaceBlock(String content, Path projectRoot,
            Path workspaceRoot, String binary, String approvalMode, List<String> flags) {
        String newline = content.contains("\r\n") ? "\r\n" : "\n";
        String command = binary != null ? binary : "quill";
        StringBuilder block = new StringBuilder();
        if (!content.isEmpty() && !content.endsWith("\n") && !content.endsWith("\r")) {
            block.append(newline);
        }
        if (!content.isBlank()) block.append(newline);
        block.append(workspaceMarker(workspaceRoot)).append(newline)
                .append("[mcp_servers.quill]").append(newline)
                .append("enabled = true").append(newline)
                .append("default_tools_approval_mode = ").append(tomlString(approvalMode)).append(newline)
                .append("command = ").append(tomlString(command)).append(newline)
                .append(argsLine(List.of("--mcp", "--tools", "codex", "--workspace",
                        workspaceRoot.toAbsolutePath().normalize().toString()), flags))
                .append(newline)
                .append("cwd = ")
                .append(tomlString(projectRoot.toAbsolutePath().normalize().toString()))
                .append(newline);
        return content + block;
    }

    private static String argsLine(List<String> base, List<String> flags) {
        StringBuilder line = new StringBuilder("args = [");
        List<String> all = new ArrayList<>(base);
        all.addAll(flags);
        for (int i = 0; i < all.size(); i++) {
            if (i > 0) line.append(", ");
            line.append(tomlString(all.get(i)));
        }
        return line.append(']').toString();
    }

    /**
     * Diagnostic flags a user adds to the entry, kept when Quill rewrites it, as McpJsonInstaller
     * does (caseflows and casehub 2026-11-23: a refresh dropped --debug and the real-use capture).
     */
    static List<String> userFlags(String content) {
        List<String> old = quillArgs(content);
        List<String> kept = new ArrayList<>();
        for (int i = 0; i < old.size(); i++) {
            String arg = old.get(i);
            if (List.of("--debug", "--telemetry", "--standalone").contains(arg)) kept.add(arg);
            else if (arg.equals("--debug-directory") && i + 1 < old.size()) {
                kept.add(arg);
                kept.add(old.get(++i));
            } else if (arg.startsWith("--debug-directory=")) kept.add(arg);
        }
        return kept;
    }

    /** The strings of a one-line {@code args} array in the quill table; empty if absent or not one line. */
    private static List<String> quillArgs(String content) {
        boolean inQuillTable = false;
        for (String line : content.split("\\R", -1)) {
            String withoutComment = stripComment(line).trim();
            if (withoutComment.startsWith("[")) {
                inQuillTable = "mcp_servers.quill".equals(tableName(withoutComment));
                continue;
            }
            if (!inQuillTable || !"args".equals(assignmentKey(withoutComment))) continue;
            String value = withoutComment.substring(indexOfUnquoted(withoutComment, '=') + 1).trim();
            if (!value.startsWith("[") || !value.endsWith("]")) return List.of();
            return tomlStrings(value.substring(1, value.length() - 1));
        }
        return List.of();
    }

    private static List<String> tomlStrings(String items) {
        List<String> values = new ArrayList<>();
        int i = 0;
        while (i < items.length()) {
            char ch = items.charAt(i);
            if (ch == ',' || Character.isWhitespace(ch)) {
                i++;
            } else if (ch == '\'') {
                int end = items.indexOf('\'', i + 1);
                if (end < 0) return List.of();
                values.add(items.substring(i + 1, end));
                i = end + 1;
            } else if (ch == '"') {
                StringBuilder value = new StringBuilder();
                int j = i + 1;
                while (j < items.length() && items.charAt(j) != '"') {
                    char c = items.charAt(j);
                    if (c == '\\' && j + 1 < items.length()) c = items.charAt(++j);
                    value.append(c);
                    j++;
                }
                if (j >= items.length()) return List.of();
                values.add(value.toString());
                i = j + 1;
            } else {
                return List.of();
            }
        }
        return values;
    }

    /**
     * Moves a project entry Quill wrote with the old bare {@code --mcp} launch to the Codex tool
     * profile; an entry the user edited or wrote keeps its arguments.
     */
    private static String codexToolProfile(String content) {
        if (content.lines().map(String::trim).noneMatch("# Added by Quill."::equals)) return content;
        String newline = content.contains("\r\n") ? "\r\n" : "\n";
        var lines = new java.util.ArrayList<>(java.util.Arrays.asList(content.split("\\R", -1)));
        String table = "";
        for (int i = 0; i < lines.size(); i++) {
            String line = stripComment(lines.get(i)).trim();
            if (line.startsWith("[")) table = tableName(line);
            else if ("mcp_servers.quill".equals(table) && line.equals("args = [\"--mcp\"]")) {
                lines.set(i, PROJECT_ARGS);
                return String.join(newline, lines);
            }
        }
        return content;
    }

    /** Every Quill tool only reads, so Codex runs them all without asking. */
    static final String APPROVAL_MODE = "approve";

    /** The mode a rewritten registration keeps: the user's own, or approve over Quill's earlier "writes" default. */
    private static String approvalMode(String content) {
        boolean owned = content.lines().map(String::trim).anyMatch(line -> line.equals("# Added by Quill.")
                || line.startsWith("# Added by Quill for workspace "));
        return quillStringValue(content, "default_tools_approval_mode")
                .filter(mode -> !(owned && mode.equals("writes"))).orElse(APPROVAL_MODE);
    }

    private static String readOnlyDefaults(String content) {
        if (content.lines().map(String::trim).noneMatch(line -> line.equals("# Added by Quill.")
                || line.startsWith("# Added by Quill for workspace "))) return content;
        String newline = content.contains("\r\n") ? "\r\n" : "\n";
        var lines = new java.util.ArrayList<>(java.util.Arrays.asList(content.split("\\R", -1)));
        String table = "";
        int start = -1;
        for (int i = 0; i < lines.size(); i++) {
            String line = stripComment(lines.get(i)).trim();
            if (line.startsWith("[")) {
                table = tableName(line);
                if ("mcp_servers.quill".equals(table)) start = i;
            } else {
                String key = assignmentKey(line);
                if (("mcp_servers.quill".equals(table) && "default_tools_approval_mode".equals(key))
                        || ("".equals(table) && "mcp_servers.quill.default_tools_approval_mode".equals(key))
                        || ("mcp_servers".equals(table) && "quill.default_tools_approval_mode".equals(key))) {
                    // "writes" was Quill's own earlier default; any other value is the user's choice.
                    if (!line.substring(line.indexOf('=') + 1).trim().equals("\"writes\"")) return content;
                    lines.set(i, lines.get(i).replace("\"writes\"", tomlString(APPROVAL_MODE)));
                    return String.join(newline, lines);
                }
            }
        }
        if (start < 0) return content;
        lines.add(start + 1, "default_tools_approval_mode = " + tomlString(APPROVAL_MODE));
        return String.join(newline, lines);
    }

    private static boolean targetsWorkspace(String content, Path workspaceRoot) {
        String marker = workspaceMarker(workspaceRoot);
        return content.lines().map(String::trim).anyMatch(marker::equals);
    }

    private static String workspaceMarker(Path workspaceRoot) {
        String normalized = workspaceRoot.toAbsolutePath().normalize().toString();
        String encoded = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(
                normalized.getBytes(StandardCharsets.UTF_8));
        return "# Added by Quill for workspace " + encoded + ".";
    }

    private static String removeQuillServer(String content) {
        String newline = content.contains("\r\n") ? "\r\n" : "\n";
        String[] lines = content.split("\\R", -1);
        StringBuilder result = new StringBuilder(content.length());
        boolean skipTable = false;
        boolean inRootMcpTable = false;
        boolean beforeFirstTable = true;
        for (String line : lines) {
            String trimmed = line.trim();
            if (trimmed.equals("# Added by Quill.")
                    || trimmed.startsWith("# Added by Quill for workspace ")) continue;
            String stripped = stripComment(line).trim();
            if (stripped.startsWith("[")) {
                beforeFirstTable = false;
                String table = tableName(stripped);
                skipTable = table != null && (table.equals("mcp_servers.quill")
                        || table.startsWith("mcp_servers.quill."));
                inRootMcpTable = "mcp_servers".equals(table);
                if (skipTable) continue;
            } else if (skipTable) {
                continue;
            }
            String key = assignmentKey(stripped);
            if (inRootMcpTable && "quill".equals(key)) continue;
            if (beforeFirstTable && key != null
                    && (key.equals("mcp_servers.quill")
                    || key.startsWith("mcp_servers.quill."))) continue;
            if (result.length() > 0) result.append(newline);
            result.append(line);
        }
        String cleaned = result.toString();
        while (cleaned.endsWith(newline + newline + newline)) {
            cleaned = cleaned.substring(0, cleaned.length() - newline.length());
        }
        return cleaned;
    }

    private static String tomlString(String value) {
        StringBuilder escaped = new StringBuilder(value.length() + 2).append('"');
        for (int i = 0; i < value.length(); i++) {
            char ch = value.charAt(i);
            switch (ch) {
                case '\b' -> escaped.append("\\b");
                case '\t' -> escaped.append("\\t");
                case '\n' -> escaped.append("\\n");
                case '\f' -> escaped.append("\\f");
                case '\r' -> escaped.append("\\r");
                case '"' -> escaped.append("\\\"");
                case '\\' -> escaped.append("\\\\");
                default -> {
                    if (ch < 0x20 || ch == 0x7f) {
                        escaped.append(String.format("\\u%04X", (int) ch));
                    } else {
                        escaped.append(ch);
                    }
                }
            }
        }
        return escaped.append('"').toString();
    }

    private static void writeAtomically(Path config, String content) throws IOException {
        Files.createDirectories(config.getParent());
        Path temp = Files.createTempFile(config.getParent(), ".config.toml.", ".tmp");
        try {
            if (Files.isRegularFile(config)) {
                Files.copy(config, temp, StandardCopyOption.REPLACE_EXISTING,
                        StandardCopyOption.COPY_ATTRIBUTES);
            }
            Files.writeString(temp, content, StandardCharsets.UTF_8);
            try {
                Files.move(temp, config, StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(temp, config, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    private static void warn(Path config, String message) {
        QuillLog.warn("could not update " + config + ": " + message);
    }
}

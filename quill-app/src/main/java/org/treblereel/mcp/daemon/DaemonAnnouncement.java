package org.treblereel.mcp.daemon;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Optional;
import java.util.UUID;

/**
 * A daemon's way to be found: the loopback port it listens on and the token a client must present.
 * The port is open to every local process, so the token, readable by the owner only, is the access
 * check.
 */
public record DaemonAnnouncement(
        int port, String token, long pid, String version, String mode, String root) {

    private static final ObjectMapper JSON = new ObjectMapper();

    /** Empty for a missing, partial or meaningless file: such a daemon cannot be reached. */
    public static Optional<DaemonAnnouncement> read(Path file) {
        try {
            JsonNode node = JSON.readTree(Files.readString(file));
            int port = node.path("port").asInt();
            String token = node.path("token").asText("");
            if (port <= 0 || port > 65535 || token.isEmpty()) return Optional.empty();
            return Optional.of(
                    new DaemonAnnouncement(
                            port,
                            token,
                            node.path("pid").asLong(),
                            node.path("version").asText(""),
                            node.path("mode").asText(""),
                            node.path("root").asText("")));
        } catch (IOException | RuntimeException unreadable) {
            return Optional.empty();
        }
    }

    /**
     * Publishes only if no announcement has this name yet, so of two daemons starting together one
     * wins. The content is complete before the name exists.
     */
    public boolean publish(Path file) throws IOException {
        Files.createDirectories(file.getParent());
        Path temporary =
                file.resolveSibling("." + file.getFileName() + "." + UUID.randomUUID() + ".tmp");
        try {
            Files.createFile(
                    temporary,
                    PosixFilePermissions.asFileAttribute(
                            PosixFilePermissions.fromString("rw-------")));
            // Built by hand: a record needs no reflection metadata in the native image this way.
            Files.writeString(
                    temporary,
                    JSON.createObjectNode()
                            .put("port", port)
                            .put("token", token)
                            .put("pid", pid)
                            .put("version", version)
                            .put("mode", mode)
                            .put("root", root)
                            .toString());
            try {
                Files.createLink(file, temporary);
                return true;
            } catch (FileAlreadyExistsException taken) {
                return false;
            }
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    /** Removes the announcement only while it is still this daemon's. */
    public static void remove(Path file, String token) {
        try {
            if (read(file).map(found -> found.token().equals(token)).orElse(false))
                Files.deleteIfExists(file);
        } catch (IOException ignored) {
            // The next starter replaces an announcement nobody answers for.
        }
    }
}

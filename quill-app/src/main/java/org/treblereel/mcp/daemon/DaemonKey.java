package org.treblereel.mcp.daemon;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;

/**
 * Which daemon a {@code quill --mcp} process shares: one per mode, root and Quill build. A rebuilt
 * binary has another key, so it never talks to a daemon running older code.
 */
public record DaemonKey(String key16, Path root, String mode) {

    /**
     * Empty when the server has no single root to announce a daemon in: several {@code --project}
     * roots, or a root or executable that cannot be read.
     */
    public static Optional<DaemonKey> of(
            Path workspace, List<Path> projects, Path executable, String version) {
        boolean workspaceMode = workspace != null;
        if (!workspaceMode && projects != null && projects.size() > 1) return Optional.empty();
        Path chosen =
                workspaceMode
                        ? workspace
                        : projects == null || projects.isEmpty()
                                ? Path.of("")
                                : projects.getFirst();
        try {
            Path root = chosen.toRealPath();
            String mode = workspaceMode ? "workspace" : "project";
            String identity =
                    String.join(
                            "\0",
                            mode,
                            root.toString(),
                            String.valueOf(version),
                            String.valueOf(Files.size(executable)),
                            String.valueOf(Files.getLastModifiedTime(executable).toMillis()));
            byte[] digest =
                    MessageDigest.getInstance("SHA-256")
                            .digest(identity.getBytes(StandardCharsets.UTF_8));
            return Optional.of(
                    new DaemonKey(HexFormat.of().formatHex(digest).substring(0, 16), root, mode));
        } catch (IOException | NoSuchAlgorithmException unavailable) {
            return Optional.empty();
        }
    }

    /** Where the daemon says which port it listens on, inside the root's own {@code .quill}. */
    public Path announcement() {
        return root.resolve(".quill").resolve("daemon-" + key16 + ".json");
    }

    /** The daemon's stderr. */
    public Path log() {
        return root.resolve(".quill").resolve("daemon-" + key16 + ".log");
    }
}

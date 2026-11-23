package org.treblereel.mcp.daemon;

import java.nio.file.Path;
import java.util.List;
import org.treblereel.mcp.QuillTopCommand;

/** A stand-in for a client session's Quill: starts the daemon of a project, then lingers. */
public final class DaemonLauncherHelper {
    private DaemonLauncherHelper() {}

    public static void main(String[] args) throws Exception {
        Path root = Path.of(args[0]);
        DaemonKey key =
                DaemonKey.of(
                                null,
                                List.of(root),
                                DaemonLauncher.selfIdentity(),
                                QuillTopCommand.version())
                        .orElseThrow();
        DaemonLauncher.start(key, List.of("--project", root.toString()));
        Thread.sleep(600_000);
    }
}

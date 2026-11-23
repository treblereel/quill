package org.treblereel.mcp.daemon;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Starts the daemon as a process of its own. It runs in a new session, so ending the client that
 * needed it, or that client's whole process group, leaves it serving the other sessions.
 */
public final class DaemonLauncher {

    private DaemonLauncher() {}

    /** Spawns {@code <this Quill> --daemon <rootOptions>}; returns without waiting for it. */
    public static void start(DaemonKey key, List<String> rootOptions) throws IOException {
        List<String> command = new ArrayList<>(detach());
        command.addAll(selfCommand());
        command.add("--daemon");
        command.addAll(rootOptions);
        Files.createDirectories(key.log().getParent());
        File log = key.log().toFile();
        new ProcessBuilder(command)
                .redirectInput(ProcessBuilder.Redirect.from(new File("/dev/null")))
                .redirectOutput(ProcessBuilder.Redirect.appendTo(log))
                .redirectError(ProcessBuilder.Redirect.appendTo(log))
                .start();
    }

    /**
     * A command prefix that runs the rest in a new session. Java cannot call setsid itself; the
     * system's own tools can. Without either the daemon stays in the starter's session, which still
     * survives the starter exiting but not a signal to its whole group.
     */
    static List<String> detach() {
        for (String setsid : List.of("/usr/bin/setsid", "/bin/setsid")) {
            if (Files.isExecutable(Path.of(setsid))) return List.of(setsid);
        }
        if (Files.isExecutable(Path.of("/usr/bin/perl")))
            return List.of(
                    "/usr/bin/perl", "-MPOSIX", "-e", "POSIX::setsid(); exec { $ARGV[0] } @ARGV;");
        return List.of();
    }

    /** How this very Quill was started: the native executable, or this JVM with its classpath. */
    public static List<String> selfCommand() {
        String executable =
                ProcessHandle.current().info().command().orElseThrow(DaemonLauncher::unknownSelf);
        if (System.getProperty("org.graalvm.nativeimage.imagecode") != null)
            return List.of(executable);
        return List.of(
                executable,
                "-cp",
                System.getProperty("java.class.path"),
                "org.treblereel.mcp.QuillTopCommand");
    }

    /** The file whose size and time tell one Quill build from another. */
    public static Path selfIdentity() {
        if (System.getProperty("org.graalvm.nativeimage.imagecode") != null)
            return Path.of(
                    ProcessHandle.current()
                            .info()
                            .command()
                            .orElseThrow(DaemonLauncher::unknownSelf));
        try {
            return Path.of(
                    DaemonLauncher.class
                            .getProtectionDomain()
                            .getCodeSource()
                            .getLocation()
                            .toURI());
        } catch (java.net.URISyntaxException | RuntimeException unknown) {
            throw unknownSelf();
        }
    }

    private static IllegalStateException unknownSelf() {
        return new IllegalStateException("Cannot tell how this Quill was started");
    }
}

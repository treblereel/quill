package org.treblereel.mcp.daemon;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.treblereel.mcp.QuillTopCommand;

/** Real processes: the daemon must outlive the session that started it. */
class DaemonLauncherTest {
    @TempDir Path root;

    private static boolean eventually(Duration timeout, BooleanSupplier condition)
            throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) return true;
            Thread.sleep(200);
        }
        return condition.getAsBoolean();
    }

    @Test
    void daemonSurvivesTheGroupOfItsStarter() throws Exception {
        assumeTrue(
                Files.isExecutable(Path.of("/usr/bin/perl")), "needs perl to make a process group");
        assumeTrue(!DaemonLauncher.detach().isEmpty(), "no way to start a new session here");
        Files.createDirectories(root.resolve(".quill"));
        DaemonKey key =
                DaemonKey.of(
                                null,
                                List.of(root),
                                DaemonLauncher.selfIdentity(),
                                QuillTopCommand.version())
                        .orElseThrow();
        String java = ProcessHandle.current().info().command().orElseThrow();
        // The starter leads a process group of its own, as a client session's server may.
        ProcessBuilder builder =
                new ProcessBuilder(
                        "/usr/bin/perl",
                        "-e",
                        "setpgrp(0,0); exec { $ARGV[0] } @ARGV;",
                        java,
                        "-cp",
                        System.getProperty("java.class.path"),
                        DaemonLauncherHelper.class.getName(),
                        root.toString());
        builder.environment().put("QUILL_DAEMON_IDLE_SECONDS", "300");
        builder.redirectErrorStream(true).redirectOutput(new File(root.toFile(), "starter.log"));
        Process starter = builder.start();
        Optional<DaemonAnnouncement> daemon = Optional.empty();
        try {
            assertTrue(
                    eventually(
                            Duration.ofSeconds(120),
                            () ->
                                    DaemonAnnouncement.read(key.announcement())
                                            .map(
                                                    a ->
                                                            DaemonServer.answers(
                                                                    a, Duration.ofSeconds(2)))
                                            .orElse(false)),
                    "The daemon announces itself and answers: " + log(key));
            daemon = DaemonAnnouncement.read(key.announcement());

            new ProcessBuilder("/bin/kill", "-TERM", "-" + starter.pid()).start().waitFor();
            assertTrue(starter.waitFor(20, TimeUnit.SECONDS), "the starter's group is gone");
            Thread.sleep(1500);
            assertTrue(
                    DaemonServer.answers(daemon.get(), Duration.ofSeconds(2)),
                    "The daemon outlives its starter's process group");

            ProcessHandle.of(daemon.get().pid()).orElseThrow().destroy(); // SIGTERM
            assertTrue(
                    eventually(Duration.ofSeconds(30), () -> !Files.exists(key.announcement())),
                    "A terminated daemon withdraws its announcement");
        } finally {
            starter.destroyForcibly();
            daemon.flatMap(a -> ProcessHandle.of(a.pid()))
                    .ifPresent(ProcessHandle::destroyForcibly);
        }
        assertFalse(Files.exists(key.announcement()));
    }

    private static String log(DaemonKey key) {
        try {
            return Files.exists(key.log()) ? Files.readString(key.log()) : "(no daemon log)";
        } catch (java.io.IOException unreadable) {
            return unreadable.toString();
        }
    }
}

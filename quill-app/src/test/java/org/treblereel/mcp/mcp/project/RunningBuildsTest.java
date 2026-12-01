package org.treblereel.mcp.mcp.project;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class RunningBuildsTest {

    @TempDir Path root;

    @Test
    void onlyAMarkerOfALiveProcessThatWroteItRecentlyCounts() throws Exception {
        assertFalse(RunningBuilds.running(root));
        Path directory = Files.createDirectories(root.resolve(RunningBuilds.DIRECTORY));
        long pid = ProcessHandle.current().pid();
        Instant now = Instant.now();

        Path live = marker(directory, "live", pid, now);
        assertTrue(RunningBuilds.live(live, now));
        assertTrue(RunningBuilds.running(root));

        Instant processStart = ProcessHandle.current().info().startInstant().orElseThrow();
        assertFalse(
                RunningBuilds.live(
                        marker(directory, "reused", pid, processStart.minusSeconds(60)), now),
                "pid reused");
        assertFalse(
                RunningBuilds.live(
                        marker(
                                directory,
                                "old",
                                pid,
                                now.minus(RunningBuilds.MAX_AGE).minusSeconds(1)),
                        now));
        assertFalse(RunningBuilds.live(marker(directory, "dead", Long.MAX_VALUE, now), now));

        Path partial = Files.writeString(directory.resolve("partial"), "");
        assertTrue(RunningBuilds.live(partial, now), "a marker being written");
        Files.setLastModifiedTime(partial, FileTime.from(now.minusSeconds(60)));
        assertFalse(RunningBuilds.live(partial, now));

        Files.delete(live);
        assertFalse(RunningBuilds.running(root));
        try (var left = Files.list(directory)) {
            assertTrue(left.findAny().isEmpty(), "stale markers are removed");
        }
    }

    /**
     * A live build whose extension marks progress stops holding preparation after QUIET without a
     * step.
     */
    @Test
    void aLiveBuildWithoutProgressForTheQuietPeriodNoLongerHoldsPreparation() throws Exception {
        Path directory = Files.createDirectories(root.resolve(RunningBuilds.DIRECTORY));
        long pid = ProcessHandle.current().pid();
        Instant now = Instant.now();
        Path marker =
                Files.writeString(
                        directory.resolve("progressing"),
                        "pid=" + pid + "\nstarted=" + now + "\nprogress=mtime\n");
        assertTrue(RunningBuilds.running(root));

        Files.setLastModifiedTime(
                marker, FileTime.from(now.minus(RunningBuilds.QUIET).minusSeconds(1)));
        assertFalse(RunningBuilds.running(root), "quiet for longer than QUIET");
        assertTrue(RunningBuilds.longestRunning(root).isEmpty());
        assertTrue(Files.exists(marker), "the build is alive and may resume; its marker stays");

        Files.setLastModifiedTime(marker, FileTime.from(now));
        assertTrue(RunningBuilds.running(root), "a new step holds preparation again");
    }

    /** An extension older than progress marks keeps the age limit only. */
    @Test
    void aMarkerWithoutProgressMarksIsNotJudgedByQuiet() throws Exception {
        Path directory = Files.createDirectories(root.resolve(RunningBuilds.DIRECTORY));
        Instant now = Instant.now();
        Path marker = marker(directory, "old-extension", ProcessHandle.current().pid(), now);
        Files.setLastModifiedTime(
                marker, FileTime.from(now.minus(RunningBuilds.QUIET).minusSeconds(60)));
        assertTrue(RunningBuilds.running(root));
    }

    private static Path marker(Path directory, String name, long pid, Instant started)
            throws Exception {
        return Files.writeString(
                directory.resolve(name), "pid=" + pid + "\nstarted=" + started + "\n");
    }
}

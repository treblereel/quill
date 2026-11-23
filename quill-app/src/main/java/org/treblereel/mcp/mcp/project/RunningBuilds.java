package org.treblereel.mcp.mcp.project;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Properties;
import org.treblereel.mcp.diagnostics.QuillLog;

/**
 * Builds the Quill Maven extension marked as running in {@code .quill/builds-running}. A marker
 * counts only while its process is alive, is the process that wrote it, and is younger than any
 * plausible build; others are left from a killed build and are removed. A live build whose
 * extension marks progress (each module and mojo start touches the marker) stops holding
 * preparation once no step has started for {@link #QUIET}: a hung test or a stuck plugin must not
 * keep agents waiting. Its marker stays, so a build that resumes holds again.
 */
public final class RunningBuilds {

    /** Written by the Maven extension's BuildMarker; keep the two in step. */
    static final String DIRECTORY = ".quill/builds-running";

    static final Duration MAX_AGE = Duration.ofHours(3);

    /** No module or mojo started for this long: the build no longer holds preparation. */
    static final Duration QUIET = Duration.ofMinutes(15);

    private RunningBuilds() {}

    static boolean running(Path root) {
        Path directory = root.resolve(DIRECTORY);
        if (!Files.isDirectory(directory)) return false;
        boolean running = false;
        try (var markers = Files.list(directory)) {
            for (Path marker : markers.toList()) {
                Instant now = Instant.now();
                if (live(marker, now)) running |= !quiet(marker, now);
                else
                    try {
                        Files.deleteIfExists(marker);
                    } catch (IOException ignored) {
                    }
            }
        } catch (IOException | RuntimeException unreadable) {
            QuillLog.swallowed(unreadable);
            return false;
        }
        return running;
    }

    /** A live marked build: the process that runs it and when it started. */
    public record Build(long pid, Instant started) {}

    /** The longest-running live marked build in {@code root}, if any. */
    public static java.util.Optional<Build> longestRunning(Path root) {
        Path directory = root.resolve(DIRECTORY);
        if (!Files.isDirectory(directory)) return java.util.Optional.empty();
        Instant now = Instant.now();
        try (var markers = Files.list(directory)) {
            return markers.filter(marker -> live(marker, now) && !quiet(marker, now))
                    .map(RunningBuilds::read)
                    .filter(java.util.Objects::nonNull)
                    .min(java.util.Comparator.comparing(Build::started));
        } catch (IOException | RuntimeException unreadable) {
            QuillLog.swallowed(unreadable);
            return java.util.Optional.empty();
        }
    }

    private static Build read(Path marker) {
        Properties properties = new Properties();
        try (var input = Files.newBufferedReader(marker)) {
            properties.load(input);
            return new Build(
                    Long.parseLong(properties.getProperty("pid", "")),
                    Instant.parse(properties.getProperty("started", "")));
        } catch (IOException | RuntimeException unreadable) {
            return null;
        }
    }

    /** Whether a marker that records progress has had no step for {@link #QUIET}. */
    static boolean quiet(Path marker, Instant now) {
        Properties properties = new Properties();
        try (var input = Files.newBufferedReader(marker)) {
            properties.load(input);
            return "mtime".equals(properties.getProperty("progress"))
                    && Files.getLastModifiedTime(marker).toInstant().plus(QUIET).isBefore(now);
        } catch (IOException | RuntimeException unreadable) {
            return false;
        }
    }

    static boolean live(Path marker, Instant now) {
        Properties properties = new Properties();
        try (var input = Files.newBufferedReader(marker)) {
            properties.load(input);
            long pid = Long.parseLong(properties.getProperty("pid", ""));
            Instant started = Instant.parse(properties.getProperty("started", ""));
            if (started.plus(MAX_AGE).isBefore(now)) return false;
            var process = ProcessHandle.of(pid).filter(ProcessHandle::isAlive).orElse(null);
            if (process == null) return false;
            // A reused pid belongs to a process that started after the marker was written.
            return process.info().startInstant().map(start -> !start.isAfter(started)).orElse(true);
        } catch (IOException | RuntimeException unreadable) {
            QuillLog.swallowed(unreadable);
            // A marker still being written reads as incomplete; give it a moment before judging it
            // stale.
            try {
                return Files.getLastModifiedTime(marker).toInstant().plusSeconds(10).isAfter(now);
            } catch (IOException gone) {
                return false;
            }
        }
    }
}

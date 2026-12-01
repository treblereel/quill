package org.treblereel.mcp.mcp.support;

import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import org.treblereel.mcp.mcp.project.ProjectRegistry;
import org.treblereel.mcp.mcp.project.RunningBuilds;

/**
 * Makes a {@code wait_for_refresh} directive actionable: what the refresh waits for, how long it
 * has run and when to retry. caseflows (2026-11-21): the bare directive came while a Maven build
 * held the refresh back, and the agent never called again.
 */
public final class RefreshWait {
    /** Builds take minutes; polling every second would only repeat the same answer. */
    static final long BUILD_RETRY_MS = 10_000;

    /** No readiness detail, e.g. a follower answering from the previous generation. */
    static final long DEFAULT_RETRY_MS = 5_000;

    private RefreshWait() {}

    public static void describe(ObjectNode answer, List<ProjectRegistry.ProjectIssue> issues) {
        if (!(answer.path("directive").path("primary_action") instanceof ObjectNode action)
                || !action.path("action").asText().equals("wait_for_refresh")) return;
        ProjectRegistry.ProjectIssue pending =
                issues.stream()
                        .filter(
                                issue ->
                                        issue.reason() != null
                                                && issue.reason().action.equals("wait"))
                        .findFirst()
                        .orElse(null);
        if (pending == null) {
            action.put("retry_after_ms", DEFAULT_RETRY_MS);
            action.put(
                    "description",
                    "The answer uses the previous index generation while the index refreshes; "
                            + "retry the same query in "
                            + seconds(DEFAULT_RETRY_MS)
                            + ".");
            return;
        }
        String waitingFor = pending.reason().name().toLowerCase(Locale.ROOT);
        action.put("waiting_for", waitingFor);
        if (pending.stage() != null) action.put("stage", pending.stage());
        if (pending.elapsedMs() != null && pending.elapsedMs() > 0)
            action.put("elapsed_ms", pending.elapsedMs());
        if (pending.reason() == ProjectRegistry.ReadinessReason.BUILD_RUNNING) {
            action.put("retry_after_ms", BUILD_RETRY_MS);
            var build =
                    pending.projectRoot() == null
                            ? null
                            : RunningBuilds.longestRunning(pending.projectRoot()).orElse(null);
            String running = "";
            if (build != null) {
                long runningFor = Duration.between(build.started(), Instant.now()).toMillis();
                action.putObject("build").put("pid", build.pid()).put("running_for_ms", runningFor);
                running = " (pid " + build.pid() + ", running for " + seconds(runningFor) + ")";
            }
            action.put(
                    "description",
                    "A build is running in this project"
                            + running
                            + "; the index refreshes when it ends. Wait for it to finish, then retry the same query; "
                            + "do not start another build.");
            return;
        }
        long retry = pending.retryAfterMs() == null ? DEFAULT_RETRY_MS : pending.retryAfterMs();
        action.put("retry_after_ms", retry);
        action.put(
                "description",
                "The index is refreshing ("
                        + (pending.stage() == null ? waitingFor : pending.stage())
                        + "); retry the same query in "
                        + seconds(retry)
                        + ".");
    }

    private static String seconds(long millis) {
        return Math.max(1, Math.round(millis / 1000.0)) + " s";
    }
}

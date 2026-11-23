package org.treblereel.mcp.mcp.project;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.treblereel.mcp.mcp.support.RefreshWait;

/**
 * caseflows (2026-11-21): change_session answered wait_for_refresh with only "retry after
 * background refresh"; the refresh was waiting for a running Maven build, and the agent never
 * called again. The directive now says what it waits for and when to retry.
 */
class RefreshWaitTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    @TempDir Path root;

    private static ObjectNode answer(String action) {
        ObjectNode answer = JSON.createObjectNode();
        answer.putObject("directive")
                .putObject("primary_action")
                .put("action", action)
                .put("reason", "INDEX_REFRESH_PENDING");
        return answer;
    }

    private ProjectRegistry.ProjectIssue pending(
            ProjectRegistry.ReadinessReason reason, String stage, long elapsedMs) {
        return new ProjectRegistry.ProjectIssue(
                        "app", root, "refresh_pending", null, "Input preparation", "Retry", false)
                .readiness(reason, stage, elapsedMs, 1000L, true);
    }

    @Test
    void aRunningBuildIsNamedWithItsAgeAndALongerRetry() throws Exception {
        Path markers = Files.createDirectories(root.resolve(RunningBuilds.DIRECTORY));
        // Not before this JVM started (a marker older than its process reads as a reused pid), yet
        // a second old: a fork that started under a second ago has to wait for it.
        Instant started = ProcessHandle.current().info().startInstant().orElseThrow();
        long young = Duration.between(started, Instant.now()).toMillis();
        if (young < 1_000) Thread.sleep(1_000 - young);
        Files.writeString(
                markers.resolve("build-1.properties"),
                "pid=" + ProcessHandle.current().pid() + "\nstarted=" + started + "\n");
        ObjectNode answer = answer("wait_for_refresh");

        RefreshWait.describe(
                answer,
                List.of(
                        pending(
                                ProjectRegistry.ReadinessReason.BUILD_RUNNING,
                                "build_running",
                                0)));

        var action = answer.path("directive").path("primary_action");
        assertEquals("build_running", action.path("waiting_for").asText(), action.toString());
        assertEquals(10_000, action.path("retry_after_ms").asLong(), action.toString());
        assertEquals(ProcessHandle.current().pid(), action.path("build").path("pid").asLong());
        assertTrue(
                action.path("build").path("running_for_ms").asLong() >= 1_000, action.toString());
        assertTrue(
                action.path("description").asText().contains("do not start another build"),
                action.toString());
    }

    @Test
    void aRunningPreparationGivesItsStageAndElapsedTime() {
        ObjectNode answer = answer("wait_for_refresh");
        RefreshWait.describe(
                answer,
                List.of(
                        pending(
                                ProjectRegistry.ReadinessReason.INPUT_PREPARATION_RUNNING,
                                "capturing_input_evidence",
                                2_500)));
        var action = answer.path("directive").path("primary_action");
        assertEquals(
                "input_preparation_running",
                action.path("waiting_for").asText(),
                action.toString());
        assertEquals("capturing_input_evidence", action.path("stage").asText());
        assertEquals(2_500, action.path("elapsed_ms").asLong());
        assertEquals(1_000, action.path("retry_after_ms").asLong());
        assertFalse(action.has("build"));
    }

    @Test
    void otherActionsAreLeftAlone() {
        ObjectNode answer = answer("quick_compile");
        String before = answer.toString();
        RefreshWait.describe(
                answer,
                List.of(
                        pending(
                                ProjectRegistry.ReadinessReason.BUILD_RUNNING,
                                "build_running",
                                0)));
        assertEquals(before, answer.toString());
    }

    @Test
    void withoutAPendingIssueTheDirectiveStillGetsARetryTime() {
        // A follower answering from the previous generation may carry no readiness issue.
        ObjectNode answer = answer("wait_for_refresh");
        RefreshWait.describe(answer, List.of());
        assertEquals(
                5_000,
                answer.path("directive").path("primary_action").path("retry_after_ms").asLong(),
                answer.toString());
    }
}

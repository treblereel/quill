package org.treblereel.mcp.workspace;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Idle cost (2026-11-21): every workspace server rediscovered all repositories once a second, about
 * 58 ms of CPU each time for 41 repositories, half of an idle server's CPU. Unchanged discoveries
 * now back off.
 */
class WorkspaceProjectScopeTest {
    @TempDir Path root;

    @Test
    void anUnchangedWorkspaceIsRediscoveredLessOftenAndAChangeResetsThePace() throws Exception {
        WorkspaceManifestStore.initialize(root, 1);
        AtomicLong clock = new AtomicLong();
        AtomicInteger discoveries = new AtomicInteger();
        AtomicReference<String> fingerprint = new AtomicReference<>("a");
        var scope =
                new WorkspaceProjectScope(
                        root,
                        clock::get,
                        manifest -> {
                            discoveries.incrementAndGet();
                            return new WorkspaceDiscovery.Result(
                                    List.of(), fingerprint.get(), List.of());
                        });
        assertEquals(1, discoveries.get(), "The constructor discovers once");

        // Unchanged: 1 s, then 2, 4, 8, and at most 15 s between discoveries.
        long[] expectedAt = {1, 3, 7, 15, 30, 45};
        int expected = 1;
        for (long second = 1; second <= 45; second++) {
            clock.set(Duration.ofSeconds(second).toNanos());
            scope.snapshot();
            for (long at : expectedAt) if (at == second) expected++;
            assertEquals(expected, discoveries.get(), "at " + second + " s");
        }

        // A change is seen at the next discovery, and the pace returns to one second.
        fingerprint.set("b");
        clock.set(Duration.ofSeconds(60).toNanos());
        scope.snapshot();
        assertEquals(expected + 1, discoveries.get());
        clock.set(Duration.ofSeconds(61).toNanos());
        scope.snapshot();
        assertEquals(expected + 2, discoveries.get(), "one second after a change");
    }

    @Test
    void anExplicitRefreshAlwaysDiscovers() throws Exception {
        WorkspaceManifestStore.initialize(root, 1);
        AtomicInteger discoveries = new AtomicInteger();
        var scope =
                new WorkspaceProjectScope(
                        root,
                        () -> 0L,
                        manifest -> {
                            discoveries.incrementAndGet();
                            return new WorkspaceDiscovery.Result(List.of(), "same", List.of());
                        });
        scope.refresh();
        scope.refresh();
        assertEquals(3, discoveries.get());
    }

    @Test
    void theLastDiscoveryIsKeptWithoutWalkingAgain() throws Exception {
        WorkspaceManifestStore.initialize(root, 1);
        AtomicInteger discoveries = new AtomicInteger();
        var found = new WorkspaceDiscovery.Result(List.of(), "same", List.of());
        var scope =
                new WorkspaceProjectScope(
                        root,
                        () -> 0L,
                        manifest -> {
                            discoveries.incrementAndGet();
                            return found;
                        });

        assertEquals(found, scope.discovery());
        assertEquals(1, discoveries.get());
    }
}

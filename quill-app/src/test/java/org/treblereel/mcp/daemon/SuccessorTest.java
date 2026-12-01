package org.treblereel.mcp.daemon;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SuccessorTest {

    @TempDir Path root;

    @Test
    void aSessionMovesOnlyToABuildThatReplacedTheRunningOne() throws Exception {
        Path binary = Files.writeString(root.resolve("quill"), "old build");
        DaemonKey running = DaemonKey.of(null, List.of(root), binary, "test").orElseThrow();
        var launches = new AtomicInteger();
        var successor =
                Successor.of(
                        running,
                        () -> DaemonKey.of(null, List.of(root), binary, "test"),
                        () -> {
                            launches.incrementAndGet();
                            return List.of("cat");
                        });

        assertNull(successor.get(), "The running build is still the installed one");
        assertEquals(0, launches.get());

        Files.writeString(binary, "new build");
        Files.setLastModifiedTime(binary, FileTime.fromMillis(System.currentTimeMillis() + 5_000));
        DaemonProxy.StandaloneSession next = successor.get();
        assertNotNull(next);
        next.toServer().write("{\"id\":1}\n".getBytes(StandardCharsets.UTF_8));
        next.toServer().flush();
        var reply =
                new BufferedReader(
                        new InputStreamReader(next.fromServer(), StandardCharsets.UTF_8));
        assertEquals("{\"id\":1}", reply.readLine());
        next.toServer().close();
        assertNull(reply.readLine(), "The new build ends with the session");
    }

    @Test
    void noSuccessorWhenTheInstalledBuildCannotBeRead() {
        DaemonKey running = new DaemonKey("0123456789abcdef", root, "project");
        var successor = Successor.of(running, java.util.Optional::empty, () -> List.of("cat"));
        assertNull(successor.get());
    }
}

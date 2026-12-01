package org.treblereel.mcp.maven;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class QuillBuildEventSpyTest {

    @TempDir
    Path tempDir;

    @Test
    void marksTheRunningSessionUntilItsResultIsWritten() throws Exception {
        var spy = new QuillBuildEventSpy();
        var untracked = session(false);
        spy.onEvent(event(org.apache.maven.execution.ExecutionEvent.Type.SessionStarted, untracked));
        assertTrue(Files.notExists(tempDir.resolve(BuildMarker.DIRECTORY)), "no marker outside a Quill project");

        Files.createDirectories(tempDir.resolve(".quill"));
        var internal = session(true);
        spy.onEvent(event(org.apache.maven.execution.ExecutionEvent.Type.SessionStarted, internal));
        assertTrue(Files.notExists(tempDir.resolve(BuildMarker.DIRECTORY)), "no marker for Quill's own Maven runs");

        var session = session(false);
        spy.onEvent(event(org.apache.maven.execution.ExecutionEvent.Type.SessionStarted, session));
        try (var markers = Files.list(tempDir.resolve(BuildMarker.DIRECTORY))) {
            String marker = Files.readString(markers.findFirst().orElseThrow());
            assertTrue(marker.contains("pid=" + ProcessHandle.current().pid()), marker);
        }
        spy.onEvent(event(org.apache.maven.execution.ExecutionEvent.Type.SessionEnded, session));
        try (var markers = Files.list(tempDir.resolve(BuildMarker.DIRECTORY));
             var events = Files.list(tempDir.resolve(".quill/build-events"))) {
            assertTrue(markers.findAny().isEmpty());
            assertEquals(1, events.count());
        }
    }

    /** Quill stops holding its preparation for a build that has gone quiet; each step says it has not. */
    @Test
    void everyModuleAndMojoStartMarksProgress() throws Exception {
        Files.createDirectories(tempDir.resolve(".quill"));
        var spy = new QuillBuildEventSpy();
        var session = session(false);
        spy.onEvent(event(org.apache.maven.execution.ExecutionEvent.Type.SessionStarted, session));
        Path marker;
        try (var markers = Files.list(tempDir.resolve(BuildMarker.DIRECTORY))) {
            marker = markers.findFirst().orElseThrow();
        }
        assertTrue(Files.readString(marker).contains("progress=mtime"), Files.readString(marker));
        var old = java.nio.file.attribute.FileTime.from(java.time.Instant.now().minusSeconds(3600));
        for (var type : java.util.List.of(org.apache.maven.execution.ExecutionEvent.Type.ProjectStarted,
                org.apache.maven.execution.ExecutionEvent.Type.MojoStarted)) {
            Files.setLastModifiedTime(marker, old);
            spy.onEvent(event(type, session));
            assertTrue(Files.getLastModifiedTime(marker).compareTo(old) > 0, type + " did not mark progress");
        }
        spy.onEvent(event(org.apache.maven.execution.ExecutionEvent.Type.SessionEnded, session));
    }

    /** mvn -Dquill.skip=true: the extension is loaded and does nothing at all. */
    @Test
    void quillSkipLeavesNoTraceOfTheBuild() throws Exception {
        Files.createDirectories(tempDir.resolve(".quill"));
        var spy = new QuillBuildEventSpy();
        var session = session(false);
        session.getUserProperties().setProperty("quill.skip", "true");
        spy.onEvent(event(org.apache.maven.execution.ExecutionEvent.Type.SessionStarted, session));
        spy.onEvent(event(org.apache.maven.execution.ExecutionEvent.Type.ProjectStarted, session));
        spy.onEvent(event(org.apache.maven.execution.ExecutionEvent.Type.SessionEnded, session));
        try (var files = Files.list(tempDir.resolve(".quill"))) {
            assertEquals(java.util.List.of(), files.toList());
        }
    }

    private org.apache.maven.execution.MavenSession session(boolean internal) {
        var model = new org.apache.maven.model.Model();
        model.setGroupId("t"); model.setArtifactId("app"); model.setVersion("1");
        var project = new org.apache.maven.project.MavenProject(model);
        project.setFile(tempDir.resolve("pom.xml").toFile());
        var request = new org.apache.maven.execution.DefaultMavenExecutionRequest();
        request.setMultiModuleProjectDirectory(tempDir.toFile());
        if (internal) { var properties = new Properties(); properties.setProperty("quill.internal", "true"); request.setUserProperties(properties); }
        return new org.apache.maven.execution.MavenSession(null, request,
                new org.apache.maven.execution.DefaultMavenExecutionResult(), project);
    }

    private static org.apache.maven.execution.ExecutionEvent event(org.apache.maven.execution.ExecutionEvent.Type type,
            org.apache.maven.execution.MavenSession session) {
        return new org.apache.maven.execution.ExecutionEvent() {
            public Type getType() { return type; }
            public org.apache.maven.execution.MavenSession getSession() { return session; }
            public org.apache.maven.project.MavenProject getProject() { return session.getCurrentProject(); }
            public org.apache.maven.plugin.MojoExecution getMojoExecution() { return null; }
            public Exception getException() { return null; }
        };
    }

    @Test
    void writesCompleteBuildEventAtomically() throws Exception {
        QuillBuildEventSpy.writeEvent(tempDir);

        Path directory = tempDir.resolve(".quill/build-events");
        try (var files = Files.list(directory)) {
            var events = files.toList();
            assertEquals(1, events.size());
            assertTrue(events.get(0).getFileName().toString().startsWith("maven-"));
            String json = Files.readString(events.get(0));
            assertTrue(json.contains("\"version\":3"));
            assertTrue(json.contains("\"buildTool\":\"maven\""));
            assertTrue(json.contains("\"successful\":true"));
            assertTrue(json.matches("(?s).*\"finishedAt\":[1-9][0-9]*.*"));
            assertTrue(json.contains("\"failureMessagesBase64\":[]"));
            assertTrue(json.contains("\"diagnosticsBase64\":[]"));
        }
    }

    @Test
    void writesFailedBuildMessagesWithoutJsonEscapingRisk() throws Exception {
        QuillBuildEventSpy.writeEvent(tempDir, false,
                java.util.List.of("Compilation failed:\nSample.java:[7,3] bad \"token\""));

        Path event;
        try (var files = Files.list(tempDir.resolve(".quill/build-events"))) {
            event = files.findFirst().orElseThrow();
        }
        String json = Files.readString(event);
        assertTrue(json.contains("\"successful\":false"));
        assertTrue(json.contains("\"failureMessagesBase64\":[\""));
        assertTrue(json.contains("\"diagnosticsBase64\":[\""));
        assertTrue(!json.contains("bad \"token\""));
    }

    @Test
    void extractsLocatedCompilerDiagnosticsFromExceptionMessages() {
        var diagnostics = QuillBuildEventSpy.compilerDiagnostics(java.util.List.of("""
                Compilation failed
                /workspace/src/main/java/acme/Broken.java:[7,3] cannot find symbol
                lifecycle execution failed
                """));

        assertEquals(1, diagnostics.size());
        assertTrue(diagnostics.get(0).contains("Broken.java:[7,3]"));
    }

    /** V22 CQ-049: a failed test run reported 102 "problems", each a JUnit stack frame. */
    @Test
    void stackFramesOfAFailedTestRunAreNotCompilerDiagnostics() {
        var diagnostics = QuillBuildEventSpy.compilerDiagnostics(java.util.List.of("""
                There are test failures.
                org.junit.platform.commons.PreconditionViolationException: Could not load class with name: acme.MissingTest
                \tat org.junit.platform.engine.discovery.ClassSelector.lambda$getJavaClass$0(ClassSelector.java:100)
                \tat org.junit.platform.commons.function.Try$Failure.getOrThrow(Try.java:379)
                at acme.Foo.bar(Foo.kt:12)
                \t... 12 more
                /workspace/src/test/java/acme/BrokenTest.java:[3,1] class, interface, enum, or record expected
                """));

        assertEquals(java.util.List.of("/workspace/src/test/java/acme/BrokenTest.java:[3,1] class, interface, enum, or record expected"),
                diagnostics);
    }

    @Test
    void recognizesInternalQuillMavenInvocation() {
        Properties properties = new Properties();
        properties.setProperty("quill.internal", "true");

        assertTrue(QuillBuildEventSpy.isInternal(properties));
    }

    @Test
    void keepsEventsAtReactorRootWhenProjectListStartsAtModule() {
        Path reactor = tempDir.resolve("reactor");
        Path selectedModule = reactor.resolve("module");

        assertEquals(reactor, QuillBuildEventSpy.eventRoot(reactor, selectedModule));
        assertEquals(selectedModule, QuillBuildEventSpy.eventRoot(null, selectedModule));
    }

    /**
     * caseflows (2026-11-27): an agent built in a worktree under the project
     * (.claude/worktrees/x). The worktree has no .mvn, Maven found the project's above it, and the
     * build was recorded as the main checkout's: Quill refreshed its index for 120 s from classes
     * that build never touched. A build belongs to the checkout that holds the built project.
     */
    @Test
    void aBuildInANestedCheckoutIsNotTheOuterCheckouts() throws Exception {
        Path reactor = Files.createDirectories(tempDir.resolve("reactor"));
        Path worktree = Files.createDirectories(reactor.resolve(".claude/worktrees/task"));
        Files.writeString(
                worktree.resolve(".git"), "gitdir: " + reactor + "/.git/worktrees/task\n");
        Path worktreeModule = Files.createDirectories(worktree.resolve("module"));

        // Quill is not set up in the worktree: the build is nobody's.
        assertNull(QuillBuildEventSpy.eventRoot(reactor, worktree));
        assertNull(QuillBuildEventSpy.eventRoot(reactor, worktreeModule));

        // Set up there, the build is the worktree's own.
        Files.createDirectories(worktree.resolve(".quill"));
        assertEquals(worktree, QuillBuildEventSpy.eventRoot(reactor, worktreeModule));

        // A separate clone under the project is another checkout too.
        Path clone = Files.createDirectories(reactor.resolve("tmp/clone"));
        Files.createDirectories(clone.resolve(".git"));
        assertNull(QuillBuildEventSpy.eventRoot(reactor, clone));

        // A Git submodule is part of the checkout that contains it.
        Path submodule = Files.createDirectories(reactor.resolve("vendor/lib"));
        Files.writeString(submodule.resolve(".git"), "gitdir: ../../.git/modules/vendor/lib\n");
        assertEquals(reactor, QuillBuildEventSpy.eventRoot(reactor, submodule));
    }

    @Test
    void boundsPendingEventQueue() throws Exception {
        for (int index = 0; index < 24; index++) {
            QuillBuildEventSpy.writeEvent(tempDir);
        }

        try (var files = Files.list(tempDir.resolve(".quill/build-events"))) {
            assertEquals(16, files.filter(Files::isRegularFile).count());
        }
    }

    @Test
    void writesSeparateRuntimeAndTestClasspathSnapshots() throws Exception {
        Path runtimeJar = tempDir.resolve("repo/runtime.jar");
        Path testJar = tempDir.resolve("repo/test.jar");
        Files.createDirectories(runtimeJar.getParent());
        Files.write(runtimeJar, new byte[] {1});
        Files.write(testJar, new byte[] {1});
        Path target = tempDir.resolve("module/target");

        QuillBuildEventSpy.writeClasspath(target.resolve("quill-classpath.txt"),
                java.util.List.of(tempDir.resolve("module/target/classes").toString(),
                        runtimeJar.toString()));
        QuillBuildEventSpy.writeClasspath(target.resolve("quill-test-classpath.txt"),
                java.util.List.of(runtimeJar.toString(), testJar.toString()));

        assertEquals(runtimeJar.toAbsolutePath().toString(),
                Files.readString(target.resolve("quill-classpath.txt")));
        assertEquals(runtimeJar.toAbsolutePath() + java.io.File.pathSeparator
                        + testJar.toAbsolutePath(),
                Files.readString(target.resolve("quill-test-classpath.txt")));
    }
}

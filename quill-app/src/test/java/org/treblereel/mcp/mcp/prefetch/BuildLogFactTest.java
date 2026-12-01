package org.treblereel.mcp.mcp.prefetch;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Real use (casehub, 2026-11-17..26): about 20 prompts were a failed Maven log, such as "[21/46]
 * maven-neocortex FAILED: …/build-reports/…/21-maven-neocortex.log", and the agent read each log
 * through tail and grep. A prompt naming a Maven log under the project gets what failed: the goal
 * and project, the first located problems, the failed tests, and the resume argument.
 */
class BuildLogFactTest {
    @TempDir Path root;

    private Path log(String name, String... lines) throws Exception {
        Path file = Files.createDirectories(root.resolve("build-reports/run")).resolve(name);
        Files.write(file, List.of(lines));
        return file;
    }

    @Test
    void aCompilationFailureNamesTheGoalProjectAndFirstProblems() throws Exception {
        String source =
                root.resolve("platform/agent/src/main/java/a/AgentHttpService.java").toString();
        log(
                "16-maven-platform.log",
                "[INFO] Scanning for projects...",
                "[ERROR] COMPILATION ERROR : ",
                "[ERROR] "
                        + source
                        + ":[161,16] no suitable constructor found for AgentSessionConfig(java.lang.String,",
                "[INFO] CaseHub Platform :: API ................ SUCCESS [  1.0 s]",
                "[INFO] CaseHub Platform :: Agent HTTP Core ................ FAILURE [  0.055 s]",
                "[INFO] CaseHub Platform :: Agent App ................ SKIPPED",
                "[INFO] CaseHub Platform :: Agent Cli ................ SKIPPED",
                "[INFO] BUILD FAILURE",
                "[ERROR] Failed to execute goal org.apache.maven.plugins:maven-compiler-plugin:3.15.0:compile (default-compile) on project casehub-platform-agent-http-core: Compilation failure",
                "[ERROR] "
                        + source
                        + ":[161,16] no suitable constructor found for AgentSessionConfig(java.lang.String,",
                "[ERROR]       (actual and formal argument lists differ in length)",
                "[ERROR]   mvn <args> -rf :casehub-platform-agent-http-core");

        List<ObjectNode> facts =
                BuildLogFact.facts(
                        root,
                        "[16/46] maven-platform   FAILED: "
                                + root
                                + "/build-reports/run/16-maven-platform.log");

        assertEquals(1, facts.size());
        ObjectNode fact = facts.getFirst();
        assertEquals("build_log", fact.path("kind").asText());
        assertEquals("build-reports/run/16-maven-platform.log", fact.path("file").asText());
        assertEquals("BUILD FAILURE", fact.path("result").asText());
        assertEquals("compilation", fact.path("category").asText());
        assertEquals("casehub-platform-agent-http-core", fact.at("/failure/project").asText());
        assertEquals(
                "org.apache.maven.plugins:maven-compiler-plugin:3.15.0:compile",
                fact.at("/failure/goal").asText());
        assertEquals(1, fact.path("problems").size(), fact.toString());
        assertEquals(
                "platform/agent/src/main/java/a/AgentHttpService.java",
                fact.at("/problems/0/file").asText());
        assertEquals(161, fact.at("/problems/0/line").asInt());
        assertEquals("CaseHub Platform :: Agent HTTP Core", fact.path("failed_module").asText());
        assertEquals(2, fact.path("skipped_modules").asInt());
        assertEquals("-rf :casehub-platform-agent-http-core", fact.path("resume").asText());
    }

    @Test
    void aTestFailureNamesTheFailedTestsOnce() throws Exception {
        log(
                "42-maven-aml.log",
                "[INFO] Scanning for projects...",
                "[ERROR] Tests run: 2, Failures: 0, Errors: 2, Skipped: 0, Time elapsed: 10.41 s <<< FAILURE! -- in io.x.TrustTest",
                "[ERROR] io.x.TrustTest.writes -- Time elapsed: 5.158 s <<< ERROR!",
                "[ERROR] Errors: ",
                "[ERROR]   TrustTest.writes:123 » Timeout after 5s",
                "[ERROR]   TrustTest.reads:88 » Timeout after 5s",
                "[ERROR]   TrustTest.writes:123 » Timeout after 5s",
                "[INFO] ",
                "[INFO] BUILD FAILURE",
                "[ERROR] Failed to execute goal org.apache.maven.plugins:maven-surefire-plugin:3.5.2:test (default-test) on project aml: There are test failures.");

        ObjectNode fact =
                BuildLogFact.facts(root, "build-reports/run/42-maven-aml.log failed").getFirst();

        assertEquals("test_failure", fact.path("category").asText());
        assertEquals(
                "[\"TrustTest.writes:123 » Timeout after 5s\",\"TrustTest.reads:88 » Timeout after 5s\"]",
                fact.path("failed_tests").toString());
    }

    @Test
    void aDependencyFailureIsTold() throws Exception {
        log(
                "10-maven-reactor.log",
                "[INFO] Scanning for projects...",
                "[INFO] BUILD FAILURE",
                "[ERROR] Failed to execute goal on project casehub-engine-runtime-core: Could not resolve dependencies for project io.casehub:casehub-engine-runtime-core:jar:0.2-SNAPSHOT");

        ObjectNode fact =
                BuildLogFact.facts(root, "see build-reports/run/10-maven-reactor.log").getFirst();

        assertEquals("dependency_resolution", fact.path("category").asText());
        assertEquals("casehub-engine-runtime-core", fact.at("/failure/project").asText());
        assertFalse(fact.at("/failure").has("goal"));
    }

    /** A log outside the project, or no Maven log at all, gives nothing. */
    @Test
    void onlyMavenLogsUnderTheRootAreRead() throws Exception {
        Path outside = Files.createTempFile("outside", ".log");
        Files.writeString(outside, "[INFO] BUILD FAILURE\n");
        log("notes.log", "just a note");

        assertTrue(BuildLogFact.facts(root, "look at " + outside).isEmpty());
        assertTrue(BuildLogFact.facts(root, "look at build-reports/run/notes.log").isEmpty());
        assertTrue(BuildLogFact.facts(root, "look at build-reports/run/missing.log").isEmpty());
        Files.delete(outside);
    }

    /**
     * casehub (2026-11): for a Quarkus build or a failed command the goal line says only "Build
     * failed due to errors"; the cause is the next error line.
     */
    @Test
    void theFirstErrorAfterTheGoalLineIsItsDetail() throws Exception {
        log(
                "41-maven-scaffold.log",
                "[INFO] Scanning for projects...",
                "[INFO] BUILD FAILURE",
                "[ERROR] Failed to execute goal io.quarkus:quarkus-maven-plugin:3.30.1:build (default) on project scaffold-backend: Failed to build quarkus application: io.quarkus.builder.BuildException: Build failure: Build failed due to errors",
                "[ERROR] \t[error]: Build step io.quarkus.arc.deployment.ArcProcessor#validate threw an exception: jakarta.enterprise.inject.spi.DeploymentException: Unsatisfied dependency for type X",
                "[ERROR] -> [Help 1]");

        ObjectNode fact =
                BuildLogFact.facts(root, "build-reports/run/41-maven-scaffold.log").getFirst();

        assertTrue(
                fact.at("/failure/detail")
                        .asText()
                        .startsWith(
                                "[error]: Build step io.quarkus.arc.deployment.ArcProcessor#validate"),
                fact.toString());
    }

    @Test
    void aGradleCompilationFailureNamesTheTaskAndProblems() throws Exception {
        String source = root.resolve("app/src/main/java/a/Service.java").toString();
        String kotlin = root.resolve("lib/src/main/kotlin/b/Util.kt").toString();
        log(
                "gradle-build.log",
                "> Task :lib:compileKotlin FAILED",
                "e: file://" + kotlin + ":7:3 Unresolved reference: helper",
                "> Task :app:compileJava FAILED",
                source + ":12: error: cannot find symbol",
                "        helper();",
                "",
                "FAILURE: Build failed with an exception.",
                "",
                "* What went wrong:",
                "Execution failed for task ':app:compileJava'.",
                "> Compilation failed; see the compiler error output for details.",
                "",
                "BUILD FAILED in 3s");

        ObjectNode fact = BuildLogFact.facts(root, "build-reports/run/gradle-build.log").getFirst();

        assertEquals("BUILD FAILED", fact.path("result").asText(), fact.toString());
        assertEquals("compilation", fact.path("category").asText());
        assertEquals(":app:compileJava", fact.at("/failure/task").asText());
        assertEquals(":app", fact.at("/failure/project").asText());
        assertEquals(
                "Compilation failed; see the compiler error output for details.",
                fact.at("/failure/reason").asText());
        assertEquals(2, fact.path("problems").size(), fact.toString());
        assertEquals("lib/src/main/kotlin/b/Util.kt", fact.at("/problems/0/file").asText());
        assertEquals("app/src/main/java/a/Service.java", fact.at("/problems/1/file").asText());
        assertEquals(12, fact.at("/problems/1/line").asInt());
        assertEquals("cannot find symbol", fact.at("/problems/1/message").asText());
        assertEquals(
                "[\":lib:compileKotlin\",\":app:compileJava\"]",
                fact.path("failed_tasks").toString());
    }

    @Test
    void aGradleTestFailureNamesTheFailedTests() throws Exception {
        log(
                "gradle-test.log",
                "> Task :core:test",
                "",
                "io.x.TrustTest > writes() FAILED",
                "    java.lang.AssertionError at TrustTest.java:23",
                "io.x.TrustTest > reads() FAILED",
                "    java.lang.AssertionError at TrustTest.java:31",
                "",
                "2 tests completed, 2 failed",
                "> Task :core:test FAILED",
                "FAILURE: Build failed with an exception.",
                "* What went wrong:",
                "Execution failed for task ':core:test'.",
                "> There were failing tests. See the report at: file:///tmp/index.html",
                "BUILD FAILED in 9s");

        ObjectNode fact = BuildLogFact.facts(root, "build-reports/run/gradle-test.log").getFirst();

        assertEquals("test_failure", fact.path("category").asText(), fact.toString());
        assertEquals(
                "[\"io.x.TrustTest > writes()\",\"io.x.TrustTest > reads()\"]",
                fact.path("failed_tests").toString());
    }

    @Test
    void aGradleDependencyFailureIsTold() throws Exception {
        log(
                "gradle-deps.log",
                "> Task :app:compileJava FAILED",
                "FAILURE: Build failed with an exception.",
                "* What went wrong:",
                "Execution failed for task ':app:compileJava'.",
                "> Could not resolve all files for configuration ':app:compileClasspath'.",
                "   > Could not find io.x:missing:1.0.",
                "BUILD FAILED in 2s");

        ObjectNode fact = BuildLogFact.facts(root, "build-reports/run/gradle-deps.log").getFirst();

        assertEquals("dependency_resolution", fact.path("category").asText(), fact.toString());
    }
}

package org.treblereel.mcp.index;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BuildIntegrationInstallerTest {

    @TempDir Path tempDir;

    @Test
    void mavenExtensionVersionRemainsIndependentFromQuillReleaseVersion() {
        assertEquals("0.1.6-SNAPSHOT", BuildIntegrationInstaller.mavenExtensionVersion());
    }

    /**
     * Real use (caseflows, 2026-11): a standalone consumer project under tests/consumers had no
     * .mvn of its own, so Maven used the reactor root's and Quill's extension already ran in its
     * builds; initializing it still wrote tests/consumers/x/.mvn/extensions.xml, and its builds
     * with an isolated local repository then failed, the extension being absent there. A project
     * whose builds already load Quill's extension from the nearest enclosing .mvn gets none.
     */
    @Test
    void aProjectCoveredByTheEnclosingMavenExtensionGetsNoOwnCopy() throws Exception {
        Files.writeString(tempDir.resolve("pom.xml"), "<project/>");
        assertEquals(
                BuildIntegrationInstaller.Result.INSTALLED,
                BuildIntegrationInstaller.install(tempDir));
        Path consumer = Files.createDirectories(tempDir.resolve("tests/consumers/steps"));
        Files.writeString(consumer.resolve("pom.xml"), "<project/>");

        assertEquals(
                BuildIntegrationInstaller.Result.UNCHANGED,
                BuildIntegrationInstaller.install(consumer));

        assertFalse(Files.exists(consumer.resolve(".mvn")));
        var inspection = BuildIntegrationInstaller.inspect(consumer);
        assertEquals(
                BuildIntegrationInstaller.State.INSTALLED, inspection.state(), inspection.detail());
        assertEquals(tempDir.resolve(".mvn/extensions.xml"), inspection.path());
    }

    /** Maven takes the nearest .mvn: a project with its own uses none of the root's extensions. */
    @Test
    void aProjectWithItsOwnMavenDirectoryStillGetsTheExtension() throws Exception {
        Files.writeString(tempDir.resolve("pom.xml"), "<project/>");
        BuildIntegrationInstaller.install(tempDir);
        Path nested = Files.createDirectories(tempDir.resolve("nested/.mvn")).getParent();
        Files.writeString(nested.resolve("pom.xml"), "<project/>");
        Files.writeString(nested.resolve(".mvn/maven.config"), "-B\n");

        assertEquals(
                BuildIntegrationInstaller.Result.INSTALLED,
                BuildIntegrationInstaller.install(nested));
    }

    /**
     * Gradle takes the nearest settings file above a project as its build: a settings.gradle
     * written into a subproject would split it from that build. As with Maven modules, Quill goes
     * only into the build's root.
     */
    @Test
    void aGradleSubprojectGetsNoSettingsFileOfItsOwn() throws Exception {
        Files.writeString(tempDir.resolve("settings.gradle"), "include 'app'\n");
        Files.writeString(tempDir.resolve("build.gradle"), "");
        Path app = Files.createDirectories(tempDir.resolve("app"));
        Files.writeString(app.resolve("build.gradle"), "plugins { id 'java' }\n");

        assertEquals(BuildIntegrationInstaller.Result.UNCHANGED, BuildIntegrationInstaller.install(app));

        assertFalse(Files.exists(app.resolve("settings.gradle")));
        assertFalse(Files.exists(app.resolve("settings.gradle.kts")));
        // Its builds are the root's: once the root has the integration, so has the subproject.
        BuildIntegrationInstaller.install(tempDir);
        var inspection = BuildIntegrationInstaller.inspect(app);
        assertEquals(BuildIntegrationInstaller.State.INSTALLED, inspection.state(), inspection.detail());
        assertEquals(tempDir.resolve("settings.gradle"), inspection.path());
    }

    @Test
    void mavenInstallIsIdempotentAndUninstallPreservesOtherExtensions() throws Exception {
        Files.writeString(tempDir.resolve("pom.xml"), "<project/>");
        Path extensions = tempDir.resolve(".mvn/extensions.xml");
        Files.createDirectories(extensions.getParent());
        Files.writeString(
                extensions,
                """
                <?xml version="1.0" encoding="UTF-8"?>
                <extensions>
                    <extension>
                        <groupId>example</groupId>
                        <artifactId>existing</artifactId>
                        <version>1</version>
                    </extension>
                </extensions>
                """);

        assertEquals(
                BuildIntegrationInstaller.Result.INSTALLED,
                BuildIntegrationInstaller.install(tempDir));
        String installed = Files.readString(extensions);
        assertTrue(installed.contains("quill-maven-extension"));
        assertTrue(installed.contains("<artifactId>existing</artifactId>"));
        assertEquals(
                BuildIntegrationInstaller.Result.UNCHANGED,
                BuildIntegrationInstaller.install(tempDir));
        assertEquals(
                BuildIntegrationInstaller.State.INSTALLED,
                BuildIntegrationInstaller.inspect(tempDir).state());

        Files.writeString(
                extensions,
                installed.replace(
                        "<version>"
                                + BuildIntegrationInstaller.mavenExtensionVersion()
                                + "</version>",
                        "<version>0.0.0-outdated</version>"));
        assertEquals(
                BuildIntegrationInstaller.State.OUTDATED,
                BuildIntegrationInstaller.inspect(tempDir).state());
        assertEquals(
                BuildIntegrationInstaller.Result.UPDATED,
                BuildIntegrationInstaller.install(tempDir));

        assertEquals(
                BuildIntegrationInstaller.Result.REMOVED,
                BuildIntegrationInstaller.uninstall(tempDir));
        String cleaned = Files.readString(extensions);
        assertFalse(cleaned.contains("quill-maven-extension"));
        assertTrue(cleaned.contains("<artifactId>existing</artifactId>"));
        assertEquals(
                BuildIntegrationInstaller.State.MISSING,
                BuildIntegrationInstaller.inspect(tempDir).state());
    }

    @Test
    void gradleInstallAndUninstallPreserveUserSettings() throws Exception {
        Path settings = tempDir.resolve("settings.gradle.kts");
        String userContent = "rootProject.name = \"sample\"\n";
        Files.writeString(settings, userContent);

        assertEquals(
                BuildIntegrationInstaller.Result.INSTALLED,
                BuildIntegrationInstaller.install(tempDir));
        assertEquals(
                BuildIntegrationInstaller.Result.UNCHANGED,
                BuildIntegrationInstaller.install(tempDir));
        String installed = Files.readString(settings);
        assertTrue(installed.contains("gradle.buildFinished"));
        assertTrue(installed.contains("quill-test-classpath.txt"));
        assertEquals(
                BuildIntegrationInstaller.State.INSTALLED,
                BuildIntegrationInstaller.inspect(tempDir).state());

        assertEquals(
                BuildIntegrationInstaller.Result.REMOVED,
                BuildIntegrationInstaller.uninstall(tempDir));
        assertEquals(userContent, Files.readString(settings));
        assertEquals(
                BuildIntegrationInstaller.State.MISSING,
                BuildIntegrationInstaller.inspect(tempDir).state());
    }

    @Test
    void cleanRemovesBuildIntegrationAndEntireQuillDirectory() throws Exception {
        Files.writeString(tempDir.resolve("pom.xml"), "<project/>");
        assertEquals(
                BuildIntegrationInstaller.Result.INSTALLED,
                BuildIntegrationInstaller.install(tempDir));
        Files.createDirectories(tempDir.resolve(".quill/build-events"));
        Files.writeString(tempDir.resolve(".quill/build-events/event.json"), "{}");
        CodexConfigInstaller.install(tempDir, null);
        McpJsonInstaller.installProject(tempDir, null);
        ProjectConfiguration.ensureClaudeMd(tempDir);
        ProjectConfiguration.ensureAgentsMd(tempDir);
        ClaudeSettingsInstaller.install(tempDir);

        assertEquals(
                0,
                new picocli.CommandLine(new org.treblereel.mcp.command.CleanCommand())
                        .execute("--project", tempDir.toString()));

        assertFalse(Files.exists(tempDir.resolve(".quill")));
        assertFalse(Files.exists(tempDir.resolve(".mvn/extensions.xml")));
        assertFalse(Files.exists(tempDir.resolve(".codex/config.toml")));
        assertFalse(Files.exists(tempDir.resolve(".mcp.json")));
        assertFalse(Files.exists(tempDir.resolve("CLAUDE.md")));
        assertFalse(Files.exists(tempDir.resolve("AGENTS.md")));
        assertFalse(Files.exists(tempDir.resolve(".claude/settings.json")));
    }

    @Test
    void uninstallDeletesSettingsFileCreatedByQuill() throws Exception {
        Files.writeString(
                tempDir.resolve("build.gradle"),
                """
                plugins { id 'java' }
                repositories { mavenCentral() }
                dependencies { testImplementation 'org.junit.jupiter:junit-jupiter:5.12.2' }
                test { useJUnitPlatform() }
                """);

        assertEquals(
                BuildIntegrationInstaller.Result.INSTALLED,
                BuildIntegrationInstaller.install(tempDir));
        Path settings = tempDir.resolve("settings.gradle");
        assertTrue(Files.isRegularFile(settings));

        assertEquals(
                BuildIntegrationInstaller.Result.REMOVED,
                BuildIntegrationInstaller.uninstall(tempDir));
        assertFalse(Files.exists(settings));
    }

    @Test
    void successfulGradleBuildWritesEvent() throws Exception {
        assumeGradleAvailable();
        Files.writeString(
                tempDir.resolve("settings.gradle.kts"),
                "rootProject.name = \"integration-test\"\n");
        runSuccessfulGradleBuild();
    }

    @Test
    void successfulGroovyGradleBuildWritesEvent() throws Exception {
        assumeGradleAvailable();
        Files.writeString(
                tempDir.resolve("settings.gradle"), "rootProject.name = 'integration-test'\n");
        runSuccessfulGradleBuild();
    }

    @Test
    void failedGradleBuildWritesDiagnosticEvent() throws Exception {
        assumeGradleAvailable();
        Files.writeString(
                tempDir.resolve("settings.gradle.kts"),
                "rootProject.name = \"integration-test\"\n");
        Files.writeString(tempDir.resolve("build.gradle"), "plugins { id 'java' }\n");
        Path broken = tempDir.resolve("src/main/java/acme/Broken.java");
        Files.createDirectories(broken.getParent());
        Files.writeString(broken, "package acme; class Broken { Missing value; }\n");
        assertEquals(
                BuildIntegrationInstaller.Result.INSTALLED,
                BuildIntegrationInstaller.install(tempDir));

        Process build =
                new ProcessBuilder("gradle", "compileJava", "--quiet", "--no-daemon")
                        .directory(tempDir.toFile())
                        .redirectErrorStream(true)
                        .start();
        String output = new String(build.getInputStream().readAllBytes());
        assertTrue(build.waitFor() != 0, output);
        try (var events = Files.list(tempDir.resolve(".quill/build-events"))) {
            Path event = events.findFirst().orElseThrow();
            String json = Files.readString(event);
            assertTrue(json.contains("\"successful\":false"));
            assertFalse(json.contains("\"failureMessagesBase64\":[]"));
            assertTrue(json.contains("\"captureScope\":\"task_output\""));
            var eventJson = new com.fasterxml.jackson.databind.ObjectMapper().readTree(json);
            assertFalse(eventJson.path("diagnosticsBase64").isEmpty());
            String decoded =
                    new String(
                            java.util.Base64.getDecoder()
                                    .decode(eventJson.path("diagnosticsBase64").get(0).asText()));
            assertTrue(decoded.contains("Broken.java"), decoded);
        }
    }

    private void runSuccessfulGradleBuild() throws Exception {
        Files.writeString(
                tempDir.resolve("build.gradle"),
                """
                plugins { id 'java' }

                tasks.register('resolveQuillTestClasspath') {
                    doLast { configurations.testRuntimeClasspath.files }
                }
                """);
        assertEquals(
                BuildIntegrationInstaller.Result.INSTALLED,
                BuildIntegrationInstaller.install(tempDir));
        assertTrue(
                Files.readString(
                                Files.isRegularFile(tempDir.resolve("settings.gradle.kts"))
                                        ? tempDir.resolve("settings.gradle.kts")
                                        : tempDir.resolve("settings.gradle"))
                        .contains("quill-test-classpath.txt"));

        Process build =
                new ProcessBuilder("gradle", "resolveQuillTestClasspath", "--quiet", "--no-daemon")
                        .directory(tempDir.toFile())
                        .redirectErrorStream(true)
                        .start();
        String output = new String(build.getInputStream().readAllBytes());
        assertEquals(0, build.waitFor(), output);
        assertTrue(Files.isRegularFile(tempDir.resolve("build/quill-test-classpath.txt")));
        try (var events = Files.list(tempDir.resolve(".quill/build-events"))) {
            Path event =
                    events.filter(path -> path.getFileName().toString().startsWith("gradle-"))
                            .findFirst()
                            .orElseThrow();
            String json = Files.readString(event);
            assertTrue(json.contains("\"version\":3"));
            assertTrue(json.contains("\"buildTool\":\"gradle\""));
            assertTrue(json.contains("\"successful\":true"));
            assertTrue(json.matches("(?s).*\"finishedAt\":[1-9][0-9]*.*"));
            assertTrue(json.contains("\"failureMessagesBase64\":[]"));
            assertTrue(json.contains("\"diagnosticsBase64\":[]"));
        }

        try (var events = Files.list(tempDir.resolve(".quill/build-events"))) {
            for (Path event : events.toList()) Files.delete(event);
        }
        Process internal =
                new ProcessBuilder(
                                "gradle", "-Dquill.internal=true", "help", "--quiet", "--no-daemon")
                        .directory(tempDir.toFile())
                        .redirectErrorStream(true)
                        .start();
        String internalOutput = new String(internal.getInputStream().readAllBytes());
        assertEquals(0, internal.waitFor(), internalOutput);
        try (var events = Files.list(tempDir.resolve(".quill/build-events"))) {
            assertTrue(
                    events.findAny().isEmpty(),
                    "Quill's internal Gradle invocation must not create a build event");
        }
    }

    private static void assumeGradleAvailable() throws Exception {
        Process probe;
        try {
            probe = new ProcessBuilder("gradle", "--version").redirectErrorStream(true).start();
        } catch (Exception unavailable) {
            assumeTrue(false, "Gradle is not installed");
            return;
        }
        assumeTrue(probe.waitFor() == 0, "Gradle is not available");
    }
}

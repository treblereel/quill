package org.treblereel.mcp.command;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.treblereel.mcp.index.BuildIntegrationInstaller;
import picocli.CommandLine;

/**
 * User rule (2026-11-26): Quill is initialized, and its Maven extension installed, only in the
 * reactor parent, never in a module. `quill init --project <module>` initialized the module itself,
 * since an explicit path skipped the climb to the reactor.
 */
class InitReactorRootTest {
    @TempDir Path root;

    private Path reactorWithModule() throws Exception {
        Files.writeString(
                root.resolve("pom.xml"),
                """
                <project><modelVersion>4.0.0</modelVersion><groupId>g</groupId><artifactId>parent</artifactId>
                <version>1</version><packaging>pom</packaging><modules><module>core</module></modules></project>
                """);
        Path module = Files.createDirectories(root.resolve("core"));
        Files.writeString(
                module.resolve("pom.xml"),
                """
                <project><modelVersion>4.0.0</modelVersion><parent><groupId>g</groupId><artifactId>parent</artifactId>
                <version>1</version></parent><artifactId>core</artifactId></project>
                """);
        return module;
    }

    @Test
    void initRefusesAModuleAndNamesItsReactor() throws Exception {
        Path module = reactorWithModule();
        var errors = new ByteArrayOutputStream();
        PrintStream previous = System.err;
        int exit;
        try {
            System.setErr(new PrintStream(errors, true, StandardCharsets.UTF_8));
            exit = new CommandLine(new InitCommand()).execute("--project", module.toString());
        } finally {
            System.setErr(previous);
        }

        assertEquals(CommandLine.ExitCode.USAGE, exit);
        assertTrue(
                errors.toString(StandardCharsets.UTF_8)
                        .contains(
                                "module of the Maven reactor at "
                                        + root.toAbsolutePath().normalize()),
                errors.toString(StandardCharsets.UTF_8));
        assertFalse(Files.exists(module.resolve(".quill")));
        assertFalse(Files.exists(module.resolve(".mvn")));
    }

    @Test
    void theExtensionIsNeverWrittenIntoAModule() throws Exception {
        Path module = reactorWithModule();

        assertEquals(
                BuildIntegrationInstaller.Result.UNCHANGED,
                BuildIntegrationInstaller.install(module));

        assertFalse(Files.exists(module.resolve(".mvn")));
    }
}

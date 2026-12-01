package org.treblereel.mcp.command;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import org.eclipse.jgit.api.Git;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.treblereel.mcp.db.QuillDatabase;
import org.treblereel.mcp.index.ProjectUpdater;

class UpdateCommandTest {

    @TempDir Path project;

    @Test
    void successfulExternalBuildRefreshesStaleSnapshotWhenBytecodeIsUnchanged() throws Exception {
        try (Git ignored = Git.init().setDirectory(project.toFile()).call()) {
            Path source = project.resolve("src/main/java/acme/Changed.java");
            Files.createDirectories(source.getParent());
            Files.writeString(source, "package acme; class Changed {}\n");

            Path stale = database(false);
            Path compiled = database(true);

            assertTrue(
                    ProjectUpdater.requiresPostCompileRefresh(project, stale),
                    "a successful build must clear stale structural metadata even when the "
                            + "compiled-class fingerprint did not change");
            assertFalse(
                    ProjectUpdater.requiresPostCompileRefresh(project, compiled),
                    "an already compiled snapshot does not require a metadata-only refresh");
        }
    }

    private Path database(boolean compiledBeforeIndex) {
        Path database = project.resolve("index-" + compiledBeforeIndex + ".db");
        var jdbi = QuillDatabase.create(database);
        jdbi.useHandle(
                handle ->
                        handle.execute(
                                "INSERT INTO metadata(key, value) VALUES ('compiled_before_index', ?)",
                                Boolean.toString(compiledBeforeIndex)));
        return database;
    }

    /**
     * Incremental preparation (2026-11-23): an update on caseflows took 90 s with nothing changed
     * and no way to see which stage; init had --timings, update did not.
     */
    @Test
    void updateWithTimingsPrintsStagesAndEachGenerationRecordsThem() throws Exception {
        Files.writeString(
                project.resolve("pom.xml"),
                "<project><modelVersion>4.0.0</modelVersion><groupId>p</groupId>"
                        + "<artifactId>timings</artifactId><version>1</version></project>");
        Path source = project.resolve("src/main/java/Marker.java");
        Files.createDirectories(source.getParent());
        Files.writeString(source, "public class Marker {}");
        Path classes = Files.createDirectories(project.resolve("target/classes"));
        org.junit.jupiter.api.Assertions.assertEquals(
                0,
                javax.tools.ToolProvider.getSystemJavaCompiler()
                        .run(null, null, null, "-d", classes.toString(), source.toString()));
        Files.writeString(project.resolve("target/quill-classpath.txt"), "");

        var err = new java.io.StringWriter();
        var cli = new picocli.CommandLine(new org.treblereel.mcp.QuillTopCommand());
        cli.setErr(new java.io.PrintWriter(err));
        var previous = System.err;
        var captured = new java.io.ByteArrayOutputStream();
        System.setErr(new java.io.PrintStream(captured, true));
        int code;
        try {
            code = cli.execute("update", "--force", "--timings", "--project", project.toString());
        } finally {
            System.setErr(previous);
        }
        String stderr = captured + err.toString();
        org.junit.jupiter.api.Assertions.assertEquals(0, code, stderr);
        assertTrue(stderr.contains("Timings:"), stderr);
        assertTrue(stderr.contains("bytecode_analysis="), stderr);

        Path db = org.treblereel.mcp.index.ProjectIndexStore.findBestAvailableDb(project);
        String timings =
                QuillDatabase.open(db)
                        .withHandle(
                                h ->
                                        h.createQuery(
                                                        "SELECT value FROM metadata WHERE key = 'stage_timings_ms'")
                                                .mapTo(String.class)
                                                .one());
        var json = new com.fasterxml.jackson.databind.ObjectMapper().readTree(timings);
        assertTrue(json.has("bytecode_analysis") && json.has("total"), timings);
    }
}

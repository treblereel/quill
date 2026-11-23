package org.treblereel.mcp.command;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Real quill processes: sessions on one project share a single daemon and stay thin themselves.
 * Runs the built -all.jar, or the native binary named by -Dquill.binary.
 */
@Tag("e2e")
class SharedDaemonIT {
    private static final ObjectMapper JSON = new ObjectMapper();

    @TempDir Path temp;
    private Path project;
    private List<String> quill;
    private final List<Session> sessions = new ArrayList<>();
    private final List<Long> daemonPids = new ArrayList<>();

    @BeforeEach
    void setUp() throws Exception {
        project = Files.createDirectories(temp.resolve("project"));
        // As an initialized project has: without .quill a server keeps to itself.
        Files.createDirectories(project.resolve(".quill"));
        String binary = System.getProperty("quill.binary");
        if (binary != null && !binary.isBlank()) {
            Assumptions.assumeTrue(Files.isExecutable(Path.of(binary)), "no native binary");
            quill = List.of(Path.of(binary).toAbsolutePath().toString());
        } else {
            Path jar = appJar();
            Assumptions.assumeTrue(Files.exists(jar), "quill-app -all.jar is not built");
            quill = List.of("java", "-jar", jar.toString());
        }
    }

    @AfterEach
    void tearDown() {
        sessions.forEach(session -> session.process.destroyForcibly());
        announcements().forEach(a -> daemonPids.add(a.path("pid").asLong()));
        daemonPids.forEach(pid -> ProcessHandle.of(pid).ifPresent(ProcessHandle::destroyForcibly));
    }

    private static Path appJar() throws IOException {
        Path target =
                Path.of(System.getProperty("user.dir"))
                        .getParent()
                        .getParent()
                        .resolve("quill-app/target");
        if (!Files.isDirectory(target)) return target.resolve("missing-all.jar");
        try (var files = Files.list(target)) {
            return files.filter(
                            path -> path.getFileName().toString().matches("quill-app-.+-all\\.jar"))
                    .findFirst()
                    .orElse(target.resolve("missing-all.jar"));
        }
    }

    /** One client session: a quill --mcp process and its stdio. */
    private final class Session {
        final Process process;
        final BufferedWriter in;
        final BufferedReader out;

        Session(List<String> launcher, Map<String, String> environment, String... options)
                throws Exception {
            List<String> command = new ArrayList<>(launcher);
            command.addAll(List.of("--mcp", "--tools", "router", "--project", project.toString()));
            command.addAll(List.of(options));
            ProcessBuilder builder =
                    new ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.DISCARD);
            builder.environment().put("QUILL_DAEMON_IDLE_SECONDS", "3");
            builder.environment().put("QUILL_DAEMON_START_SECONDS", "60");
            builder.environment().putAll(environment);
            process = builder.start();
            in =
                    new BufferedWriter(
                            new OutputStreamWriter(
                                    process.getOutputStream(), StandardCharsets.UTF_8));
            out =
                    new BufferedReader(
                            new InputStreamReader(
                                    process.getInputStream(), StandardCharsets.UTF_8));
            sessions.add(this);
        }

        void send(String line) throws IOException {
            in.write(line);
            in.newLine();
            in.flush();
        }

        JsonNode read(int id) throws Exception {
            return CompletableFuture.supplyAsync(
                            () -> {
                                try {
                                    for (String line; (line = out.readLine()) != null; ) {
                                        JsonNode node = JSON.readTree(line);
                                        if (node.path("id").asInt(-1) == id) return node;
                                    }
                                    throw new IllegalStateException(
                                            "stdout closed before id " + id);
                                } catch (IOException failed) {
                                    throw new IllegalStateException(failed);
                                }
                            })
                    .get(90, TimeUnit.SECONDS);
        }

        void initialize() throws Exception {
            send(
                    "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{\"protocolVersion\":\"2025-06-18\",\"capabilities\":{},\"clientInfo\":{\"name\":\"daemon-it\",\"version\":\"1\"}}}");
            assertTrue(read(1).has("result"));
            send("{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}");
        }

        String searchTools(int id) {
            return "{\"jsonrpc\":\"2.0\",\"id\":"
                    + id
                    + ",\"method\":\"tools/call\",\"params\":{\"name\":\"search_tools\",\"arguments\":{\"query\":\"usages\",\"limit\":1}}}";
        }

        void call(int id) throws Exception {
            send(searchTools(id));
            JsonNode answer = read(id);
            assertTrue(answer.has("result"), answer.toString());
        }

        void close() throws Exception {
            in.close();
            assertTrue(
                    process.waitFor(30, TimeUnit.SECONDS),
                    "the session process ends with its stdin");
        }
    }

    private Session session(String... options) throws Exception {
        return new Session(quill, Map.of(), options);
    }

    private List<JsonNode> announcements() {
        List<JsonNode> found = new ArrayList<>();
        Path quillDir = project.resolve(".quill");
        if (!Files.isDirectory(quillDir)) return found;
        try (var files = Files.list(quillDir)) {
            for (Path file :
                    files.filter(
                                    f ->
                                            f.getFileName()
                                                    .toString()
                                                    .matches("daemon-[0-9a-f]{16}\\.json"))
                            .sorted()
                            .toList()) {
                try {
                    found.add(JSON.readTree(file.toFile()));
                } catch (IOException partial) {
                    // Being written or removed right now.
                }
            }
        } catch (IOException gone) {
            // The directory was removed.
        }
        return found;
    }

    private static boolean alive(long pid) {
        return ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false);
    }

    private static void eventually(String what, int seconds, BooleanSupplier condition)
            throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
        while (System.nanoTime() < deadline && !condition.getAsBoolean()) Thread.sleep(200);
        assertTrue(condition.getAsBoolean(), what);
    }

    private static String ps(String field, long pid) throws Exception {
        Process ps = new ProcessBuilder("ps", "-o", field, "-p", String.valueOf(pid)).start();
        String value =
                new String(ps.getInputStream().readAllBytes(), StandardCharsets.UTF_8).strip();
        ps.waitFor();
        return value;
    }

    private static String openFiles(long pid) throws Exception {
        Process lsof =
                new ProcessBuilder("lsof", "-p", String.valueOf(pid))
                        .redirectErrorStream(true)
                        .start();
        String listing = new String(lsof.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        lsof.waitFor();
        return listing;
    }

    @Test
    void twoSessionsOneDaemon() throws Exception {
        Session a = session();
        Session b = session();
        a.initialize();
        b.initialize();
        a.call(2);
        b.call(2);
        List<JsonNode> daemons = announcements();
        assertEquals(1, daemons.size(), "one daemon for both sessions: " + daemons);
        long daemon = daemons.getFirst().path("pid").asLong();
        assertTrue(alive(daemon));
        assertNotEquals(a.process.pid(), daemon);
        assertNotEquals(b.process.pid(), daemon);
        // The daemon left its starter's session: a signal to that group does not reach it.
        assertEquals(String.valueOf(daemon), ps("pgid=", daemon), "the daemon leads its own group");
        assertNotEquals(ps("pgid=", a.process.pid()), ps("pgid=", daemon));
        for (Session session : List.of(a, b)) {
            String files = openFiles(session.process.pid());
            assertFalse(files.contains("leader-v"), "a proxy holds no leader lock:\n" + files);
            assertFalse(files.contains(".db"), "a proxy opens no index:\n" + files);
        }
        a.close();
        b.close();
    }

    @Test
    void closingOneSessionMidRequestLeavesTheOther() throws Exception {
        Session a = session();
        Session b = session();
        a.initialize();
        b.initialize();
        b.send(b.searchTools(7));
        a.send(a.searchTools(7));
        a.in.close(); // gone while its request is in flight
        assertTrue(b.read(7).has("result"), "the other session's pending request completes");
        assertTrue(a.process.waitFor(30, TimeUnit.SECONDS));
        b.call(8);
        b.close();
    }

    @Test
    void daemonExitsWhenUnused() throws Exception {
        Session a = session();
        a.initialize();
        a.call(2);
        long daemon = announcements().getFirst().path("pid").asLong();
        a.close();
        eventually("the idle daemon exits", 30, () -> !alive(daemon));
        assertTrue(announcements().isEmpty(), "and withdraws its announcement");
    }

    @Test
    void removedQuillDirectoryGetsANewDaemonAndTheOldOneLeavesQuietly() throws Exception {
        Session first = new Session(quill, Map.of("QUILL_DAEMON_IDLE_SECONDS", "8"));
        first.initialize();
        first.call(2);
        long old = announcements().getFirst().path("pid").asLong();
        first.close();
        try (var walk = Files.walk(project.resolve(".quill"))) {
            walk.sorted(Comparator.reverseOrder()).forEach(path -> path.toFile().delete());
        }
        assertFalse(Files.exists(project.resolve(".quill")));
        Files.createDirectories(project.resolve(".quill")); // as quill init would

        Session second = new Session(quill, Map.of("QUILL_DAEMON_IDLE_SECONDS", "60"));
        second.initialize();
        second.call(2);
        List<JsonNode> now = announcements();
        assertEquals(1, now.size(), now.toString());
        long fresh = now.getFirst().path("pid").asLong();
        assertNotEquals(old, fresh, "a new daemon serves the recreated .quill");

        eventually("the old daemon exits on idle", 40, () -> !alive(old));
        assertEquals(
                fresh,
                announcements().getFirst().path("pid").asLong(),
                "the old one left the new announcement alone");
        second.call(3);
        second.close();
    }

    @Test
    void aRebuiltBinaryGetsItsOwnDaemon() throws Exception {
        Assumptions.assumeTrue(quill.size() == 3, "jar launch only");
        Path copy =
                Files.copy(
                        Path.of(quill.get(2)),
                        temp.resolve("quill-copy.jar"),
                        StandardCopyOption.COPY_ATTRIBUTES);
        List<String> launcher = List.of("java", "-jar", copy.toString());
        Session before = new Session(launcher, Map.of("QUILL_DAEMON_IDLE_SECONDS", "60"));
        before.initialize();
        before.call(2);
        Files.setLastModifiedTime(copy, FileTime.from(Instant.now().plusSeconds(120)));
        Session after = new Session(launcher, Map.of("QUILL_DAEMON_IDLE_SECONDS", "60"));
        after.initialize();
        after.call(2);
        List<JsonNode> daemons = announcements();
        assertEquals(2, daemons.size(), "each build has its own daemon: " + daemons);
        assertNotEquals(daemons.get(0).path("pid").asLong(), daemons.get(1).path("pid").asLong());
        before.call(3);
        after.call(3);
        before.close();
        after.close();
    }

    @Test
    void standaloneStartsNoDaemon() throws Exception {
        Session flag = session("--standalone");
        flag.initialize();
        flag.call(2);
        Session environment = new Session(quill, Map.of("QUILL_DAEMON", "0"));
        environment.initialize();
        environment.call(2);
        assertTrue(announcements().isEmpty(), "no daemon was announced");
        flag.close();
        environment.close();
    }
}

package org.treblereel.mcp.mcp.prefetch;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.BufferedReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.treblereel.mcp.core.Json;
import org.treblereel.mcp.diagnostics.QuillLog;

/**
 * What a Maven log the prompt names says failed. Real use (casehub, 2026-11-17..26): about 20
 * prompts were a failed Maven log ("[21/46] maven-neocortex FAILED: …/21-maven-neocortex.log"), and
 * the agent read each through tail and grep. Only logs under the project root are read, and only
 * Maven's own lines are taken from them.
 */
final class BuildLogFact {

    private static final Pattern LOG_PATH =
            Pattern.compile(
                    "(?<![\\w.@+-])((?:/|\\.{1,2}/)?[\\w.@+-]+(?:/[\\w.@+-]+)*\\.log)(?![\\w/])");
    private static final Pattern COMPILE =
            Pattern.compile(
                    "^\\[ERROR\\] (\\S+\\.(?:java|kt|groovy|scala)):\\[(\\d+),(\\d+)\\] (.*)$");
    private static final Pattern KOTLIN =
            Pattern.compile("^e: (?:file://)?(\\S+\\.kts?):(\\d+):(\\d+) (.*)$");
    private static final Pattern GOAL =
            Pattern.compile(
                    "^\\[ERROR\\] Failed to execute goal(?: (\\S+))?(?: \\([^)]*\\))? on project ([^:\\s]+): (.*)$");
    private static final Pattern REACTOR =
            Pattern.compile("^\\[INFO\\] (.+?) \\.+ (FAILURE|SKIPPED)\\b.*$");

    /** Maven's closing advice after a failure, which says nothing about it. */
    private static final Pattern BOILERPLATE =
            Pattern.compile(
                    "(->|To see the full|Re-run Maven|For more information|\\[Help \\d|After correcting|mvn <args>)");

    private static final Pattern RESUME = Pattern.compile("mvn <args> (-rf :\\S+)");
    // Gradle: javac's own format, task lines, the failure section and test results.
    private static final Pattern JAVAC = Pattern.compile("^(\\S+\\.java):(\\d+): error: (.*)$");
    private static final Pattern GRADLE_TASK = Pattern.compile("^> Task (:\\S+) FAILED$");
    private static final Pattern GRADLE_FAILED_TASK =
            Pattern.compile("^Execution failed for task '(:[^']+)'\\.$");
    private static final Pattern GRADLE_TEST = Pattern.compile("^(\\S+ > .+?) FAILED$");
    private static final Pattern FAILED_CLASS =
            Pattern.compile("<<< (?:FAILURE|ERROR)! -- in (\\S+)");
    private static final int LOGS = 2, PROBLEMS = 5, TESTS = 5, MESSAGE = 200;
    private static final long MAX_BYTES = 64L * 1024 * 1024;

    private BuildLogFact() {}

    static List<ObjectNode> facts(Path root, String prompt) {
        List<ObjectNode> facts = new ArrayList<>();
        if (prompt == null || root == null) return facts;
        Set<Path> seen = new LinkedHashSet<>();
        Matcher paths = LOG_PATH.matcher(prompt);
        while (paths.find() && facts.size() < LOGS) {
            try {
                Path base = root.toRealPath();
                Path named = Path.of(paths.group(1));
                Path candidate = (named.isAbsolute() ? named : base.resolve(named)).normalize();
                if (!Files.isRegularFile(candidate)) continue;
                Path file = candidate.toRealPath();
                if (!file.startsWith(base) || !seen.add(file) || Files.size(file) > MAX_BYTES)
                    continue;
                ObjectNode fact = parse(base, root.toAbsolutePath().normalize(), file);
                if (fact != null) facts.add(fact);
            } catch (Exception unreadable) {
                QuillLog.swallowed(unreadable);
            }
        }
        return facts;
    }

    /** The log's failure, or null when it holds no Maven output. */
    static ObjectNode parse(Path root, Path alias, Path file) throws Exception {
        String result = null, failedModule = null, resume = null;
        int skipped = 0, lines = 0;
        boolean maven = false;
        ObjectNode failure = null;
        Map<String, ObjectNode> problems = new LinkedHashMap<>();
        Set<String> tests = new LinkedHashSet<>(), failedClasses = new LinkedHashSet<>();
        boolean inSummary = false, awaitingDetail = false, gradle = false, wentWrong = false;
        Set<String> failedTasks = new LinkedHashSet<>();
        try (BufferedReader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            for (String raw; (raw = reader.readLine()) != null; ) {
                lines++;
                String line = raw.replaceAll("\u001B\\[[;\\d]*m", "");
                if (line.startsWith("[INFO]") || line.startsWith("[ERROR]")) maven = true;
                if (inSummary) {
                    if (line.startsWith("[ERROR]   ") && !line.startsWith("[ERROR]   Run ")) {
                        tests.add(cut(line.substring(10).strip()));
                        continue;
                    }
                    if (!line.startsWith("[ERROR]   Run ")) inSummary = false;
                }
                if (line.equals("[ERROR] Failures: ")
                        || line.equals("[ERROR] Errors: ")
                        || line.equals("[ERROR] Failures:")
                        || line.equals("[ERROR] Errors:")) {
                    inSummary = true;
                    continue;
                }
                if (line.startsWith("> Task :")
                        || line.startsWith("FAILURE: Build failed")
                        || line.startsWith("BUILD FAILED")
                        || line.startsWith("BUILD SUCCESSFUL")) gradle = true;
                if (line.startsWith("BUILD FAILED")) result = "BUILD FAILED";
                else if (line.startsWith("BUILD SUCCESSFUL") && result == null)
                    result = "BUILD SUCCESSFUL";
                if (gradle && gradleLine(line, root, alias, problems, failedTasks, tests)) continue;
                if (line.equals("* What went wrong:")) {
                    wentWrong = true;
                    continue;
                }
                if (wentWrong) {
                    Matcher task = GRADLE_FAILED_TASK.matcher(line);
                    if (failure == null && task.matches()) {
                        failure = Json.MAPPER.createObjectNode();
                        String name = task.group(1);
                        failure.put("task", name);
                        int colon = name.lastIndexOf(':');
                        failure.put("project", colon <= 0 ? ":" : name.substring(0, colon));
                        continue;
                    }
                    if (line.startsWith("> ") && failure != null && !failure.has("reason")) {
                        failure.put("reason", cut(line.substring(2).strip()));
                        continue;
                    }
                    if (failure == null && !line.isBlank()) {
                        failure = Json.MAPPER.createObjectNode().put("reason", cut(line.strip()));
                        continue;
                    }
                    if (line.startsWith("* ")) wentWrong = false;
                }
                if (line.contains("BUILD FAILURE")) result = "BUILD FAILURE";
                else if (line.contains("BUILD SUCCESS") && result == null) result = "BUILD SUCCESS";
                Matcher match;
                if ((match = COMPILE.matcher(line)).matches()
                        || (match = KOTLIN.matcher(line)).matches()) {
                    String source = relative(root, alias, match.group(1));
                    String key = source + ":" + match.group(2);
                    if (!problems.containsKey(key)) {
                        ObjectNode problem = Json.MAPPER.createObjectNode();
                        problem.put("file", source);
                        problem.put("line", Integer.parseInt(match.group(2)));
                        problem.put("column", Integer.parseInt(match.group(3)));
                        problem.put("message", cut(match.group(4).strip()));
                        problems.put(key, problem);
                    }
                } else if (awaitingDetail && line.startsWith("[ERROR]")) {
                    String detail = line.substring(7).strip();
                    if (!detail.isEmpty() && !BOILERPLATE.matcher(detail).lookingAt()) {
                        failure.put("detail", cut(detail));
                        awaitingDetail = false;
                    }
                } else if (failure == null && (match = GOAL.matcher(line)).matches()) {
                    // Located compiler problems say more than any line after the goal.
                    awaitingDetail = problems.isEmpty();
                    failure = Json.MAPPER.createObjectNode();
                    if (match.group(1) != null) failure.put("goal", match.group(1));
                    failure.put("project", match.group(2));
                    failure.put("reason", cut(match.group(3).strip()));
                } else if ((match = REACTOR.matcher(line)).matches()) {
                    if (match.group(2).equals("FAILURE") && failedModule == null)
                        failedModule = match.group(1).strip();
                    else if (match.group(2).equals("SKIPPED")) skipped++;
                }
                if ((match = RESUME.matcher(line)).find()) resume = match.group(1);
                if ((match = FAILED_CLASS.matcher(line)).find()) failedClasses.add(match.group(1));
            }
        }
        if ((!maven && !gradle) || (result == null && failure == null && problems.isEmpty()))
            return null;
        ObjectNode fact = Json.MAPPER.createObjectNode();
        fact.put("kind", "build_log");
        fact.put("file", relative(root, alias, file.toString()));
        fact.put("lines", lines);
        if (result != null) fact.put("result", result);
        String reason = failure == null ? "" : failure.path("reason").asText();
        String task = failure == null ? "" : failure.path("task").asText();
        String category =
                !problems.isEmpty()
                                || reason.contains("Compilation failure")
                                || reason.contains("Compilation failed")
                        ? "compilation"
                        : !tests.isEmpty()
                                        || !failedClasses.isEmpty()
                                        || reason.contains("test failures")
                                        || reason.contains("failing tests")
                                ? "test_failure"
                                : reason.matches(
                                                ".*(Could not resolve dependencies|Non-resolvable|Could not find artifact|Could not transfer artifact|Could not resolve all).*")
                                        ? "dependency_resolution"
                                        : failure == null ? null : "other";
        if (category != null) fact.put("category", category);
        if (failure != null) fact.set("failure", failure);
        if (!problems.isEmpty()) {
            ArrayNode listed = fact.putArray("problems");
            problems.values().stream().limit(PROBLEMS).forEach(listed::add);
            if (problems.size() > PROBLEMS) fact.put("problems_total", problems.size());
        }
        if (!tests.isEmpty()) {
            ArrayNode listed = fact.putArray("failed_tests");
            tests.stream().limit(TESTS).forEach(listed::add);
            if (tests.size() > TESTS) fact.put("failed_tests_total", tests.size());
        } else if (!failedClasses.isEmpty()) {
            ArrayNode listed = fact.putArray("failed_test_classes");
            failedClasses.stream().limit(TESTS).forEach(listed::add);
        }
        if (!failedTasks.isEmpty()) {
            ArrayNode listed = fact.putArray("failed_tasks");
            failedTasks.stream().limit(TESTS).forEach(listed::add);
        }
        if (failedModule != null) fact.put("failed_module", failedModule);
        if (skipped > 0) fact.put("skipped_modules", skipped);
        if (resume != null) fact.put("resume", resume);
        return fact;
    }

    /** Gradle's own lines: javac problems, failed tasks and failed tests; true when taken. */
    private static boolean gradleLine(
            String line,
            Path root,
            Path alias,
            Map<String, ObjectNode> problems,
            Set<String> failedTasks,
            Set<String> tests) {
        Matcher match;
        if ((match = JAVAC.matcher(line)).matches()) {
            String source = relative(root, alias, match.group(1));
            String key = source + ":" + match.group(2);
            if (!problems.containsKey(key)) {
                ObjectNode problem = Json.MAPPER.createObjectNode();
                problem.put("file", source);
                problem.put("line", Integer.parseInt(match.group(2)));
                problem.put("message", cut(match.group(3).strip()));
                problems.put(key, problem);
            }
            return true;
        }
        if ((match = GRADLE_TASK.matcher(line)).matches()) {
            failedTasks.add(match.group(1));
            return true;
        }
        if ((match = GRADLE_TEST.matcher(line)).matches() && !line.startsWith("> ")) {
            tests.add(cut(match.group(1).strip()));
            return true;
        }
        return false;
    }

    /** A path under the root, as the root's real path or as named (a symlinked temp dir). */
    private static String relative(Path root, Path alias, String path) {
        try {
            Path value = Path.of(path).normalize();
            for (Path base : List.of(root, alias))
                if (value.isAbsolute() && value.startsWith(base))
                    return base.relativize(value).toString().replace('\\', '/');
            return path;
        } catch (Exception unresolvable) {
            return path;
        }
    }

    private static String cut(String text) {
        return text.length() <= MESSAGE ? text : text.substring(0, MESSAGE) + "…";
    }
}

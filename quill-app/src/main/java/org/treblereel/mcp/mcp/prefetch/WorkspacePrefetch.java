package org.treblereel.mcp.mcp.prefetch;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import org.jdbi.v3.core.Jdbi;
import org.treblereel.mcp.core.Json;
import org.treblereel.mcp.db.QuillDatabase;
import org.treblereel.mcp.db.ReadQueryContext;
import org.treblereel.mcp.diagnostics.QuillLog;
import org.treblereel.mcp.index.ProjectIndexStore;
import org.treblereel.mcp.workspace.WorkspaceRepositoryStateStore;

/**
 * Prefetch at a workspace root: the projects whose indexes hold the classes a prompt names, each
 * read as a standalone project would be. Real use 2026-11-22/23: casehub (33 projects) never got a
 * packet at its root.
 */
public final class WorkspacePrefetch {

    private static final ObjectMapper JSON = Json.MAPPER;
    private static final Pattern IDENTIFIER = Pattern.compile("[\\p{L}_$][\\p{L}\\p{N}_$.]*");
    private static final int PROJECTS = 3;

    private WorkspacePrefetch() {}

    /** The workspace packet, before session filtering; facts name their project. */
    public static ObjectNode collect(Path root, String prompt) throws Exception {
        ObjectNode result =
                JSON.createObjectNode()
                        .put("basis", "literal indexed identifiers in workspace projects");
        ArrayNode facts = result.putArray("facts");
        ArrayNode ambiguities = result.putArray("ambiguities");
        ArrayNode unavailable = result.putArray("unavailable");
        // casehub 2026-11: a failed Maven log named in the prompt says what failed.
        BuildLogFact.facts(root, prompt).forEach(facts::add);
        Set<String> names = classNames(prompt);
        result.put("status", "ready").put("index_id", "");
        if (names.isEmpty()) return result;
        record Candidate(String name, Path root, Path index, int matches) {}
        List<Candidate> candidates = new ArrayList<>();
        for (var repository : WorkspaceRepositoryStateStore.read(root)) {
            if (repository.relativePath() == null) continue;
            Path project = root.resolve(repository.relativePath()).normalize();
            if (!project.startsWith(root)) continue;
            Path index = ProjectIndexStore.findBestAvailableDb(project);
            if (index == null) continue;
            int matches = matches(QuillDatabase.open(index), names);
            if (matches > 0)
                candidates.add(new Candidate(repository.name(), project, index, matches));
        }
        candidates.sort(
                Comparator.comparingInt(Candidate::matches)
                        .reversed()
                        .thenComparing(Candidate::name));
        List<String> ids = new ArrayList<>();
        ObjectNode scopes = JSON.createObjectNode();
        String status = "ready";
        for (Candidate candidate : candidates.subList(0, Math.min(PROJECTS, candidates.size()))) {
            ObjectNode data;
            try (var db = ReadQueryContext.openWithGraph(QuillDatabase.open(candidate.index()))) {
                data = PrefetchContext.collect(db, candidate.root(), prompt, null, false);
            }
            ids.add(candidate.name() + "=" + data.path("index_id").asText());
            tag(data.path("facts"), facts, candidate.name());
            tag(data.path("ambiguities"), ambiguities, candidate.name());
            tag(data.path("unavailable"), unavailable, candidate.name());
            String own = data.path("status").asText("ready");
            if (data.has("stale_scope")) scopes.set(candidate.name(), data.get("stale_scope"));
            if ("stale".equals(own)) status = "stale";
            else if (!"ready".equals(own) && "ready".equals(status)) status = own;
        }
        result.put("status", status).put("index_id", String.join(",", ids));
        if (!scopes.isEmpty()) result.set("stale_scope", scopes);
        return result;
    }

    private static void tag(JsonNode from, ArrayNode to, String project) {
        for (JsonNode item : from)
            if (item.isObject()) to.add(((ObjectNode) item.deepCopy()).put("project", project));
    }

    /** Qualified names and capitalized simple names: what could name an application class. */
    static Set<String> classNames(String prompt) {
        Set<String> names = new LinkedHashSet<>();
        var matcher = IDENTIFIER.matcher(prompt);
        while (matcher.find() && names.size() < 20) {
            String token = matcher.group().replaceAll("\\.+$", "");
            String last = token.substring(token.lastIndexOf('.') + 1);
            if (token.length() < 3) continue;
            if (token.contains(".") || Character.isUpperCase(last.isEmpty() ? 'a' : last.charAt(0)))
                names.add(token);
        }
        return names;
    }

    /** How many of the names one index knows as current source classes. */
    private static int matches(Jdbi database, Set<String> names) {
        try {
            return database.withHandle(
                    handle -> {
                        int found = 0;
                        for (String name : names) {
                            boolean known =
                                    handle.createQuery(
                                                            """
                            SELECT count(*) FROM classes WHERE lifecycle = 'current' AND origin = 'source'
                              AND (class_name = :name OR class_name LIKE :dotted ESCAPE '!'
                                   OR class_name LIKE :nested ESCAPE '!')""")
                                                    .bind("name", name)
                                                    .bind("dotted", "%." + like(name))
                                                    .bind("nested", "%$" + like(name))
                                                    .mapTo(Integer.class)
                                                    .one()
                                            > 0;
                            if (known) found++;
                        }
                        return found;
                    });
        } catch (RuntimeException unreadable) {
            QuillLog.swallowed(unreadable);
            return 0;
        }
    }

    private static String like(String text) {
        return text.replace("!", "!!").replace("%", "!%").replace("_", "!_");
    }
}

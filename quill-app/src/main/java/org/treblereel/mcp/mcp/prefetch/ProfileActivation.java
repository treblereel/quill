package org.treblereel.mcp.mcp.prefetch;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.treblereel.mcp.core.SpringProfiles;
import org.treblereel.mcp.db.ReadQueryContext;

/**
 * Marks ambiguous injection candidates by whether their @Profile matches the Spring profiles the
 * prompt sets. Only @Profile is evaluated, as Spring evaluates it: other conditions, a project's
 * own included, stay stated on the candidate without a verdict. Apollo AQ-006 (Codex): with
 * spring.profiles.active=github,auth given, Codex read AuthConfiguration three times to learn which
 * UserInfoHolder those profiles activate.
 */
final class ProfileActivation {

    private static final Pattern ACTIVE =
            Pattern.compile(
                    "(?:spring\\.profiles\\.active|SPRING_PROFILES_ACTIVE)\\s*[=:]\\s*[\"']?([A-Za-z0-9_,\\-]+)");
    private static final Pattern PROFILES = Pattern.compile("profiles \\[([^\\]]*)\\]");
    private static final Pattern OTHER_MODULE = Pattern.compile("#\\S+ module \\S+");

    private ProfileActivation() {}

    static void annotate(ObjectNode packet, String prompt) {
        annotate(packet, prompt, null);
    }

    /** With the groups and includes of the project's main configuration joining the profiles. */
    static void annotate(ReadQueryContext db, Path root, ObjectNode packet, String prompt) {
        if (prompt == null || !ACTIVE.matcher(prompt).find()) return;
        annotate(packet, prompt, ProfileGroups.load(db, root));
    }

    private static void annotate(ObjectNode packet, String prompt, ProfileGroups groups) {
        if (prompt == null) return;
        Matcher given = ACTIVE.matcher(prompt);
        if (!given.find()) return;
        Set<String> named = names(given.group(1));
        Set<String> active = groups == null ? named : groups.expand(named);
        String label = String.join(",", named);
        if (active.size() > named.size()) {
            List<String> added = new ArrayList<>(active);
            added.removeAll(named);
            label += " (+" + String.join(",", added) + " from spring.profiles.group/include)";
        }
        for (JsonNode fact : packet.path("facts")) {
            markTrace(
                    fact.path("injection_point").path("resolution_trace").path("candidates"),
                    active,
                    label);
            if (!(fact.path("ambiguous_candidates") instanceof ObjectNode points)) continue;
            for (JsonNode candidates : points) {
                if (!(candidates instanceof ArrayNode lines)) continue;
                for (int i = 0; i < lines.size(); i++) {
                    String line = lines.get(i).asText();
                    String status =
                            OTHER_MODULE.matcher(line).find()
                                    ? "other module: in an application assembling both, not in this module's own context"
                                    : status(lineProfiles(line), active, label);
                    lines.set(i, TextNode.valueOf(line + " - " + status));
                }
                // Matching candidates first: the budget halves lists from the end (Apollo AQ-018).
                List<JsonNode> sorted = new ArrayList<>();
                lines.forEach(sorted::add);
                sorted.sort(Comparator.comparingInt(line -> rank(line.asText())));
                lines.removeAll();
                sorted.forEach(lines::add);
            }
        }
    }

    /**
     * Apollo AQ-013: an injection point fact carries its candidates as objects with profiles, which
     * the class fact's lines above never covered.
     */
    private static void markTrace(JsonNode trace, Set<String> active, String label) {
        if (!(trace instanceof ArrayNode candidates)) return;
        List<JsonNode> sorted = new ArrayList<>();
        for (JsonNode candidate : candidates) {
            if (candidate instanceof ObjectNode object) {
                List<String> profiles = new ArrayList<>();
                object.path("profiles").forEach(value -> profiles.add(value.asText()));
                object.put("profile_status", status(profiles, active, label));
            }
            sorted.add(candidate);
        }
        sorted.sort(
                Comparator.comparingInt(
                        candidate -> rank(candidate.path("profile_status").asText())));
        candidates.removeAll();
        sorted.forEach(candidates::add);
    }

    private static String status(List<String> profiles, Set<String> active, String label) {
        if (profiles.isEmpty()) return "no @Profile";
        Boolean match = SpringProfiles.matches(profiles, active);
        if (match == null) return "@Profile not evaluated";
        return (match ? "@Profile matches " : "@Profile does not match ") + label;
    }

    private static List<String> lineProfiles(String line) {
        Matcher profiles = PROFILES.matcher(line);
        return profiles.find() ? List.copyOf(names(profiles.group(1))) : List.of();
    }

    private static int rank(String text) {
        if (text.contains("@Profile matches ")) return 0;
        if (text.contains("@Profile does not match ")) return 2;
        return text.contains("other module:") ? 3 : 1;
    }

    private static Set<String> names(String list) {
        Set<String> names = new LinkedHashSet<>();
        Arrays.stream(list.split(","))
                .map(String::strip)
                .filter(name -> !name.isEmpty())
                .forEach(names::add);
        return names;
    }
}

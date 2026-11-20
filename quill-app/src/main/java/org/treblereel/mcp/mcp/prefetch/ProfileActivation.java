package org.treblereel.mcp.mcp.prefetch;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import org.treblereel.mcp.db.ReadQueryContext;
import org.treblereel.mcp.diagnostics.QuillLog;
import org.treblereel.mcp.mcp.spring.ActiveProfiles;
import org.treblereel.mcp.mcp.spring.ConditionEvaluator;
import org.treblereel.mcp.mcp.spring.ProfileAnnotations;

/**
 * Marks ambiguous injection candidates active, inactive or depending under the Spring profiles the
 * prompt sets explicitly (spring.profiles.active=...), with groups expanded and conditions
 * evaluated by {@link ConditionEvaluator}. Apollo AQ-006 (Codex): with
 * spring.profiles.active=github,auth given, Codex read AuthConfiguration three times to learn which
 * UserInfoHolder those profiles activate. A failure leaves the lines as they were.
 */
final class ProfileActivation {

    private static final Pattern OTHER_MODULE = Pattern.compile("#\\S+ module \\S+");

    private ProfileActivation() {}

    static void annotate(ReadQueryContext db, ObjectNode packet, String prompt) {
        for (JsonNode node : packet.path("facts")) {
            if (!(node instanceof ObjectNode fact)) continue;
            JsonNode ids = fact.remove("ambiguous_candidate_ids");
            JsonNode moduleNode = fact.remove("ambiguous_candidate_module");
            if (prompt == null
                    || ids == null
                    || !(fact.path("ambiguous_candidates") instanceof ObjectNode points)) continue;
            String module = moduleNode == null ? null : moduleNode.asText();
            try {
                mark(
                        db,
                        points,
                        ids,
                        module,
                        ActiveProfiles.fromPrompt(prompt, modules(db, module)));
            } catch (Exception unreadable) {
                QuillLog.swallowed(unreadable);
            }
        }
    }

    private static void mark(
            ReadQueryContext db,
            ObjectNode points,
            JsonNode ids,
            String module,
            ActiveProfiles profiles) {
        if (profiles.isEmpty()) return;
        String label = String.join(",", ProfileAnnotations.shownProfiles(db, module, profiles));
        if (label.isEmpty()) return;
        for (var entry : points.properties()) {
            if (!(entry.getValue() instanceof ArrayNode lines)
                    || !(ids.get(entry.getKey()) instanceof ArrayNode lineIds)
                    || lineIds.size() != lines.size()) continue;
            List<Integer> beanIds = new ArrayList<>();
            lineIds.forEach(id -> beanIds.add(id.asInt()));
            var beans = db.beans.findBeansByIds(beanIds);
            var statuses =
                    ConditionEvaluator.evaluateForModule(
                            db, new ArrayList<>(beans.values()), module, profiles);
            List<String> marked = new ArrayList<>();
            for (int i = 0; i < lines.size(); i++) {
                String line = lines.get(i).asText();
                marked.add(line + " - " + suffix(line, statuses.get(beanIds.get(i)), label));
            }
            // Active first: the budget halves lists from the end (Apollo AQ-018).
            marked.sort(Comparator.comparingInt(ProfileActivation::rank));
            lines.removeAll();
            marked.forEach(text -> lines.add(TextNode.valueOf(text)));
        }
    }

    private static String suffix(String line, ConditionEvaluator.Status status, String label) {
        if (OTHER_MODULE.matcher(line).find())
            return "other module: in an application assembling both, not in this module's own context";
        if (status == null) return "depends on conditions the index does not hold";
        return switch (status.activity()) {
            case ACTIVE -> "active under " + label;
            case INACTIVE -> "inactive under " + label + ": " + status.reason();
            case DEPENDS -> "depends on " + status.reason();
        };
    }

    private static int rank(String line) {
        if (line.contains(" - active under ")) return 0;
        if (line.contains(" - depends on ")) return 1;
        if (line.contains(" - inactive under ")) return 2;
        return 3;
    }

    private static Set<String> modules(ReadQueryContext db, String module) {
        Set<String> modules = new LinkedHashSet<>();
        if (module != null) modules.add(module);
        for (var row : db.index.findAllModuleClasspath()) modules.add(row.applicationModule());
        return modules;
    }
}

package org.treblereel.mcp.mcp.spring;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.treblereel.mcp.core.Json;
import org.treblereel.mcp.db.ReadQueryContext;
import org.treblereel.mcp.model.BeanRecord;
import org.treblereel.mcp.model.ClassRecord;

/**
 * Writes {@link ConditionEvaluator} statuses into tool answers when active profiles are given.
 * Apollo: Codex read source after 94% of list_injection_points answers that showed profiled
 * candidates without saying which one those profiles activate.
 */
public final class ProfileAnnotations {

    private ProfileAnnotations() {}

    /**
     * Marks each injection point's candidates active/because and resolves a point whose only active
     * candidate leaves nothing depending; {@code module} is the injecting bean's module.
     */
    public static void injectionPoints(
            ReadQueryContext db, ObjectNode root, ActiveProfiles profiles, String module) {
        if (profiles.isEmpty() || !(root.get("injection_points") instanceof ArrayNode points))
            return;
        List<String> expanded = profiles.expanded(db, module);
        root.set("active_profiles", Json.MAPPER.valueToTree(expanded));
        for (JsonNode node : points) {
            if (!(node instanceof ObjectNode point)
                    || !(point.path("resolution_trace").path("candidates")
                            instanceof ArrayNode candidates)) continue;
            List<Integer> ids = new ArrayList<>();
            for (JsonNode candidate : candidates)
                if (candidate.path("bean_id").isInt()
                        && !"excluded".equals(candidate.path("disposition").asText()))
                    ids.add(candidate.path("bean_id").asInt());
            if (ids.isEmpty()) continue;
            Map<Integer, BeanRecord> beans = db.beans.findBeansByIds(ids);
            Map<Integer, ConditionEvaluator.Status> statuses =
                    ConditionEvaluator.evaluate(
                            db, new ArrayList<>(beans.values()), module, expanded);
            Integer only = null;
            boolean depends = false;
            int active = 0;
            for (JsonNode candidate : candidates) {
                var status = statuses.get(candidate.path("bean_id").asInt(-1));
                if (status == null || !(candidate instanceof ObjectNode target)) continue;
                ConditionEvaluator.put(target, status);
                if (status.activity() == ConditionEvaluator.Activity.ACTIVE) {
                    active++;
                    only = candidate.path("bean_id").asInt();
                }
                depends |= status.activity() == ConditionEvaluator.Activity.DEPENDS;
            }
            if (active == 1 && !depends) {
                point.put("resolution", "resolved");
                point.put("resolved_to", label(db, beans.get(only)));
                point.set("resolved_for_profiles", Json.MAPPER.valueToTree(expanded));
            }
        }
    }

    static String label(ReadQueryContext db, BeanRecord bean) {
        int owner = bean.declaringClassId() != null ? bean.declaringClassId() : bean.classId();
        String cls = db.symbols.findClassById(owner).map(ClassRecord::className).orElse("?");
        return cls + (bean.memberName() == null ? "" : "#" + bean.memberName());
    }
}

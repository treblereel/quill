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

    /**
     * Marks list_beans rows: in {@code module} when given, otherwise in every application module
     * that sees the bean, with {@code active_by_module} when those answers differ.
     */
    public static void beanRows(
            ReadQueryContext db,
            ObjectNode root,
            List<ObjectNode> nodes,
            List<BeanRecord> beans,
            ActiveProfiles profiles,
            String module) {
        if (profiles.isEmpty() || beans.isEmpty()) return;
        if (module != null) {
            List<String> expanded = profiles.expanded(db, module);
            root.set("active_profiles", Json.MAPPER.valueToTree(expanded));
            var statuses = ConditionEvaluator.evaluate(db, beans, module, expanded);
            for (int i = 0; i < nodes.size(); i++)
                ConditionEvaluator.put(nodes.get(i), statuses.get(beans.get(i).id()));
            return;
        }
        root.set("active_profiles", Json.MAPPER.valueToTree(profiles.declared(null)));
        var perBean = ConditionEvaluator.evaluateAcrossApplications(db, beans, profiles);
        for (int i = 0; i < nodes.size(); i++)
            putActivity(nodes.get(i), perBean.get(beans.get(i).id()));
    }

    /** Marks each get_context symbol's Spring bean section. */
    public static void contextBeans(
            ReadQueryContext db, ObjectNode context, ActiveProfiles profiles) {
        if (profiles.isEmpty() || !(context.get("contexts") instanceof ArrayNode contexts)) return;
        boolean any = false;
        for (JsonNode entry : contexts) {
            JsonNode symbol = entry.path("symbol");
            if (!(symbol.get("bean") instanceof ObjectNode beanNode)) continue;
            var cls = db.symbols.findClassByName(symbol.path("class").asText()).orElse(null);
            if (cls == null) continue;
            var bean = db.beans.findBeanByClassId(cls.id()).orElse(null);
            if (bean == null || !BeanRecord.SPRING.equals(bean.framework())) continue;
            var perBean =
                    ConditionEvaluator.evaluateAcrossApplications(db, List.of(bean), profiles);
            putActivity(beanNode, perBean.get(bean.id()));
            any = true;
        }
        if (any) context.set("active_profiles", Json.MAPPER.valueToTree(profiles.declared(null)));
    }

    private static void putActivity(
            ObjectNode node, Map<String, ConditionEvaluator.Status> perModule) {
        if (perModule == null || perModule.isEmpty()) return;
        var distinct = new java.util.LinkedHashSet<>(perModule.values());
        if (distinct.size() == 1) {
            ConditionEvaluator.put(node, distinct.iterator().next());
            return;
        }
        ObjectNode byModule = node.putObject("active_by_module");
        perModule.forEach(
                (module, status) -> ConditionEvaluator.put(byModule.putObject(module), status));
    }

    static String label(ReadQueryContext db, BeanRecord bean) {
        int owner = bean.declaringClassId() != null ? bean.declaringClassId() : bean.classId();
        String cls = db.symbols.findClassById(owner).map(ClassRecord::className).orElse("?");
        return cls + (bean.memberName() == null ? "" : "#" + bean.memberName());
    }
}

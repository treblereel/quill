package org.treblereel.mcp.mcp.spring;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import org.treblereel.mcp.core.Json;
import org.treblereel.mcp.db.ReadQueryContext;
import org.treblereel.mcp.diagnostics.QuillLog;
import org.treblereel.mcp.model.BeanRecord;
import org.treblereel.mcp.model.ClassRecord;

/**
 * Writes {@link ConditionEvaluator} statuses into tool answers when active profiles are given.
 * Apollo: Codex read source after 94% of list_injection_points answers that showed profiled
 * candidates without saying which one those profiles activate. Failures leave the answer as it was.
 */
public final class ProfileAnnotations {

    private ProfileAnnotations() {}

    /**
     * Marks each injection point's candidates; an ambiguous point whose only active candidate
     * leaves nothing depending or unknown becomes resolved, and a resolved point whose bean is not
     * active says so. {@code module} is the injecting bean's module.
     */
    public static void injectionPoints(
            ReadQueryContext db, ObjectNode root, ActiveProfiles profiles, String module) {
        if (profiles.isEmpty() || !(root.get("injection_points") instanceof ArrayNode points))
            return;
        try {
            List<String> shown = shownProfiles(db, module, profiles);
            root.set("active_profiles", Json.MAPPER.valueToTree(shown));
            for (JsonNode node : points)
                if (node instanceof ObjectNode point) point(db, point, profiles, module, shown);
        } catch (Exception unreadable) {
            QuillLog.swallowed(unreadable);
        }
    }

    private static void point(
            ReadQueryContext db,
            ObjectNode point,
            ActiveProfiles profiles,
            String module,
            List<String> shown) {
        if (!(point.path("resolution_trace").path("candidates") instanceof ArrayNode candidates))
            return;
        List<Integer> ids = new ArrayList<>();
        boolean unknown = false;
        for (JsonNode candidate : candidates) {
            if ("excluded".equals(candidate.path("disposition").asText())) continue;
            if (candidate.path("bean_id").isInt()) ids.add(candidate.path("bean_id").asInt());
            else unknown = true;
        }
        if (ids.isEmpty()) return;
        Map<Integer, BeanRecord> beans = db.beans.findBeansByIds(ids);
        unknown |= beans.size() < ids.size();
        var statuses =
                ConditionEvaluator.evaluateForModule(
                        db, new ArrayList<>(beans.values()), module, profiles);
        Integer only = null;
        int active = 0;
        boolean depends = unknown;
        ConditionEvaluator.Status resolvedStatus = null;
        for (JsonNode candidate : candidates) {
            var status = statuses.get(candidate.path("bean_id").asInt(-1));
            if (status == null || !(candidate instanceof ObjectNode target)) continue;
            ConditionEvaluator.put(target, status);
            if (status.activity() == ConditionEvaluator.Activity.ACTIVE) {
                active++;
                only = candidate.path("bean_id").asInt();
            }
            depends |= status.activity() == ConditionEvaluator.Activity.DEPENDS;
            if (candidate.path("class").asText().equals(point.path("resolved_to").asText(null))
                    && candidate
                            .path("member")
                            .asText("")
                            .equals(point.path("resolved_member").asText("")))
                resolvedStatus = status;
        }
        String resolution = point.path("resolution").asText();
        if ("ambiguous".equals(resolution) && active == 1 && !depends) {
            BeanRecord bean = beans.get(only);
            point.put("resolution", "resolved");
            point.put("resolved_to", className(db, bean));
            if (bean.memberName() != null) point.put("resolved_member", bean.memberName());
            point.set("resolved_for_profiles", Json.MAPPER.valueToTree(shown));
        } else if ("resolved".equals(resolution)
                && resolvedStatus != null
                && resolvedStatus.activity() != ConditionEvaluator.Activity.ACTIVE) {
            ObjectNode flag = Json.MAPPER.createObjectNode();
            ConditionEvaluator.put(flag, resolvedStatus);
            point.set("resolved_bean_active", flag.get("active"));
            point.set(
                    flag.has("because") ? "resolved_bean_because" : "resolved_bean_depends_on",
                    flag.has("because") ? flag.get("because") : flag.get("depends_on"));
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
        try {
            if (module != null) {
                root.set(
                        "active_profiles",
                        Json.MAPPER.valueToTree(shownProfiles(db, module, profiles)));
                var statuses = ConditionEvaluator.evaluateForModule(db, beans, module, profiles);
                for (int i = 0; i < nodes.size(); i++)
                    ConditionEvaluator.put(nodes.get(i), statuses.get(beans.get(i).id()));
                return;
            }
            root.set("active_profiles", Json.MAPPER.valueToTree(profiles.declared(null)));
            var perBean = ConditionEvaluator.evaluateAcrossApplications(db, beans, profiles);
            for (int i = 0; i < nodes.size(); i++)
                putActivity(nodes.get(i), perBean.get(beans.get(i).id()));
        } catch (Exception unreadable) {
            QuillLog.swallowed(unreadable);
        }
    }

    /** Marks each get_context symbol's Spring bean section. */
    public static void contextBeans(
            ReadQueryContext db, ObjectNode context, ActiveProfiles profiles) {
        if (profiles.isEmpty() || !(context.get("contexts") instanceof ArrayNode contexts)) return;
        try {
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
            if (any)
                context.set("active_profiles", Json.MAPPER.valueToTree(profiles.declared(null)));
        } catch (Exception unreadable) {
            QuillLog.swallowed(unreadable);
        }
    }

    /** The module's expanded profiles, or the declared ones when it is a library module. */
    public static List<String> shownProfiles(
            ReadQueryContext db, String module, ActiveProfiles profiles) {
        List<String> expanded = profiles.expanded(db, module);
        return expanded.isEmpty() ? profiles.declared(module) : expanded;
    }

    private static void putActivity(
            ObjectNode node, Map<String, ConditionEvaluator.Status> perModule) {
        if (perModule == null || perModule.isEmpty()) return;
        var distinct = new LinkedHashSet<>(perModule.values());
        if (distinct.size() == 1) {
            ConditionEvaluator.put(node, distinct.iterator().next());
            return;
        }
        ObjectNode byModule = node.putObject("active_by_module");
        perModule.forEach(
                (module, status) -> ConditionEvaluator.put(byModule.putObject(module), status));
    }

    private static String className(ReadQueryContext db, BeanRecord bean) {
        int owner = bean.declaringClassId() != null ? bean.declaringClassId() : bean.classId();
        return db.symbols.findClassById(owner).map(ClassRecord::className).orElse("?");
    }
}

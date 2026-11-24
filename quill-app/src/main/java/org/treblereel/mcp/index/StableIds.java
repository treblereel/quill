package org.treblereel.mcp.index;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.treblereel.mcp.core.Json;
import org.treblereel.mcp.db.QuillDatabase;
import org.treblereel.mcp.diagnostics.QuillLog;
import org.treblereel.mcp.model.BeanRecord;
import org.treblereel.mcp.model.ClassRecord;
import org.treblereel.mcp.model.DependencyRecord;
import org.treblereel.mcp.model.InjectionPointRecord;
import org.treblereel.mcp.model.ResolutionTrace;

/**
 * Ids of classes, beans and injection points kept from the incremental base generation, so one
 * added class no longer renumbers every later row and the row delta stays the size of the change.
 * Rows are matched by name: a class by its name (unique in an index; the source set is not known
 * yet when classes are numbered), a bean by its class, kind, producer member and types, an
 * injection point by its bean, kind, member, type and position among equal ones. New rows get ids
 * above the base's highest; an id whose row is gone is not handed out again. Without a base, ids
 * run 1..N in encounter order, as before.
 */
final class StableIds {

    private static final ObjectMapper JSON = Json.MAPPER;

    private final Map<String, Integer> classes;
    private final Map<String, Integer> beans;
    private final Map<String, Integer> injectionPoints;
    private final Map<String, Integer> files;
    private int nextClass;
    private int nextBean;
    private int nextInjectionPoint;

    private StableIds(
            Map<String, Integer> classes,
            Map<String, Integer> beans,
            Map<String, Integer> injectionPoints,
            Map<String, Integer> files) {
        this.classes = classes;
        this.files = files;
        this.beans = beans;
        this.injectionPoints = injectionPoints;
        nextClass = max(classes) + 1;
        nextBean = max(beans) + 1;
        nextInjectionPoint = max(injectionPoints) + 1;
    }

    /** Fresh preparation: ids 1..N in encounter order. */
    static StableIds none() {
        return new StableIds(new HashMap<>(), new HashMap<>(), new HashMap<>(), Map.of());
    }

    static StableIds of(
            Map<String, Integer> classes,
            Map<String, Integer> beans,
            Map<String, Integer> injectionPoints) {
        return new StableIds(
                new HashMap<>(classes),
                new HashMap<>(beans),
                new HashMap<>(injectionPoints),
                Map.of());
    }

    /** The ids of {@code base}; none() when it is absent or unreadable. */
    static StableIds read(Path base) {
        if (base == null) return none();
        try {
            return QuillDatabase.open(base)
                    .withHandle(
                            handle -> {
                                Map<Integer, String> classKeys = new HashMap<>();
                                Map<String, Integer> classes = new HashMap<>();
                                handle.createQuery("SELECT id, class_name FROM classes")
                                        .map(
                                                (rs, ctx) -> {
                                                    String key =
                                                            classKey(rs.getString("class_name"));
                                                    classKeys.put(rs.getInt("id"), key);
                                                    classes.put(key, rs.getInt("id"));
                                                    return null;
                                                })
                                        .list();
                                Map<Integer, String> beanKeys = new HashMap<>();
                                Map<String, Integer> beans = new HashMap<>();
                                Map<String, Integer> seenBeans = new HashMap<>();
                                handle.createQuery(
                                                "SELECT id, class_id, kind, declaring_class_id,"
                                                        + " member_name, bean_types FROM beans"
                                                        + " ORDER BY id")
                                        .map(
                                                (rs, ctx) -> {
                                                    String base0 =
                                                            beanBase(
                                                                    classKeys.get(
                                                                            rs.getInt("class_id")),
                                                                    rs.getString("kind"),
                                                                    classKeys.get(
                                                                            (Integer)
                                                                                    rs.getObject(
                                                                                            "declaring_class_id")),
                                                                    rs.getString("member_name"),
                                                                    types(
                                                                            rs.getString(
                                                                                    "bean_types")));
                                                    String key = ordinal(seenBeans, base0);
                                                    beanKeys.put(rs.getInt("id"), key);
                                                    beans.put(key, rs.getInt("id"));
                                                    return null;
                                                })
                                        .list();
                                Map<String, Integer> points = new HashMap<>();
                                Map<String, Integer> seenPoints = new HashMap<>();
                                handle.createQuery(
                                                "SELECT id, bean_id, kind, field_name, target_type"
                                                        + " FROM injection_points ORDER BY id")
                                        .map(
                                                (rs, ctx) -> {
                                                    String key =
                                                            ordinal(
                                                                    seenPoints,
                                                                    pointBase(
                                                                            beanKeys.get(
                                                                                    rs.getInt(
                                                                                            "bean_id")),
                                                                            rs.getString("kind"),
                                                                            rs.getString(
                                                                                    "field_name"),
                                                                            rs.getString(
                                                                                    "target_type")));
                                                    points.put(key, rs.getInt("id"));
                                                    return null;
                                                })
                                        .list();
                                Map<String, Integer> files = new HashMap<>();
                                handle.createQuery("SELECT id, project_path FROM files")
                                        .map(
                                                (rs, ctx) ->
                                                        files.put(
                                                                rs.getString("project_path"),
                                                                rs.getInt("id")))
                                        .list();
                                return new StableIds(classes, beans, points, files);
                            });
        } catch (RuntimeException unreadable) {
            QuillLog.swallowed(unreadable);
            return none();
        }
    }

    /** File ids of the base by project path, for FileInventory to keep. */
    Map<String, Integer> fileIds() {
        return Map.copyOf(files);
    }

    /** The class's id: the base's for a known class, else the next unused one. */
    int classId(String className) {
        return classes.computeIfAbsent(classKey(className), key -> nextClass++);
    }

    /** Classes in scan order with their stable ids. */
    List<ClassRecord> number(List<ClassRecord> scanned) {
        List<ClassRecord> numbered = new ArrayList<>(scanned.size());
        for (ClassRecord cls : scanned) numbered.add(cls.withId(classId(cls.className())));
        return numbered;
    }

    /**
     * The resolution with stable bean and injection-point ids; every reference to them (owner,
     * resolved bean, trace candidates, dependencies) follows.
     */
    ProjectInitializer.PersistedResolution number(
            ProjectInitializer.PersistedResolution resolution, Map<Integer, String> classKeys) {
        Map<Integer, Integer> beanIds = new HashMap<>();
        Map<Integer, String> beanKeys = new HashMap<>();
        Map<String, Integer> seenBeans = new HashMap<>();
        List<BeanRecord> beanRows = new ArrayList<>();
        for (BeanRecord bean : resolution.beans()) {
            String key =
                    ordinal(
                            seenBeans,
                            beanBase(
                                    classKeys.get(bean.classId()),
                                    bean.kind(),
                                    bean.declaringClassId() == null
                                            ? null
                                            : classKeys.get(bean.declaringClassId()),
                                    bean.memberName(),
                                    String.join(",", bean.beanTypes())));
            int id = beans.computeIfAbsent(key, k -> nextBean++);
            beanIds.put(bean.id(), id);
            beanKeys.put(id, key);
            beanRows.add(
                    new BeanRecord(
                            id,
                            bean.classId(),
                            bean.kind(),
                            bean.scope(),
                            bean.qualifiers(),
                            bean.stereotypes(),
                            bean.isAlternative(),
                            bean.isDefault(),
                            bean.priority(),
                            bean.profiles(),
                            bean.declaringClassId(),
                            bean.memberName(),
                            bean.beanTypes(),
                            bean.framework()));
        }
        Map<Integer, Integer> pointIds = new HashMap<>();
        Map<String, Integer> seenPoints = new HashMap<>();
        List<InjectionPointRecord> pointRows = new ArrayList<>();
        for (InjectionPointRecord point : resolution.injectionPoints()) {
            int owner = beanIds.get(point.beanId());
            String key =
                    ordinal(
                            seenPoints,
                            pointBase(
                                    beanKeys.get(owner),
                                    point.kind(),
                                    point.fieldName(),
                                    point.targetType()));
            int id = injectionPoints.computeIfAbsent(key, k -> nextInjectionPoint++);
            pointIds.put(point.id(), id);
            ResolutionTrace trace = point.resolutionTrace();
            pointRows.add(
                    new InjectionPointRecord(
                            id,
                            owner,
                            point.kind(),
                            point.targetType(),
                            point.qualifiers(),
                            point.fieldName(),
                            point.resolvedBeanId() == null
                                    ? null
                                    : beanIds.get(point.resolvedBeanId()),
                            point.resolutionStatus(),
                            point.resolutionStrategy(),
                            point.resolutionReason(),
                            point.resolutionConfidence(),
                            point.limitations(),
                            new ResolutionTrace(
                                    trace.candidates().stream()
                                            .map(
                                                    candidate ->
                                                            candidate.withBeanIds(
                                                                    candidate.beanId() == null
                                                                            ? null
                                                                            : beanIds.get(
                                                                                    candidate
                                                                                            .beanId()),
                                                                    candidate.relatedBeanId()
                                                                                    == null
                                                                            ? null
                                                                            : beanIds.get(
                                                                                    candidate
                                                                                            .relatedBeanId())))
                                            .toList(),
                                    trace.appliedRules(),
                                    trace.unsupportedRules())));
        }
        List<DependencyRecord> dependencies =
                resolution.dependencies().stream()
                        .map(
                                dependency ->
                                        new DependencyRecord(
                                                dependency.fromClassId(),
                                                dependency.toClassId(),
                                                dependency.kind(),
                                                dependency.injectionPointId() == null
                                                        ? null
                                                        : pointIds.get(
                                                                dependency.injectionPointId()),
                                                dependency.occurrenceCount(),
                                                dependency.evidenceLines()))
                        .toList();
        return new ProjectInitializer.PersistedResolution(
                List.copyOf(beanRows), List.copyOf(pointRows), dependencies);
    }

    static String classKey(String className) {
        return className;
    }

    private static String beanBase(
            String classKey, String kind, String declaringKey, String member, String types) {
        return String.join(
                "\u0001",
                String.valueOf(classKey),
                kind,
                String.valueOf(declaringKey),
                String.valueOf(member),
                types);
    }

    private static String pointBase(String beanKey, String kind, String field, String type) {
        return String.join("\u0001", String.valueOf(beanKey), kind, String.valueOf(field), type);
    }

    /** The key with its position among equal keys, so twins keep apart and keep their ids. */
    private static String ordinal(Map<String, Integer> seen, String base) {
        int position = seen.merge(base, 1, Integer::sum) - 1;
        return base + "\u0002" + position;
    }

    private static String types(String json) {
        if (json == null || json.isBlank()) return "";
        try {
            List<String> values = new ArrayList<>();
            JSON.readTree(json).forEach(node -> values.add(node.asText()));
            return String.join(",", values);
        } catch (Exception unreadable) {
            return json;
        }
    }

    private static int max(Map<String, Integer> ids) {
        return ids.values().stream().mapToInt(Integer::intValue).max().orElse(0);
    }
}

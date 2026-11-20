package org.treblereel.mcp.mcp.spring;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;
import org.treblereel.mcp.core.Json;
import org.treblereel.mcp.db.ReadQueryContext;
import org.treblereel.mcp.diagnostics.QuillLog;
import org.treblereel.mcp.model.BeanRecord;
import org.treblereel.mcp.model.ClassMemberRecord;
import org.treblereel.mcp.model.ClassRecord;

/**
 * Which Spring bean candidates are registered under given active profiles, and why:
 * {@code @Profile} expressions (class and method levels ANDed), {@code @ConditionalOnProperty}
 * against the configuration, then {@code @ConditionalOnMissingBean} among the beans of the same
 * type. What the index cannot decide is DEPENDS, naming what it depends on; a wrong "active" is
 * worse than that.
 */
public final class ConditionEvaluator {

    public enum Activity {
        ACTIVE,
        INACTIVE,
        DEPENDS
    }

    /** {@code reason} is the "because" for ACTIVE/INACTIVE and the "depends on" for DEPENDS. */
    public record Status(Activity activity, String reason) {}

    private static final String PROFILE = "org.springframework.context.annotation.Profile";
    private static final String CONDITIONAL = "org.springframework.context.annotation.Conditional";
    private static final String ON_PROPERTY =
            "org.springframework.boot.autoconfigure.condition.ConditionalOnProperty";
    private static final String ON_MISSING_BEAN =
            "org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean";
    private static final Pattern SENSITIVE =
            Pattern.compile("password|secret|token|key|credential", Pattern.CASE_INSENSITIVE);

    private record Annotation(String name, Map<String, Object> values) {}

    private record Single(Status status, boolean missingBean) {}

    private ConditionEvaluator() {}

    /** Statuses of a group of candidates in one module, keyed by bean id. */
    public static Map<Integer, Status> evaluate(
            ReadQueryContext db,
            List<BeanRecord> candidates,
            String module,
            List<String> expandedProfiles) {
        return evaluate(db, candidates, module, expandedProfiles, null);
    }

    /**
     * As above; {@code unsettled} names profile configuration that could not be read (a group), so
     * any decision that rests on @Profile depends on it.
     */
    public static Map<Integer, Status> evaluate(
            ReadQueryContext db,
            List<BeanRecord> candidates,
            String module,
            List<String> expandedProfiles,
            String unsettled) {
        Map<Integer, Status> result = new LinkedHashMap<>();
        try {
            List<BeanRecord> group = new ArrayList<>(candidates);
            group.addAll(sameTypeBeans(db, candidates));
            Map<Integer, Single> singles = new LinkedHashMap<>();
            for (BeanRecord bean : group)
                singles.put(bean.id(), single(db, bean, module, expandedProfiles, unsettled));
            for (BeanRecord bean : candidates) {
                Single own = singles.get(bean.id());
                Status status = own.status();
                if (own.missingBean() && status.activity() == Activity.ACTIVE)
                    status = missingBean(db, bean, group, singles);
                result.put(bean.id(), status);
            }
        } catch (Exception unreadable) {
            QuillLog.swallowed(unreadable);
            for (BeanRecord bean : candidates)
                result.put(
                        bean.id(),
                        new Status(Activity.DEPENDS, "conditions unreadable from the index"));
        }
        return result;
    }

    /**
     * Statuses for candidates injected in {@code module}: evaluated there when it is an application
     * (or no application sees it), otherwise in each application whose classpath sees it, which
     * must agree for a definite answer.
     */
    public static Map<Integer, Status> evaluateForModule(
            ReadQueryContext db,
            List<BeanRecord> candidates,
            String module,
            ActiveProfiles profiles) {
        Map<Integer, Status> result = new LinkedHashMap<>();
        try {
            List<String> applications = applicationsSeeing(db, module);
            if (applications.isEmpty()) {
                var expansion = profiles.expand(db, module);
                return evaluate(
                        db, candidates, module, expansion.profiles(), expansion.unsettled());
            }
            Map<String, Map<Integer, Status>> byApplication = new LinkedHashMap<>();
            for (String application : applications) {
                var expansion = profiles.expand(db, application);
                byApplication.put(
                        application,
                        evaluate(
                                db,
                                candidates,
                                application,
                                expansion.profiles(),
                                expansion.unsettled()));
            }
            for (BeanRecord bean : candidates) {
                Set<Status> distinct = new LinkedHashSet<>();
                List<String> parts = new ArrayList<>();
                byApplication.forEach(
                        (application, statuses) -> {
                            Status status = statuses.get(bean.id());
                            distinct.add(status);
                            parts.add(
                                    application
                                            + " "
                                            + status.activity().name().toLowerCase()
                                            + " ("
                                            + status.reason()
                                            + ")");
                        });
                result.put(
                        bean.id(),
                        distinct.size() == 1
                                ? distinct.iterator().next()
                                : new Status(
                                        Activity.DEPENDS,
                                        "the application: " + String.join("; ", parts)));
            }
        } catch (Exception unreadable) {
            QuillLog.swallowed(unreadable);
            for (BeanRecord bean : candidates)
                result.put(
                        bean.id(),
                        new Status(Activity.DEPENDS, "conditions unreadable from the index"));
        }
        return result;
    }

    /**
     * For beans without a given module: statuses in every application module whose classpath sees
     * the bean's module (or the bean's own module when none does), keyed by bean id then module.
     */
    public static Map<Integer, Map<String, Status>> evaluateAcrossApplications(
            ReadQueryContext db, List<BeanRecord> beans, ActiveProfiles profiles) {
        Map<Integer, Map<String, Status>> result = new LinkedHashMap<>();
        try {
            var classpath = db.index.findAllModuleClasspath();
            Map<String, Map<Integer, Status>> byApplication = new LinkedHashMap<>();
            for (BeanRecord bean : beans) {
                String beanModule = module(db, bean);
                Set<String> applications = new LinkedHashSet<>();
                for (var row : classpath)
                    if (Objects.equals(row.visibleModule(), beanModule))
                        applications.add(row.applicationModule());
                if (applications.isEmpty()) applications.add(beanModule);
                Map<String, Status> perModule = new LinkedHashMap<>();
                for (String application : applications) {
                    Map<Integer, Status> statuses =
                            byApplication.computeIfAbsent(
                                    application,
                                    app -> {
                                        var expansion = profiles.expand(db, app);
                                        return evaluate(
                                                db,
                                                beans,
                                                app,
                                                expansion.profiles(),
                                                expansion.unsettled());
                                    });
                    perModule.put(application, statuses.get(bean.id()));
                }
                result.put(bean.id(), perModule);
            }
        } catch (Exception unreadable) {
            QuillLog.swallowed(unreadable);
        }
        return result;
    }

    /**
     * Writes {@code active} (true, false or "depends") and {@code because} or {@code depends_on}.
     */
    public static void put(ObjectNode node, Status status) {
        if (status == null) return;
        switch (status.activity()) {
            case ACTIVE -> node.put("active", true).put("because", status.reason());
            case INACTIVE -> node.put("active", false).put("because", status.reason());
            case DEPENDS -> node.put("active", "depends").put("depends_on", status.reason());
        }
    }

    private static Single single(
            ReadQueryContext db,
            BeanRecord bean,
            String module,
            List<String> profiles,
            String unsettled) {
        try {
            if (!BeanRecord.SPRING.equals(bean.framework()))
                return new Single(
                        new Status(
                                Activity.DEPENDS,
                                "not a Spring bean; its conditions are not evaluated"),
                        false);
            String beanModule = module(db, bean);
            if (!visible(db, beanModule, module))
                return new Single(
                        new Status(Activity.INACTIVE, "other module " + beanModule), false);
            int owner = bean.declaringClassId() != null ? bean.declaringClassId() : bean.classId();
            List<Annotation> classLevel = classAnnotations(db, owner);
            List<Annotation> methodLevel =
                    bean.memberName() == null
                            ? List.of()
                            : memberAnnotations(db, owner, bean.memberName());
            Set<String> active = new HashSet<>(profiles);
            String label = profiles.isEmpty() ? "no active profile" : String.join(",", profiles);
            List<String> because = new ArrayList<>();
            List<String> depends = new ArrayList<>();
            boolean missingBean = false;

            List<List<String>> profileLevels = new ArrayList<>();
            Set<String> directNames = new HashSet<>();
            for (List<Annotation> level : List.of(classLevel, methodLevel))
                for (Annotation annotation : level)
                    if (PROFILE.equals(annotation.name())) {
                        List<String> values = strings(annotation.values().get("value"));
                        profileLevels.add(values);
                        for (String value : values)
                            directNames.addAll(ProfileExpression.names(value));
                    }
            // The index merges composed @Profile annotations of both levels into one list, losing
            // their level: decide it as one list only when no direct @Profile exists and at most
            // one
            // level carries a composed one; otherwise the bean depends on that composition.
            if (bean.profiles() != null && !directNames.containsAll(bean.profiles())) {
                int carrying =
                        (carriesProfile(db, classLevel) ? 1 : 0)
                                + (carriesProfile(db, methodLevel) ? 1 : 0);
                if (directNames.isEmpty() && carrying <= 1) profileLevels.add(bean.profiles());
                else
                    return new Single(
                            new Status(
                                    Activity.DEPENDS,
                                    "@Profile from a composed annotation ("
                                            + String.join(", ", bean.profiles())
                                            + ")"),
                            false);
            }
            for (List<String> values : profileLevels) {
                String shown = "@Profile(" + quoted(values) + ")";
                if (unsettled != null) {
                    depends.add(shown + " with profile configuration unread: " + unsettled);
                    continue;
                }
                try {
                    if (!ProfileExpression.matches(values, active))
                        return new Single(
                                new Status(Activity.INACTIVE, shown + " not active under " + label),
                                false);
                    because.add(shown + " active under " + label);
                } catch (IllegalArgumentException malformed) {
                    depends.add("malformed " + shown);
                }
            }

            for (Annotation annotation : concat(classLevel, methodLevel)) {
                String name = annotation.name();
                if (PROFILE.equals(name)) continue;
                if (ON_MISSING_BEAN.equals(name)) {
                    if (explicit(annotation.values()).isEmpty()) missingBean = true;
                    else
                        depends.add(
                                "@ConditionalOnMissingBean("
                                        + explicit(annotation.values())
                                        + ") checks other beans");
                    continue;
                }
                if (ON_PROPERTY.equals(name)) {
                    Status property = property(db, annotation.values(), module, profiles);
                    if (property.activity() == Activity.INACTIVE)
                        return new Single(property, false);
                    if (property.activity() == Activity.DEPENDS) depends.add(property.reason());
                    else because.add(property.reason());
                    continue;
                }
                String condition = condition(db, name);
                Map<String, Object> written = explicit(annotation.values());
                if (condition != null)
                    depends.add(condition + (written.isEmpty() ? "" : " " + written));
            }
            if (!depends.isEmpty())
                return new Single(
                        new Status(Activity.DEPENDS, String.join("; ", depends)), missingBean);
            return new Single(
                    new Status(
                            Activity.ACTIVE,
                            because.isEmpty()
                                    ? "no profile or condition"
                                    : String.join("; ", because)),
                    missingBean);
        } catch (Exception unreadable) {
            QuillLog.swallowed(unreadable);
            return new Single(
                    new Status(Activity.DEPENDS, "conditions unreadable from the index"), false);
        }
    }

    /**
     * @ConditionalOnMissingBean after the other conditions, among beans of the same type.
     */
    private static Status missingBean(
            ReadQueryContext db,
            BeanRecord bean,
            List<BeanRecord> group,
            Map<Integer, Single> singles) {
        List<String> ties = new ArrayList<>();
        List<String> maybe = new ArrayList<>();
        for (BeanRecord other : group) {
            if (other.id() == bean.id() || !sameType(bean, other)) continue;
            Single status = singles.get(other.id());
            if (status.status().activity() == Activity.ACTIVE && !status.missingBean())
                return new Status(
                        Activity.INACTIVE,
                        "another active bean of the type is registered: " + label(db, other));
            if (status.status().activity() == Activity.ACTIVE) ties.add(label(db, other));
            if (status.status().activity() == Activity.DEPENDS) maybe.add(label(db, other));
        }
        if (!maybe.isEmpty())
            return new Status(
                    Activity.DEPENDS, "whether " + String.join(" or ", maybe) + " is registered");
        if (!ties.isEmpty())
            return new Status(
                    Activity.DEPENDS,
                    "registration order: " + label(db, bean) + " or " + String.join(" or ", ties));
        return singles.get(bean.id()).status();
    }

    /**
     * Main-source Spring beans sharing a type with a candidate that are not candidates themselves.
     */
    private static List<BeanRecord> sameTypeBeans(
            ReadQueryContext db, List<BeanRecord> candidates) {
        Set<Integer> known = new HashSet<>();
        candidates.forEach(bean -> known.add(bean.id()));
        Set<String> types = new LinkedHashSet<>();
        for (BeanRecord bean : candidates)
            if (bean.beanTypes() != null) types.addAll(bean.beanTypes());
        List<BeanRecord> extra = new ArrayList<>();
        for (String type : types)
            for (BeanRecord other : db.beans.findBeans(Map.of("bean_type", type))) {
                if (!known.add(other.id()) || !BeanRecord.SPRING.equals(other.framework()))
                    continue;
                int owner =
                        other.declaringClassId() != null
                                ? other.declaringClassId()
                                : other.classId();
                boolean test =
                        db.symbols
                                .findClassById(owner)
                                .map(ClassRecord::inTestSourceSet)
                                .orElse(true);
                if (!test) extra.add(other);
            }
        return extra;
    }

    private static Status property(
            ReadQueryContext db, Map<String, Object> values, String module, List<String> profiles) {
        String prefix = strings(values.get("prefix")).stream().findFirst().orElse("").strip();
        while (prefix.endsWith(".")) prefix = prefix.substring(0, prefix.length() - 1);
        List<String> names = new ArrayList<>(strings(values.get("name")));
        names.addAll(strings(values.get("value")));
        String having = strings(values.get("havingValue")).stream().findFirst().orElse("");
        boolean matchIfMissing =
                strings(values.get("matchIfMissing")).stream()
                        .findFirst()
                        .map(Boolean::parseBoolean)
                        .orElse(false);
        if (names.isEmpty())
            return new Status(Activity.DEPENDS, "@ConditionalOnProperty without a name");
        List<String> because = new ArrayList<>();
        for (String raw : names) {
            String key = prefix.isBlank() ? raw : prefix + "." + raw;
            var lookup = SpringPropertyValues.value(db, module, key, profiles);
            boolean sensitive = SENSITIVE.matcher(key).find();
            switch (lookup.kind()) {
                case DEPENDS -> {
                    return new Status(Activity.DEPENDS, key + ": " + lookup.dependsOn());
                }
                case ABSENT -> {
                    if (!matchIfMissing)
                        return new Status(
                                Activity.INACTIVE, key + " not set, matchIfMissing=false");
                    because.add(key + " not set, matchIfMissing=true");
                }
                case PRESENT -> {
                    boolean matches =
                            having.isEmpty()
                                    ? !"false".equalsIgnoreCase(lookup.value())
                                    : having.equalsIgnoreCase(lookup.value());
                    String shown = sensitive ? key + " is set" : key + " = " + lookup.value();
                    if (!matches)
                        return new Status(
                                Activity.INACTIVE,
                                shown
                                        + ", needs "
                                        + (having.isEmpty() ? "a value other than false" : having));
                    because.add(shown);
                }
            }
        }
        return new Status(Activity.ACTIVE, String.join("; ", because));
    }

    /**
     * Why an annotation other than @Profile, @ConditionalOnProperty and @ConditionalOnMissingBean
     * makes the outcome depend on something, or null when it is no condition: a Spring Boot
     * condition, @Conditional, or a composed annotation carrying a condition or @Profile.
     */
    private static String condition(ReadQueryContext db, String name) {
        if (CONDITIONAL.equals(name) || simple(name).startsWith("Conditional"))
            return "condition " + simple(name) + " (not evaluated)";
        var type = db.symbols.findClassByName(name).orElse(null);
        if (type == null) return null;
        for (var row : db.symbols.findDirectClassAnnotationsByName(type.id())) {
            String carried = row.annotationName();
            if (CONDITIONAL.equals(carried))
                return "condition " + simple(name) + " (not evaluated)";
            if (simple(carried).startsWith("Conditional"))
                return "composed annotation "
                        + simple(name)
                        + " carrying @"
                        + simple(carried)
                        + " (not evaluated)";
        }
        return null;
    }

    private static boolean carriesProfile(ReadQueryContext db, List<Annotation> level) {
        for (Annotation annotation : level) {
            if (PROFILE.equals(annotation.name())) continue;
            var type = db.symbols.findClassByName(annotation.name()).orElse(null);
            if (type != null
                    && db.symbols.findDirectClassAnnotationsByName(type.id()).stream()
                            .anyMatch(row -> PROFILE.equals(row.annotationName()))) return true;
        }
        return false;
    }

    private static List<String> applicationsSeeing(ReadQueryContext db, String module) {
        if (module == null) return List.of();
        var classpath = db.index.findAllModuleClasspath();
        boolean application =
                classpath.stream().anyMatch(row -> module.equals(row.applicationModule()));
        if (application) return List.of();
        List<String> result = new ArrayList<>();
        for (var row : classpath)
            if (module.equals(row.visibleModule()) && !result.contains(row.applicationModule()))
                result.add(row.applicationModule());
        return result;
    }

    private static boolean visible(ReadQueryContext db, String beanModule, String module) {
        if (beanModule == null || module == null || beanModule.equals(module)) return true;
        return db.index.findVisibleModules(module).contains(beanModule);
    }

    private static String module(ReadQueryContext db, BeanRecord bean) {
        int owner = bean.declaringClassId() != null ? bean.declaringClassId() : bean.classId();
        return db.symbols.findClassById(owner).map(ClassRecord::module).orElse(null);
    }

    private static boolean sameType(BeanRecord a, BeanRecord b) {
        if (a.beanTypes() != null && b.beanTypes() != null)
            for (String type : a.beanTypes()) if (b.beanTypes().contains(type)) return true;
        return a.classId() == b.classId() && a.memberName() == null && b.memberName() == null;
    }

    private static String label(ReadQueryContext db, BeanRecord bean) {
        int owner = bean.declaringClassId() != null ? bean.declaringClassId() : bean.classId();
        String cls = db.symbols.findClassById(owner).map(ClassRecord::className).orElse("?");
        return simple(cls) + (bean.memberName() == null ? "" : "#" + bean.memberName());
    }

    private static List<Annotation> classAnnotations(ReadQueryContext db, int classId) {
        List<Annotation> result = new ArrayList<>();
        for (var row : db.symbols.findDirectClassAnnotationsByName(classId))
            result.add(new Annotation(row.annotationName(), parse(row.annotationValues())));
        return result;
    }

    private static List<Annotation> memberAnnotations(
            ReadQueryContext db, int classId, String member) {
        List<Annotation> result = new ArrayList<>();
        for (ClassMemberRecord record : db.symbols.findClassMembers(classId)) {
            if (!"METHOD".equals(record.kind()) || !member.equals(record.name())) continue;
            for (var annotation : record.annotationDetails())
                if (annotation.parameterIndex() == null)
                    result.add(new Annotation(annotation.annotationName(), annotation.values()));
        }
        return result;
    }

    private static Map<String, Object> parse(String json) {
        if (json == null || json.isBlank()) return Map.of();
        try {
            JsonNode node = Json.MAPPER.readTree(json);
            if (!node.isObject()) return Map.of();
            Map<String, Object> values = new LinkedHashMap<>();
            node.properties().forEach(entry -> values.put(entry.getKey(), entry.getValue()));
            return values;
        } catch (Exception unreadable) {
            QuillLog.swallowed(unreadable);
            return Map.of();
        }
    }

    /** The written attributes: neither the index's $defaults list nor empty values. */
    private static Map<String, Object> explicit(Map<String, Object> values) {
        Map<String, Object> written = new LinkedHashMap<>();
        values.forEach(
                (key, value) -> {
                    if (!key.startsWith("$") && !strings(value).isEmpty()) written.put(key, value);
                });
        return written;
    }

    private static List<String> strings(Object value) {
        List<String> result = new ArrayList<>();
        if (value == null) return result;
        if (value instanceof JsonNode node) {
            if (node.isArray()) node.forEach(item -> result.add(item.asText()));
            else if (!node.isNull()) result.add(node.asText());
        } else if (value instanceof Collection<?> items)
            items.forEach(item -> result.add(String.valueOf(item)));
        else if (value.getClass().isArray())
            for (Object item : (Object[]) value) result.add(String.valueOf(item));
        else result.add(String.valueOf(value));
        return result;
    }

    private static List<Annotation> concat(List<Annotation> a, List<Annotation> b) {
        List<Annotation> all = new ArrayList<>(a);
        all.addAll(b);
        return all;
    }

    private static String quoted(List<String> values) {
        return String.join(", ", values.stream().map(value -> "\"" + value + "\"").toList());
    }

    private static String simple(String name) {
        return name.substring(Math.max(name.lastIndexOf('.'), name.lastIndexOf('$')) + 1);
    }
}

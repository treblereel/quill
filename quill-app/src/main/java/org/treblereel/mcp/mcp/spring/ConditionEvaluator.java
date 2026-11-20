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
 * against the module's configuration, then {@code @ConditionalOnMissingBean} among the candidates
 * of the same type. What the index cannot decide is DEPENDS, naming what it depends on; a wrong
 * "active" is worse than that.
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
        Map<Integer, Single> singles = new LinkedHashMap<>();
        for (BeanRecord bean : candidates)
            singles.put(bean.id(), single(db, bean, module, expandedProfiles));
        Map<Integer, Status> result = new LinkedHashMap<>();
        for (BeanRecord bean : candidates) {
            Single own = singles.get(bean.id());
            Status status = own.status();
            if (own.missingBean() && status.activity() == Activity.ACTIVE)
                status = missingBean(db, bean, candidates, singles);
            result.put(bean.id(), status);
        }
        return result;
    }

    /**
     * For beans without a given module: statuses in every application module whose classpath sees
     * the bean's module (or the bean's own module when none does), keyed by bean id then module.
     */
    public static Map<Integer, Map<String, Status>> evaluateAcrossApplications(
            ReadQueryContext db, List<BeanRecord> beans, ActiveProfiles profiles) {
        var classpath = db.index.findAllModuleClasspath();
        Map<String, Map<Integer, Status>> byApplication = new LinkedHashMap<>();
        Map<Integer, Map<String, Status>> result = new LinkedHashMap<>();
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
                                app -> evaluate(db, beans, app, profiles.expanded(db, app)));
                perModule.put(application, statuses.get(bean.id()));
            }
            result.put(bean.id(), perModule);
        }
        return result;
    }

    /**
     * Writes {@code active} (true, false or "depends") and {@code because} or {@code depends_on}.
     */
    public static void put(ObjectNode node, Status status) {
        switch (status.activity()) {
            case ACTIVE -> node.put("active", true).put("because", status.reason());
            case INACTIVE -> node.put("active", false).put("because", status.reason());
            case DEPENDS -> node.put("active", "depends").put("depends_on", status.reason());
        }
    }

    private static Single single(
            ReadQueryContext db, BeanRecord bean, String module, List<String> profiles) {
        try {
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
            for (List<Annotation> level : List.of(classLevel, methodLevel))
                for (Annotation annotation : level)
                    if (PROFILE.equals(annotation.name()))
                        profileLevels.add(strings(annotation.values().get("value")));
            if (profileLevels.isEmpty() && bean.profiles() != null && !bean.profiles().isEmpty())
                profileLevels.add(bean.profiles());
            for (List<String> values : profileLevels) {
                String shown = "@Profile(" + quoted(values) + ")";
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
                    missingBean = true;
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
                if (condition(db, name))
                    depends.add(
                            "condition "
                                    + simple(name)
                                    + " (not evaluated)"
                                    + (annotation.values().isEmpty()
                                            ? ""
                                            : " " + annotation.values()));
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
     * @ConditionalOnMissingBean after the other conditions, among candidates of the same type.
     */
    private static Status missingBean(
            ReadQueryContext db,
            BeanRecord bean,
            List<BeanRecord> candidates,
            Map<Integer, Single> singles) {
        List<String> ties = new ArrayList<>();
        List<String> maybe = new ArrayList<>();
        for (BeanRecord other : candidates) {
            if (other.id() == bean.id() || !sameType(bean, other)) continue;
            Single status = singles.get(other.id());
            if (status.status().activity() == Activity.ACTIVE && !status.missingBean())
                return new Status(
                        Activity.INACTIVE,
                        "another active bean of the type is registered: " + label(db, other));
            if (status.status().activity() == Activity.ACTIVE) ties.add(label(db, other));
            if (status.status().activity() == Activity.DEPENDS && !status.missingBean())
                maybe.add(label(db, other));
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

    private static Status property(
            ReadQueryContext db, Map<String, Object> values, String module, List<String> profiles) {
        String prefix = strings(values.get("prefix")).stream().findFirst().orElse("");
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

    private static boolean condition(ReadQueryContext db, String name) {
        if (CONDITIONAL.equals(name) || simple(name).startsWith("Conditional")) return true;
        return db.symbols
                .findClassByName(name)
                .map(
                        type ->
                                db.symbols.findDirectClassAnnotationsByName(type.id()).stream()
                                        .anyMatch(row -> CONDITIONAL.equals(row.annotationName())))
                .orElse(false);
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

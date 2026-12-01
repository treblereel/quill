package org.treblereel.mcp.mcp.prefetch;

import com.fasterxml.jackson.databind.JsonNode;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import org.treblereel.mcp.core.Json;
import org.treblereel.mcp.db.ReadQueryContext;
import org.treblereel.mcp.diagnostics.QuillLog;
import org.treblereel.mcp.mcp.project.ProjectDependencyQueries;
import org.treblereel.mcp.model.BeanRecord;

/**
 * How Spring picks one of several candidates for an injection point, in the order of the
 * spring-beans version on the project's classpaths, applied to the point step by step. Apollo
 * AQ-013 (Codex): told only "ambiguous", Codex read DefaultListableBeanFactory and
 * QualifierAnnotationAutowireCandidateResolver from the spring-beans sources to learn it.
 *
 * <p>Spring 6.2 (DefaultListableBeanFactory#doResolveDependency, step 3) takes a bean whose name
 * equals the field or parameter name before comparing candidates, unless that bean is @Fallback or
 * another is @Primary; #determineAutowireCandidate then takes the single @Primary, else the single
 * candidate not @Fallback, then the highest @Priority, then the single default candidate. Before
 * 6.2 the order is @Primary, @Priority, then the name, with no @Fallback.
 */
final class SpringCandidateSelection {

    record Candidate(
            String label,
            List<String> beanNames,
            List<String> qualifiers,
            boolean primary,
            boolean fallback,
            boolean priority,
            boolean beanMethod) {}

    private static final String FALLBACK = "org.springframework.context.annotation.Fallback";
    private static final Set<String> PRIORITY =
            Set.of("jakarta.annotation.Priority", "javax.annotation.Priority");
    private static final Set<String> NO_QUALIFIER = Set.of("@Default", "@Any");

    private SpringCandidateSelection() {}

    /** The selection lines for an ambiguous Spring point with two or more candidates, else null. */
    static List<String> forPoint(ReadQueryContext db, String owner, String name, JsonNode point) {
        if (!"STATIC_SPRING".equals(point.path("resolution_strategy").asText())) return null;
        List<Candidate> candidates = new ArrayList<>();
        for (JsonNode traced : point.path("resolution_trace").path("candidates")) {
            if (!traced.path("bean_id").isNumber()
                    || !"eligible".equalsIgnoreCase(traced.path("disposition").asText())) continue;
            db.beans
                    .findBeanById(traced.path("bean_id").asInt())
                    .ifPresent(bean -> candidates.add(candidate(db, bean, traced)));
        }
        if (candidates.size() < 2) return null;
        String kind = point.path("kind").asText();
        List<String> pointQualifiers = new ArrayList<>();
        point.path("qualifiers").forEach(q -> pointQualifiers.add(q.asText()));
        pointQualifiers.removeIf(NO_QUALIFIER::contains);
        return lines(
                springVersions(db),
                dependencyName(db, owner, name, point),
                !kind.equals("FIELD"),
                pointQualifiers,
                candidates);
    }

    static List<String> lines(
            Set<String> versions,
            String dependencyName,
            boolean parameter,
            List<String> pointQualifiers,
            List<Candidate> candidates) {
        Boolean modern = modern(versions);
        boolean newer = !Boolean.FALSE.equals(modern);

        List<String> applied = new ArrayList<>();
        List<Candidate> kept = candidates;
        if (pointQualifiers.isEmpty())
            applied.add(
                    "no @Qualifier on the point: all " + candidates.size() + " candidates stay");
        else {
            kept =
                    candidates.stream()
                            .filter(c -> pointQualifiers.stream().allMatch(q -> matches(c, q)))
                            .toList();
            applied.add(
                    String.join(" ", pointQualifiers)
                            + " on the point keeps "
                            + kept.size()
                            + " of "
                            + candidates.size()
                            + (kept.isEmpty() ? "" : ": " + labels(kept)));
        }
        Candidate named = null;
        if (dependencyName == null) applied.add("the parameter name was not determined");
        else {
            for (Candidate candidate : kept)
                if (candidate.beanNames().contains(dependencyName)) named = candidate;
            Set<String> names = new LinkedHashSet<>();
            kept.forEach(c -> names.addAll(c.beanNames()));
            applied.add(
                    named == null
                            ? "name "
                                    + dependencyName
                                    + " equals no candidate's bean name ("
                                    + String.join(", ", names)
                                    + ")"
                            : "name "
                                    + dependencyName
                                    + " equals the bean name of "
                                    + named.label()
                                    + (parameter && !versions.isEmpty()
                                            ? " (Spring 6.1 and later read a parameter name only when compiled with javac -parameters)"
                                            : ""));
        }
        List<Candidate> primaries = kept.stream().filter(Candidate::primary).toList();
        List<Candidate> fallbacks = kept.stream().filter(Candidate::fallback).toList();
        List<Candidate> prioritized = kept.stream().filter(Candidate::priority).toList();
        applied.add("@Primary " + (primaries.isEmpty() ? "none" : labels(primaries)));
        if (newer) applied.add("@Fallback " + (fallbacks.isEmpty() ? "none" : labels(fallbacks)));
        boolean beanMethods = kept.stream().anyMatch(Candidate::beanMethod);
        applied.add(
                "@Priority on bean classes "
                        + (prioritized.isEmpty() ? "none" : labels(prioritized))
                        + (beanMethods ? " (a @Bean method's instance class is not known)" : ""));
        if (newer && beanMethods) applied.add("@Bean(defaultCandidate) not read");

        return List.of(
                rule(versions),
                "applied: " + String.join("; ", applied),
                "outcome: " + outcome(kept, named, primaries, fallbacks, prioritized, newer));
    }

    /** The selection order of the spring-beans version on the project's classpaths. */
    static String rule(ReadQueryContext db) {
        return rule(springVersions(db));
    }

    static String rule(Set<String> versions) {
        Boolean modern = modern(versions);
        String rule =
                Boolean.FALSE.equals(modern)
                        ? "a point @Qualifier keeps the candidates whose @Qualifier value or bean name equals it; then the single @Primary; "
                                + "then the highest @Priority of the bean's class; then the candidate whose bean name equals the field or "
                                + "parameter name; otherwise NoUniqueBeanDefinitionException at startup"
                        : "a point @Qualifier keeps the candidates whose @Qualifier value or bean name equals it; a candidate whose bean "
                                + "name equals the field or parameter name wins unless it is @Fallback or another is @Primary; then the single "
                                + "@Primary, else the single candidate not @Fallback; then the highest @Priority of the bean's class; then the "
                                + "single default candidate; otherwise NoUniqueBeanDefinitionException at startup";
        String source =
                versions.isEmpty()
                        ? "Spring version not found on the indexed classpaths; 6.2 and later, where earlier versions check "
                                + "the name after @Priority and have no @Fallback"
                        : modern == null
                                ? "Spring versions differ across modules ("
                                        + String.join(", ", versions)
                                        + "); 6.2 and later, where earlier versions check the name after @Priority and have no @Fallback"
                                : "Spring "
                                        + String.join(", ", versions)
                                        + (Boolean.TRUE.equals(modern)
                                                ? ", DefaultListableBeanFactory#doResolveDependency and #determineAutowireCandidate"
                                                : ", DefaultListableBeanFactory#determineAutowireCandidate");
        return "rule (" + source + "): " + rule;
    }

    private static String outcome(
            List<Candidate> kept,
            Candidate named,
            List<Candidate> primaries,
            List<Candidate> fallbacks,
            List<Candidate> prioritized,
            boolean newer) {
        if (kept.isEmpty()) return "no candidate matches the point's qualifiers";
        if (kept.size() == 1) return kept.getFirst().label() + ", the only candidate left";
        if (newer
                && named != null
                && !named.fallback()
                && primaries.stream().allMatch(named::equals))
            return named.label() + ", by the name";
        if (primaries.size() > 1) return "NoUniqueBeanDefinitionException: more than one @Primary";
        if (primaries.size() == 1) return primaries.getFirst().label() + ", the single @Primary";
        if (newer && !fallbacks.isEmpty() && kept.size() - fallbacks.size() == 1)
            return kept.stream().filter(c -> !c.fallback()).findFirst().orElseThrow().label()
                    + ", the single candidate not @Fallback";
        if (!prioritized.isEmpty())
            return "@Priority decides among " + labels(prioritized) + " (values not compared)";
        if (!newer && named != null) return named.label() + ", by the name";
        return "no step picks one: Spring starts only if registration (@Profile, conditions) leaves a single "
                + "candidate, else NoUniqueBeanDefinitionException";
    }

    private static boolean matches(Candidate candidate, String qualifier) {
        if (candidate.qualifiers().contains(qualifier)) return true;
        return qualifier.startsWith("@Qualifier(\"")
                && candidate.beanNames().contains(qualifier.substring(12, qualifier.length() - 2));
    }

    private static String labels(List<Candidate> candidates) {
        return String.join(", ", candidates.stream().map(Candidate::label).toList());
    }

    /** 6.2 or later for every version found; null when they disagree or none was found. */
    private static Boolean modern(Set<String> versions) {
        Set<Boolean> sides = new LinkedHashSet<>();
        for (String version : versions) {
            String[] parts = version.split("[.\\-]");
            try {
                int major = Integer.parseInt(parts[0]);
                int minor = parts.length > 1 ? Integer.parseInt(parts[1]) : 0;
                sides.add(major > 6 || (major == 6 && minor >= 2));
            } catch (NumberFormatException unparsed) {
                return null;
            }
        }
        return sides.size() == 1 ? sides.iterator().next() : null;
    }

    private static Set<String> springVersions(ReadQueryContext db) {
        Set<String> versions = new TreeSet<>();
        String projectRoot = db.index.getMetadata().get("project_root");
        if (projectRoot == null) return versions;
        try {
            for (Path jar : ProjectDependencyQueries.resolvedJars(db, Path.of(projectRoot))) {
                var coordinates = ProjectDependencyQueries.coordinates(jar);
                if ("spring-beans".equals(coordinates.artifact())
                        && coordinates.version() != null
                        && !coordinates.version().isBlank()) versions.add(coordinates.version());
            }
        } catch (Exception unavailable) {
            QuillLog.swallowed(unavailable);
        }
        return versions;
    }

    /**
     * The name Spring compares with bean names: a field's name, or the constructor parameter of the
     * point's type, named as asked or the only one of that type.
     */
    private static String dependencyName(
            ReadQueryContext db, String owner, String name, JsonNode point) {
        String kind = point.path("kind").asText();
        if (kind.equals("FIELD")) {
            String field = point.path("field").asText();
            return field.isEmpty() ? null : field.substring(field.lastIndexOf('.') + 1);
        }
        if (!kind.equals("CONSTRUCTOR_PARAM")) return null;
        String type = point.path("required_type").asText();
        var cls = db.symbols.findClassByName(owner);
        if (cls.isEmpty()) return null;
        Set<String> ofType = new LinkedHashSet<>();
        for (var member : db.symbols.findClassMembers(cls.get().id())) {
            if (!"CONSTRUCTOR".equals(member.kind())) continue;
            List<String> types = member.parameterTypes();
            List<String> names = member.parameterNames();
            if (names.size() != types.size()) continue;
            for (int i = 0; i < types.size(); i++)
                if (type.equals(types.get(i))) ofType.add(names.get(i));
        }
        if (ofType.contains(name)) return name;
        return ofType.size() == 1 ? ofType.iterator().next() : null;
    }

    private static Candidate candidate(ReadQueryContext db, BeanRecord bean, JsonNode traced) {
        String className = traced.path("class").asText();
        String member = traced.hasNonNull("member") ? traced.path("member").asText() : null;
        boolean beanMethod = member != null && !member.startsWith("synthetic:");
        String simple = className.substring(className.lastIndexOf('.') + 1);
        String label = beanMethod ? simple + "#" + member : simple;
        List<String> qualifiers = bean.qualifiers() == null ? List.of() : bean.qualifiers();
        int split = qualifiers.indexOf("@Default");
        List<String> explicit = new ArrayList<>();
        List<String> names = new ArrayList<>();
        for (int i = 0; i < qualifiers.size(); i++) {
            String qualifier = qualifiers.get(i);
            if (NO_QUALIFIER.contains(qualifier)) continue;
            if (split >= 0 && i > split && qualifier.startsWith("@Qualifier(\""))
                names.add(qualifier.substring(12, qualifier.length() - 2));
            else explicit.add(qualifier);
        }
        if (names.isEmpty()) {
            String nested = simple.substring(simple.lastIndexOf('$') + 1);
            names.add(
                    beanMethod
                            ? member
                            : nested.length() > 1
                                            && Character.isUpperCase(nested.charAt(0))
                                            && Character.isUpperCase(nested.charAt(1))
                                    ? nested
                                    : Character.toLowerCase(nested.charAt(0))
                                            + nested.substring(1));
        }
        List<String> classAnnotations =
                beanMethod ? List.of() : db.symbols.findDirectAnnotationNames(className);
        List<String> annotations = new ArrayList<>(classAnnotations);
        if (beanMethod) {
            try {
                for (JsonNode annotation :
                        Json.MAPPER.readTree(
                                db.symbols.findMemberAnnotations(className, member).orElse("[]")))
                    annotations.add(annotation.asText());
            } catch (Exception unreadable) {
                QuillLog.swallowed(unreadable);
            }
        }
        return new Candidate(
                label,
                names,
                explicit,
                bean.isAlternative(),
                annotations.contains(FALLBACK),
                classAnnotations.stream().anyMatch(PRIORITY::contains),
                beanMethod);
    }
}

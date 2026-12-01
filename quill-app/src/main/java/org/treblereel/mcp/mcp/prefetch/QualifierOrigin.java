package org.treblereel.mcp.mcp.prefetch;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import org.treblereel.mcp.core.Json;
import org.treblereel.mcp.db.ReadQueryContext;
import org.treblereel.mcp.diagnostics.QuillLog;
import org.treblereel.mcp.mcp.query.ExternalSymbolQueries;
import org.treblereel.mcp.mcp.support.BeanTerms;
import org.treblereel.mcp.model.BeanRecord;

/**
 * Which qualifiers of an injection point and of its candidate beans are written in source and which
 * the container implies, with the annotations each declares. Agents asked about explicit and
 * implicit qualifiers otherwise read both sources to tell them apart.
 */
final class QualifierOrigin {

    private static final ObjectMapper JSON = Json.MAPPER;
    private static final int MAX_CANDIDATES = 4;

    private QualifierOrigin() {}

    static List<String> lines(ReadQueryContext db, String owner, JsonNode point) {
        List<String> lines = new ArrayList<>();
        String member = point.path("field").asText(point.path("member").asText());
        // Every injection point carries @Inject; naming it says nothing.
        List<String> pointAnnotations =
                memberAnnotations(db, owner, member).stream()
                        .filter(
                                name ->
                                        !name.equals("jakarta.inject.Inject")
                                                && !name.equals("javax.inject.Inject"))
                        .toList();
        boolean spring = "STATIC_SPRING".equals(point.path("resolution_strategy").asText());
        String pointOrigin = origin(point.path("qualifiers"), pointAnnotations);
        // Spring has no implied qualifiers.
        if (spring) pointOrigin = pointOrigin.replaceFirst("; implied none", "");
        lines.add(owner + "#" + member + ": " + pointOrigin);
        Set<Integer> beans = new LinkedHashSet<>();
        for (JsonNode candidate : point.path("resolution_trace").path("candidates"))
            if (candidate.path("bean_id").isNumber()) beans.add(candidate.path("bean_id").asInt());
        if (beans.isEmpty()) db.beans.findResolvedBeanIds(owner, member).forEach(beans::add);
        int before = lines.size();
        boolean[] springBeans = {false};
        beans.stream()
                .limit(MAX_CANDIDATES)
                .forEach(id -> springBeans[0] |= candidate(db, id, lines));
        if (springBeans[0] && lines.size() > before) lines.add(SPRING_BEAN_NAMES);
        Set<String> withValues = new LinkedHashSet<>();
        for (JsonNode qualifier : point.path("qualifiers"))
            if (qualifier.asText().contains("("))
                withValues.add(qualifier.asText().replaceFirst("^@", "").replaceFirst("\\(.*", ""));
        for (String type : withValues) {
            String members = memberBinding(db, type);
            if (members != null) lines.add("@" + type + " members: " + members);
        }
        typeMatches(point, lines);
        return lines;
    }

    /**
     * CDI compares a qualifier's annotation type before its members. For each qualifier the point
     * declares by a qualified name, which traced candidates carry the same type, and which carry a
     * different type of the same simple name, the one mistake a simple-name reading cannot catch.
     */
    private static void typeMatches(JsonNode point, List<String> lines) {
        JsonNode candidates = point.path("resolution_trace").path("candidates");
        if (!candidates.isArray() || candidates.isEmpty()) return;
        Set<String> types = new LinkedHashSet<>();
        for (JsonNode qualifier : point.path("qualifiers")) {
            String type = typeOf(qualifier.asText());
            if (type.contains(".")) types.add(type);
        }
        for (String type : types) {
            String simple = type.substring(type.lastIndexOf('.') + 1);
            List<String> same = new ArrayList<>();
            List<String> other = new ArrayList<>();
            for (JsonNode candidate : candidates) {
                String label =
                        candidate.path("class").asText()
                                + (candidate.hasNonNull("member")
                                        ? "#" + candidate.path("member").asText()
                                        : "");
                String lookalike = null;
                boolean match = false;
                for (JsonNode qualifier : candidate.path("qualifiers")) {
                    String candidateType = typeOf(qualifier.asText());
                    if (candidateType.equals(type)) match = true;
                    else if (candidateType.endsWith("." + simple)) lookalike = candidateType;
                }
                if (match) same.add(label);
                else if (lookalike != null) other.add(label + " (@" + lookalike + ")");
            }
            lines.add(
                    "@"
                            + type
                            + " type: the same fully qualified annotation type on "
                            + same.size()
                            + " of "
                            + candidates.size()
                            + " candidates"
                            + (same.isEmpty() ? "" : " (" + String.join(", ", same) + ")")
                            + (other.isEmpty()
                                    ? ""
                                    : "; another type with the same simple name does not match: "
                                            + String.join(", ", other)));
        }
    }

    private static String typeOf(String qualifier) {
        return qualifier.replaceFirst("^@", "").replaceFirst("\\(.*", "");
    }

    private static final String NONBINDING = "jakarta.enterprise.util.Nonbinding";

    /**
     * Which members of a qualifier type the container compares: all but those marked @Nonbinding.
     * Read from the index for application annotations and from the jar for dependency ones.
     */
    static String memberBinding(ReadQueryContext db, String type) {
        List<String[]> members = new ArrayList<>();
        db.symbols
                .findMethodAnnotations(type)
                .forEach(
                        row ->
                                members.add(
                                        new String[] {
                                            String.valueOf(row.name()),
                                            String.valueOf(row.annotations()).contains(NONBINDING)
                                                    ? "nonbinding"
                                                    : "binding"
                                        }));
        if (members.isEmpty()) {
            String projectRoot = db.index.getMetadata().get("project_root");
            if (projectRoot == null) return null;
            try {
                JsonNode details =
                        new ExternalSymbolQueries()
                                .details(
                                        db,
                                        java.nio.file.Path.of(projectRoot),
                                        type,
                                        50,
                                        0,
                                        "summary");
                if (details.has("error_code")) return null;
                for (JsonNode member : details.path("members")) {
                    String signature = member.path("signature").asText();
                    if (!signature.contains("(") || signature.contains("<init>")) continue;
                    String name =
                            signature
                                    .substring(0, signature.indexOf('('))
                                    .replaceFirst(".*\\s", "");
                    members.add(
                            new String[] {
                                name,
                                member.path("annotations").toString().contains("Nonbinding")
                                        ? "nonbinding"
                                        : "binding"
                            });
                }
            } catch (Exception unreadable) {
                QuillLog.swallowed(unreadable);
                return null;
            }
        }
        if (members.isEmpty()) return null;
        List<String> compared =
                members.stream().filter(m -> m[1].equals("binding")).map(m -> m[0]).toList();
        List<String> ignored =
                members.stream().filter(m -> m[1].equals("nonbinding")).map(m -> m[0]).toList();
        return (compared.isEmpty() ? "none compared" : String.join(", ", compared) + " compared")
                + (ignored.isEmpty()
                        ? " (no @Nonbinding member)"
                        : "; " + String.join(", ", ignored) + " ignored (@Nonbinding)");
    }

    /**
     * QualifierAnnotationAutowireCandidateResolver#checkQualifier (spring-beans 6 and 7) matches a
     * point's qualifier value against the bean name or an alias only when the bean definition has
     * no qualifier of that type.
     */
    static final String SPRING_BEAN_NAMES =
            "Spring has no implied qualifiers: a bean name or alias matches a point's @Qualifier value only when the bean "
                    + "has no qualifier of that type (QualifierAnnotationAutowireCandidateResolver#checkQualifier)";

    /** Whether the bean is a Spring bean, its line added. */
    private static boolean candidate(ReadQueryContext db, int id, List<String> lines) {
        boolean[] spring = {false};
        db.beans
                .findBeanOrigin(id)
                .ifPresent(
                        bean -> {
                            String declaring = bean.declaring();
                            String memberName = bean.memberName();
                            boolean producer =
                                    declaring != null
                                            && memberName != null
                                            && !memberName.startsWith("synthetic:");
                            String label =
                                    producer
                                            ? declaring + "#" + memberName
                                            : String.valueOf(bean.className());
                            List<String> annotations =
                                    producer
                                            ? memberAnnotations(db, declaring, memberName)
                                            : classAnnotations(
                                                    db, String.valueOf(bean.className()));
                            String kind = BeanTerms.kind((Object) bean.framework(), bean.kind());
                            if (BeanRecord.SPRING.equals(bean.framework())) {
                                spring[0] = true;
                                lines.add(
                                        label
                                                + (kind.equals("CLASS") ? "" : " (" + kind + ")")
                                                + ": "
                                                + springOrigin(
                                                        parse(bean.qualifiers()), annotations));
                                return;
                            }
                            lines.add(
                                    label
                                            + (kind.equals("CLASS") ? "" : " (" + kind + ")")
                                            + ": "
                                            + origin(
                                                    parse(
                                                            BeanTerms.qualifiersJson(
                                                                    bean.framework(),
                                                                    bean.qualifiers())),
                                                    annotations));
                        });
        return spring[0];
    }

    /**
     * A Spring bean's qualifiers: the indexer lists those written on it before @Default and its
     * bean names after it.
     */
    private static String springOrigin(JsonNode qualifiers, List<String> annotations) {
        List<String> declared = new ArrayList<>();
        List<String> names = new ArrayList<>();
        boolean afterDefault = false;
        for (JsonNode qualifier : qualifiers) {
            String text = qualifier.asText();
            if (text.equals("@Default")) afterDefault = true;
            else if (text.equals("@Any")) continue;
            else if (afterDefault && text.startsWith("@Qualifier(\"") && text.endsWith("\")"))
                names.add(text.substring(12, text.length() - 2));
            else declared.add(text);
        }
        return "declared "
                + (declared.isEmpty() ? "none" : String.join(", ", declared))
                + (names.isEmpty()
                        ? ""
                        : (names.size() == 1 ? "; bean name " : "; bean names ")
                                + String.join(", ", names))
                // Simple names: a qualifier's full name is in "declared" (Apollo AQ-013: four
                // candidates' full annotation names took a packet over its budget).
                + (annotations.isEmpty()
                        ? ""
                        : "; annotations "
                                + String.join(
                                        ", ",
                                        annotations.stream()
                                                .map(a -> "@" + a.substring(a.lastIndexOf('.') + 1))
                                                .toList()));
    }

    /**
     * A qualifier is declared when an annotation of the same simple name is written on the element.
     */
    private static String origin(JsonNode qualifiers, List<String> annotations) {
        Set<String> simple = new LinkedHashSet<>();
        for (String annotation : annotations)
            simple.add(annotation.substring(annotation.lastIndexOf('.') + 1));
        List<String> declared = new ArrayList<>();
        List<String> implied = new ArrayList<>();
        for (JsonNode qualifier : qualifiers) {
            String text = qualifier.asText();
            String name = text.replaceFirst("^@", "").replaceFirst("\\(.*", "");
            (simple.contains(name.substring(name.lastIndexOf('.') + 1)) ? declared : implied)
                    .add(text);
        }
        return "declared "
                + (declared.isEmpty() ? "none" : String.join(", ", declared))
                + "; implied "
                + (implied.isEmpty() ? "none" : String.join(", ", implied))
                + (annotations.isEmpty()
                        ? ""
                        : "; annotations "
                                + String.join(
                                        ", ", annotations.stream().map(a -> "@" + a).toList()));
    }

    private static List<String> memberAnnotations(
            ReadQueryContext db, String owner, String member) {
        String raw = db.symbols.findMemberAnnotations(owner, member).orElse("[]");
        List<String> result = new ArrayList<>();
        parse(raw).forEach(node -> result.add(node.asText()));
        return result;
    }

    private static List<String> classAnnotations(ReadQueryContext db, String className) {
        return db.symbols.findDirectAnnotationNames(className);
    }

    private static JsonNode parse(Object raw) {
        try {
            return raw == null ? JSON.createArrayNode() : JSON.readTree(raw.toString());
        } catch (Exception unreadable) {
            QuillLog.swallowed(unreadable);
            return JSON.createArrayNode();
        }
    }
}

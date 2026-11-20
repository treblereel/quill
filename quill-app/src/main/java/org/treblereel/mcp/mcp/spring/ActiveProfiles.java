package org.treblereel.mcp.mcp.spring;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.treblereel.mcp.db.ReadQueryContext;

/**
 * Active Spring profiles: a tool's {@code profiles} argument, or the explicit {@code
 * spring.profiles.active=a,b} a question states, scoped to a module when the same clause names one.
 * No other phrasing counts. Groups ({@code spring.profiles.group.<name>}) expand in place and
 * {@code spring.profiles.include} adds profiles, both from the module's configuration.
 */
public final class ActiveProfiles {

    /** The profiles in effect, and what could not be read (null when everything was). */
    public record Expansion(List<String> profiles, String unsettled) {}

    private static final String NAME = "[A-Za-z0-9_.\\-]+";
    private static final Pattern ACTIVE =
            Pattern.compile(
                    "spring\\.profiles\\.active\\s*=\\s*(" + NAME + "(?:\\s*,\\s*" + NAME + ")*)");

    /** Clause ends: ";", a line break, or a sentence end before a capital (not "v3.2. build"). */
    private static final Pattern CLAUSES = Pattern.compile(";|\\R|\\.\\s+(?=[A-Z])");

    private final List<String> global;
    private final Map<String, List<String>> byModule;

    private ActiveProfiles(List<String> global, Map<String, List<String>> byModule) {
        this.global = global;
        this.byModule = byModule;
    }

    public static ActiveProfiles fromPrompt(String prompt, Collection<String> modules) {
        List<String> global = List.of();
        Map<String, List<String>> byModule = new LinkedHashMap<>();
        if (prompt == null) return new ActiveProfiles(global, byModule);
        for (String clause : CLAUSES.split(prompt)) {
            Matcher active = ACTIVE.matcher(clause);
            if (!active.find()) continue;
            List<String> names = names(active.group(1));
            String before = clause.substring(0, active.start());
            List<String> named = new ArrayList<>();
            for (String module : modules)
                if (module != null
                        && !module.isBlank()
                        && Pattern.compile(
                                        "(?<![\\w\\-/])" + Pattern.quote(module) + "(?![\\w\\-/])")
                                .matcher(before)
                                .find()) named.add(module);
            if (named.isEmpty()) global = names;
            else for (String module : named) byModule.put(module, names);
        }
        return new ActiveProfiles(global, byModule);
    }

    public static ActiveProfiles fromArgument(String csv) {
        return new ActiveProfiles(csv == null ? List.of() : names(csv), Map.of());
    }

    public boolean isEmpty() {
        return global.isEmpty() && byModule.isEmpty();
    }

    /** The module's own list when the question scoped one to it, otherwise the global one. */
    public List<String> declared(String module) {
        return module != null && byModule.containsKey(module) ? byModule.get(module) : global;
    }

    /** {@link #expand}'s profiles. */
    public List<String> expanded(ReadQueryContext db, String module) {
        return expand(db, module).profiles();
    }

    /**
     * Included profiles first, then the declared ones, each followed in place by its group members
     * (transitively), as Spring orders them; an unreadable group or include is reported.
     */
    public Expansion expand(ReadQueryContext db, String module) {
        LinkedHashSet<String> result = new LinkedHashSet<>();
        List<String> unsettled = new ArrayList<>();
        List<String> start = new ArrayList<>();
        if (!declared(module).isEmpty()) {
            var include =
                    SpringPropertyValues.value(db, module, "spring.profiles.include", List.of());
            if (include.kind() == SpringPropertyValues.Kind.PRESENT)
                start.addAll(names(include.value()));
            else if (include.kind() == SpringPropertyValues.Kind.DEPENDS)
                unsettled.add("spring.profiles.include (" + include.dependsOn() + ")");
        }
        start.addAll(declared(module));
        for (String profile : start) add(db, module, profile, result, unsettled);
        return new Expansion(
                List.copyOf(result), unsettled.isEmpty() ? null : String.join("; ", unsettled));
    }

    private static void add(
            ReadQueryContext db,
            String module,
            String profile,
            LinkedHashSet<String> result,
            List<String> unsettled) {
        if (!result.add(profile)) return;
        var group =
                SpringPropertyValues.value(
                        db, module, "spring.profiles.group." + profile, List.of());
        if (group.kind() == SpringPropertyValues.Kind.PRESENT)
            for (String member : names(group.value())) add(db, module, member, result, unsettled);
        else if (group.kind() == SpringPropertyValues.Kind.DEPENDS)
            unsettled.add("group " + profile + " (" + group.dependsOn() + ")");
        else if (SpringPropertyValues.yamlList(db, module, "spring.profiles.group", profile))
            unsettled.add("group " + profile + " (a YAML list the index does not record)");
    }

    private static List<String> names(String list) {
        return Arrays.stream(list.split(","))
                .map(String::strip)
                .map(name -> name.endsWith(".") ? name.substring(0, name.length() - 1) : name)
                .filter(name -> !name.isEmpty())
                .distinct()
                .toList();
    }
}

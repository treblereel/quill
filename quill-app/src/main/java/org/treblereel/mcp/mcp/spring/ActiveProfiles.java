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
 * No other phrasing counts. Groups ({@code spring.profiles.group.<name>}) expand from the module's
 * configuration.
 */
public final class ActiveProfiles {

    private static final Pattern ACTIVE =
            Pattern.compile("spring\\.profiles\\.active\\s*=\\s*([A-Za-z0-9_,\\-]+)");
    private static final Pattern CLAUSES = Pattern.compile(";|\\.\\s|\\R");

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

    /** The declared profiles plus their groups from the module's configuration, transitively. */
    public List<String> expanded(ReadQueryContext db, String module) {
        LinkedHashSet<String> result = new LinkedHashSet<>();
        List<String> queue = new ArrayList<>(declared(module));
        while (!queue.isEmpty()) {
            String profile = queue.removeFirst();
            if (!result.add(profile)) continue;
            var group =
                    SpringPropertyValues.value(
                            db, module, "spring.profiles.group." + profile, List.of());
            if (group.kind() == SpringPropertyValues.Kind.PRESENT)
                for (String member : names(group.value()))
                    if (!result.contains(member)) queue.add(member);
        }
        return List.copyOf(result);
    }

    private static List<String> names(String list) {
        return Arrays.stream(list.split(","))
                .map(String::strip)
                .filter(name -> !name.isEmpty())
                .distinct()
                .toList();
    }
}

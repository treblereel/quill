package org.treblereel.mcp.mcp.prefetch;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.treblereel.mcp.core.ConfigurationScanner;
import org.treblereel.mcp.db.ReadQueryContext;
import org.treblereel.mcp.db.ReferenceRepository.KeyDeclaration;
import org.treblereel.mcp.diagnostics.QuillLog;

/**
 * Spring Boot's spring.profiles.group.NAME and spring.profiles.include from the main configuration:
 * an active profile activates its group, recursively, and includes are always active. Groups and
 * includes in profile-specific files are rejected by Spring Boot and skipped here. Values come from
 * the sources at the indexed lines; YAML block lists are not indexed and so not read.
 */
record ProfileGroups(Map<String, Set<String>> groups, Set<String> includes) {

    private static final String GROUP = "spring.profiles.group.";

    static ProfileGroups load(ReadQueryContext db, Path root) {
        Map<String, Set<String>> groups = new LinkedHashMap<>();
        Set<String> includes = new LinkedHashSet<>();
        if (root == null) return new ProfileGroups(groups, includes);
        Map<String, List<ConfigurationScanner.DeclaredProperty>> files = new HashMap<>();
        for (KeyDeclaration declaration : db.references.findProfileExpansionDeclarations()) {
            String name = Path.of(declaration.file()).getFileName().toString();
            if (name.startsWith("application-") || declaration.line() == null) continue;
            String value = value(root, declaration, name, files);
            if (value == null || value.contains("${")) continue;
            Set<String> names = names(value);
            if (declaration.key().equals("spring.profiles.include")) includes.addAll(names);
            else
                groups.computeIfAbsent(
                                declaration.key().substring(GROUP.length()),
                                ignored -> new LinkedHashSet<>())
                        .addAll(names);
        }
        return new ProfileGroups(groups, includes);
    }

    /** The given profiles followed by what groups and includes add, in activation order. */
    Set<String> expand(Set<String> active) {
        List<String> queue = new ArrayList<>(active);
        queue.addAll(includes);
        Set<String> result = new LinkedHashSet<>();
        for (int i = 0; i < queue.size(); i++) {
            if (!result.add(queue.get(i))) continue;
            queue.addAll(groups.getOrDefault(queue.get(i), Set.of()));
        }
        return result;
    }

    private static String value(
            Path root,
            KeyDeclaration declaration,
            String name,
            Map<String, List<ConfigurationScanner.DeclaredProperty>> files) {
        try {
            Path base = root.toRealPath(), file = base.resolve(declaration.file()).toRealPath();
            if (!file.startsWith(base) || Files.size(file) > 1_000_000) return null;
            List<ConfigurationScanner.DeclaredProperty> properties = files.get(declaration.file());
            if (properties == null) {
                boolean yaml = name.endsWith(".yml") || name.endsWith(".yaml");
                properties =
                        ConfigurationScanner.declaredProperties(
                                Files.readAllLines(file, StandardCharsets.UTF_8), yaml);
                files.put(declaration.file(), properties);
            }
            return properties.stream()
                    .filter(
                            property ->
                                    property.key().equals(declaration.key())
                                            && property.line() == declaration.line())
                    .map(ConfigurationScanner.DeclaredProperty::value)
                    .findFirst()
                    .orElse(null);
        } catch (Exception unavailable) {
            QuillLog.swallowed(unavailable);
            return null;
        }
    }

    private static Set<String> names(String value) {
        String list = value.strip();
        if (list.startsWith("[") && list.endsWith("]")) list = list.substring(1, list.length() - 1);
        Set<String> names = new LinkedHashSet<>();
        for (String name : list.split(","))
            if (!name.strip().isEmpty()) names.add(name.strip().replaceAll("^[\"']|[\"']$", ""));
        return names;
    }
}

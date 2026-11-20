package org.treblereel.mcp.mcp.spring;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.treblereel.mcp.db.ReadQueryContext;
import org.treblereel.mcp.db.ReferenceRepository.ConfigurationReference;
import org.treblereel.mcp.diagnostics.QuillLog;

/**
 * A Spring property's value in one module under active profiles, read from the indexed
 * application*.properties/yml definitions: the base files first, then application-&lt;profile&gt;
 * files in profile order, later ones winning. Anything the files alone cannot settle (a
 * placeholder, a profile-specific YAML document, an unreadable line) is DEPENDS, naming why.
 */
public final class SpringPropertyValues {

    public enum Kind {
        PRESENT,
        ABSENT,
        DEPENDS
    }

    public record Lookup(Kind kind, String value, String dependsOn) {}

    private static final Pattern FILE =
            Pattern.compile("(?:^|/)application(?:-([^/.]+))?\\.(properties|ya?ml)$");

    private SpringPropertyValues() {}

    public static Lookup value(
            ReadQueryContext db, String module, String key, List<String> profiles) {
        List<ConfigurationReference> rows = definitions(db, module, key);
        Lookup result = new Lookup(Kind.ABSENT, null, null);
        // Base files, then each active profile's files in order: a later match replaces an earlier.
        List<String> order = new ArrayList<>();
        order.add(null);
        order.addAll(profiles);
        for (String profile : order)
            for (ConfigurationReference row : rows) {
                Matcher file = FILE.matcher(String.valueOf(row.file()));
                if (!file.find()) continue;
                String fileProfile = file.group(1);
                if (profile == null ? fileProfile != null : !profile.equals(fileProfile)) continue;
                result = read(db, row, key, file.group(2).startsWith("y"));
            }
        return result;
    }

    private static List<ConfigurationReference> definitions(
            ReadQueryContext db, String module, String key) {
        List<ConfigurationReference> exact = rows(db, module, key, key);
        if (!exact.isEmpty()) return exact;
        // Relaxed binding: app.my-key, app.myKey and app.my_key name the same property.
        return rows(db, module, null, key);
    }

    private static List<ConfigurationReference> rows(
            ReadQueryContext db, String module, String query, String key) {
        String canonical = canonical(key);
        return db
                .references
                .findConfiguration(query, null, "property", module, query == null ? 10_000 : 200, 0)
                .references()
                .stream()
                .filter(ConfigurationReference::definition)
                .filter(row -> canonical.equals(canonical(String.valueOf(row.key()))))
                .filter(row -> row.sourceSet() == null || "main".equals(row.sourceSet()))
                .filter(row -> "property".equals(row.kind()) || "yaml_property".equals(row.kind()))
                .sorted(
                        java.util.Comparator.comparing(
                                        (ConfigurationReference row) -> String.valueOf(row.file()))
                                .thenComparing(row -> row.line() == null ? 0 : row.line()))
                .toList();
    }

    /**
     * True when a base application*.yml of the module gives {@code name} under {@code parent} (for
     * example a profile group) a YAML list, which the index does not record as a value.
     */
    public static boolean yamlList(ReadQueryContext db, String module, String parent, String name) {
        java.util.Set<String> files = new java.util.LinkedHashSet<>();
        for (ConfigurationReference row :
                db.references
                        .findConfiguration(null, null, "property", module, 10_000, 0)
                        .references())
            if (row.definition()
                    && "yaml_property".equals(row.kind())
                    && FILE.matcher(String.valueOf(row.file())).find()) files.add(row.file());
        String last = parent.substring(parent.lastIndexOf('.') + 1);
        try {
            String root = db.index.getMetadata().get("project_root");
            // A file whose only keys are lists has no indexed row: look in the module's resources.
            Path resources =
                    Path.of(root == null ? "." : root)
                            .resolve(module == null || module.equals(".") ? "" : module)
                            .resolve("src/main/resources");
            if (Files.isDirectory(resources))
                try (var listing = Files.list(resources)) {
                    listing.map(
                                    path ->
                                            Path.of(root == null ? "." : root)
                                                    .relativize(path)
                                                    .toString())
                            .filter(found -> FILE.matcher(found.replace('\\', '/')).find())
                            .filter(found -> found.endsWith(".yml") || found.endsWith(".yaml"))
                            .forEach(files::add);
                }
            for (String file : files) {
                List<String> lines =
                        Files.readAllLines(
                                root == null ? Path.of(file) : Path.of(root).resolve(file));
                boolean inParent = false;
                for (int i = 0; i + 1 < lines.size(); i++) {
                    String text = lines.get(i).strip();
                    if (text.equals(last + ":")) inParent = true;
                    else if (inParent
                            && text.equals(name + ":")
                            && lines.get(i + 1).strip().startsWith("-")) return true;
                }
            }
        } catch (Exception unreadable) {
            QuillLog.swallowed(unreadable);
        }
        return false;
    }

    static String canonical(String key) {
        return key.toLowerCase(java.util.Locale.ROOT).replace("-", "").replace("_", "");
    }

    private static Lookup read(
            ReadQueryContext db, ConfigurationReference row, String key, boolean yaml) {
        String file = row.file();
        try {
            String root = db.index.getMetadata().get("project_root");
            Path path = root == null ? Path.of(file) : Path.of(root).resolve(file);
            List<String> lines = Files.readAllLines(path);
            Integer number = row.line();
            if (number == null || number < 1 || number > lines.size())
                return depends("unreadable line in " + file);
            if (yaml ? profileDocument(lines, number) : propertiesProfileDocument(lines, number))
                return depends("profile-specific document in " + file);
            String line = lines.get(number - 1);
            String raw = yaml ? yamlScalar(line, String.valueOf(row.key())) : propertyValue(line);
            if (raw == null) return depends("unreadable value in " + file + ":" + number);
            if (raw.contains("${")) {
                Matcher placeholder = Pattern.compile("\\$\\{([^}:]+)").matcher(raw);
                return depends(
                        "placeholder "
                                + (placeholder.find() ? placeholder.group(1) : raw)
                                + " in "
                                + file);
            }
            return new Lookup(Kind.PRESENT, raw, null);
        } catch (Exception unreadable) {
            QuillLog.swallowed(unreadable);
            return depends("unreadable " + file);
        }
    }

    private static Lookup depends(String why) {
        return new Lookup(Kind.DEPENDS, null, why);
    }

    private static String propertyValue(String line) {
        int separator = -1;
        for (int i = 0; i < line.length(); i++)
            if (line.charAt(i) == '=' || line.charAt(i) == ':') {
                separator = i;
                break;
            }
        return separator < 0 ? null : unquote(line.substring(separator + 1).strip());
    }

    private static String yamlScalar(String line, String key) {
        String last = key.substring(key.lastIndexOf('.') + 1);
        Matcher scalar =
                Pattern.compile(
                                "^\\s*(?:"
                                        + Pattern.quote(key)
                                        + "|"
                                        + Pattern.quote(last)
                                        + ")\\s*:\\s*(.*)$")
                        .matcher(line);
        if (!scalar.find()) return null;
        String value = scalar.group(1);
        int comment = value.indexOf(" #");
        if (comment >= 0) value = value.substring(0, comment);
        value = value.strip();
        return value.isEmpty() ? null : unquote(value);
    }

    private static String unquote(String value) {
        if (value.length() >= 2
                && (value.startsWith("\"") && value.endsWith("\"")
                        || value.startsWith("'") && value.endsWith("'")))
            return value.substring(1, value.length() - 1);
        return value;
    }

    /** True when the line sits in a YAML document that activates on a profile. */
    private static boolean profileDocument(List<String> lines, int number) {
        int start = 0;
        for (int i = number - 1; i >= 0; i--)
            if (lines.get(i).strip().equals("---")) {
                start = i + 1;
                break;
            }
        int end = lines.size();
        for (int i = number; i < lines.size(); i++)
            if (lines.get(i).strip().equals("---")) {
                end = i;
                break;
            }
        for (int i = start; i < end; i++) {
            String text = lines.get(i).strip();
            if (text.startsWith("on-profile:")
                    || text.startsWith("spring.config.activate.on-profile")
                    || text.startsWith("spring.profiles:")
                            && !text.substring("spring.profiles:".length()).isBlank()) return true;
        }
        // Legacy form: spring:\n  profiles: x
        for (int i = start; i + 1 < end; i++)
            if (lines.get(i).strip().equals("spring:")
                    && lines.get(i + 1).strip().startsWith("profiles:")
                    && !lines.get(i + 1).strip().substring("profiles:".length()).isBlank())
                return true;
        return false;
    }

    /**
     * A .properties file split into documents by #--- or !--- whose document activates on a
     * profile.
     */
    private static boolean propertiesProfileDocument(List<String> lines, int number) {
        int start = 0;
        for (int i = number - 1; i >= 0; i--)
            if (separator(lines.get(i))) {
                start = i + 1;
                break;
            }
        int end = lines.size();
        for (int i = number; i < lines.size(); i++)
            if (separator(lines.get(i))) {
                end = i;
                break;
            }
        for (int i = start; i < end; i++) {
            String text = lines.get(i).strip();
            if (text.startsWith("spring.config.activate.on-profile")
                    || text.startsWith("spring.profiles=")
                    || text.startsWith("spring.profiles ")) return true;
        }
        return false;
    }

    private static boolean separator(String line) {
        String text = line.strip();
        return text.equals("#---") || text.equals("!---");
    }
}

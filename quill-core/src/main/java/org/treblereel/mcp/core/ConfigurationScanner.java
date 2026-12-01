package org.treblereel.mcp.core;

import java.io.IOException;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Deque;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.jboss.jandex.AnnotationInstance;
import org.jboss.jandex.AnnotationTarget;
import org.jboss.jandex.AnnotationValue;
import org.jboss.jandex.ClassInfo;
import org.jboss.jandex.IndexView;
import org.treblereel.mcp.model.ClassRecord;
import org.treblereel.mcp.model.ResourceUsageRecord;

/** Indexes configuration definitions and annotation-based consumers. */
public final class ConfigurationScanner {

    private static final String SPRING_VALUE =
            "org.springframework.beans.factory.annotation.Value";
    private static final String SPRING_PROPERTIES =
            "org.springframework.boot.context.properties.ConfigurationProperties";
    private static final String MICROPROFILE_PROPERTY =
            "org.eclipse.microprofile.config.inject.ConfigProperty";
    private static final String SMALLRYE_MAPPING = "io.smallrye.config.ConfigMapping";
    private static final Set<String> PERSISTENCE_CONTEXT = Set.of(
            "jakarta.persistence.PersistenceContext", "javax.persistence.PersistenceContext");
    private static final Pattern PLACEHOLDER = Pattern.compile("\\$\\{([^}:]+)(?::[^}]*)?}");
    private static final Pattern PERSISTENCE_UNIT = Pattern.compile(
            "<persistence-unit\\b[^>]*\\bname\\s*=\\s*['\"]([^'\"]+)['\"]",
            Pattern.CASE_INSENSITIVE);

    private ConfigurationScanner() {}

    public record Definition(
            String key, String kind, String file, int line, String module,
            String sourceSet, String evidence) {
        public Definition(String key,String kind,String file,int line,String module,String sourceSet) {this(key,kind,file,line,module,sourceSet,"{}");}
    }

    public record Usage(
            String key, String kind, int classId, String className, String member,
            Integer parameterIndex, String annotation, String source, String module,
            String sourceSet) {}

    public record Result(List<Definition> definitions, List<Usage> usages) {}

    public record ScanResult(Result configuration, List<ResourceUsageRecord> resourceUsages) {}

    public static ScanResult scan(Path projectRoot, List<Path> moduleDirectories,
            IndexView index, Map<String, Integer> classNameToId, List<ClassRecord> classes) {
        return scan(projectRoot, moduleDirectories, index, classNameToId, classes, null);
    }

    public static ScanResult scan(Path projectRoot, List<Path> moduleDirectories,
            IndexView index, Map<String, Integer> classNameToId, List<ClassRecord> classes,
            ClassFileSnapshot classFiles) {
        Path root = projectRoot.toAbsolutePath().normalize();
        List<Definition> definitions = scanDefinitions(root, moduleDirectories);
        Map<String, ClassRecord> classesByName = classes.stream().collect(
                Collectors.toMap(ClassRecord::className, value -> value,
                        (left, right) -> left));
        if (classFiles != null) definitions.addAll(QuarkusTestProfileOverrides.scan(root,classFiles,classesByName));
        List<Usage> usages = new ArrayList<>();
        Set<String> unique = new LinkedHashSet<>();
        for (ClassInfo classInfo : index.getKnownClasses().stream()
                .sorted(Comparator.comparing(value -> value.name().toString())).toList()) {
            Integer classId = classNameToId.get(classInfo.name().toString());
            if (classId == null) continue;
            ClassRecord cls = classesByName.get(classInfo.name().toString());
            for (AnnotationInstance annotation : classInfo.annotations()) {
                addUsages(annotation, classId, classInfo.name().toString(), cls, usages, unique);
            }
        }
        ProgrammaticConfigurationScanner.ScanResult programmatic = classFiles == null
                ? ProgrammaticConfigurationScanner.ScanResult.EMPTY
                : ProgrammaticConfigurationScanner.scan(
                        classFiles, classNameToId, classesByName);
        usages.addAll(programmatic.configurationUsages());
        usages.sort(Comparator.comparing(Usage::key)
                .thenComparing(Usage::className)
                .thenComparing(value -> value.member() == null ? "" : value.member())
                .thenComparing(value -> value.parameterIndex() == null
                        ? -1 : value.parameterIndex()));
        return new ScanResult(new Result(List.copyOf(definitions), List.copyOf(usages)),
                programmatic.resourceUsages());
    }

    private static List<Definition> scanDefinitions(Path root, List<Path> modules) {
        List<Definition> result = new ArrayList<>();
        Set<Path> resources = new LinkedHashSet<>();
        for (Path module : modules) {
            resources.add(module.resolve("src/main/resources"));
            resources.add(module.resolve("src/test/resources"));
        }
        List<Path> otherYaml = new ArrayList<>();
        Set<String> named = new LinkedHashSet<>();
        for (Path directory : resources) {
            if (!Files.isDirectory(directory)) continue;
            try (Stream<Path> files = Files.walk(directory)) {
                for (Path file : files.filter(Files::isRegularFile).sorted().toList()) {
                    String name = file.getFileName().toString().toLowerCase();
                    SourceContext context = context(root, modules, file);
                    if (name.endsWith(".properties")) {
                        parseProperties(root, file, context, result);
                        if (frameworkFile(name)) namedConfiguration(file, false, named);
                    } else if (name.endsWith(".yml") || name.endsWith(".yaml")) {
                        if (frameworkFile(name)) {
                            parseYaml(root, file, context, result);
                            namedConfiguration(file, true, named);
                        } else otherYaml.add(file);
                    } else if (name.equals("persistence.xml")) {
                        parsePersistence(root, file, context, result);
                    }
                }
            } catch (IOException error) {
                throw new RuntimeException("Failed to inspect configuration under " + directory,
                        error);
            }
        }
        for (Path file : otherYaml) {
            String name = file.getFileName().toString().toLowerCase();
            String stem = name.substring(0, name.lastIndexOf('.'));
            if (!named.contains(name) && !named.contains(stem)) continue;
            try {
                parseYaml(root, file, context(root, modules, file), result);
            } catch (IOException error) {
                throw new RuntimeException("Failed to inspect configuration " + file, error);
            }
        }
        result.sort(Comparator.comparing(Definition::key)
                .thenComparing(Definition::file).thenComparingInt(Definition::line));
        return result;
    }

    /**
     * Configuration files Spring Boot, Spring Cloud, Quarkus and SmallRye read by name. Other YAML
     * (workflow DSLs, JSON schemas, test data) is configuration only when one of these names it.
     * Real use (caseflows, 2026-11): 203 such files gave keys like "of" and "from".
     */
    private static boolean frameworkFile(String name) {
        return name.startsWith("application")
                || name.startsWith("bootstrap")
                || name.equals("microprofile-config.properties");
    }

    private static final Set<String> CONFIGURATION_NAMES = Set.of(
            "spring.config.name",
            "spring.config.import",
            "spring.config.location",
            "spring.config.additional-location",
            "quarkus.config.locations",
            "smallrye.config.locations");

    /** The file names and stems a framework file points the configuration at. */
    private static void namedConfiguration(Path file, boolean yaml, Set<String> named)
            throws IOException {
        for (DeclaredProperty property
                : declaredProperties(Files.readAllLines(file, StandardCharsets.UTF_8), yaml)) {
            String key = property.key().replaceFirst("^%[^.]+\\.", "");
            if (!CONFIGURATION_NAMES.contains(key) || property.value() == null) continue;
            for (String entry : property.value().split(",")) {
                String location = entry.strip().replaceFirst("^optional:", "");
                location = location.substring(location.lastIndexOf(':') + 1);
                location = location.substring(location.lastIndexOf('/') + 1).toLowerCase();
                if (location.isEmpty()) continue;
                named.add(location);
                if (location.contains(".")) named.add(location.substring(0, location.lastIndexOf('.')));
            }
        }
    }

    private static void parseProperties(Path root, Path file, SourceContext context,
            List<Definition> target) throws IOException {
        for (DeclaredProperty property : declaredProperties(Files.readAllLines(file, StandardCharsets.UTF_8), false))
            target.add(new Definition(property.key(), "property", relative(root, file), property.line(), context.module(), context.sourceSet()));
    }

    public record DeclaredProperty(String key, String value, int line) {}

    /** Reuses index parsing for an on-demand source snapshot; values are never written to the index. */
    public static List<DeclaredProperty> declaredProperties(List<String> lines, boolean yaml) throws IOException {
        if (yaml) return yamlProperties(lines);
        List<DeclaredProperty> result = new ArrayList<>();
        for (LogicalProperty logical : logicalProperties(lines)) {
            Properties parsed = new Properties();
            try { parsed.load(new StringReader(logical.value())); }
            catch (IllegalArgumentException ignored) { continue; }
            for (String key : parsed.stringPropertyNames())
                if (!key.isEmpty()) result.add(new DeclaredProperty(key, parsed.getProperty(key), logical.line()));
        }
        return List.copyOf(result);
    }

    private static List<LogicalProperty> logicalProperties(List<String> lines) {
        List<LogicalProperty> result = new ArrayList<>();
        StringBuilder current = null;
        int firstLine = 0;
        for (int i = 0; i < lines.size(); i++) {
            String physical = lines.get(i);
            if (current == null) {
                String stripped = physical.stripLeading();
                if (stripped.isEmpty() || stripped.startsWith("#") || stripped.startsWith("!")) {
                    continue;
                }
                current = new StringBuilder(physical);
                firstLine = i + 1;
            } else {
                current.append(physical.stripLeading());
            }
            if (hasContinuation(current)) {
                current.deleteCharAt(current.length() - 1);
                continue;
            }
            result.add(new LogicalProperty(current.toString(), firstLine));
            current = null;
        }
        if (current != null) result.add(new LogicalProperty(current.toString(), firstLine));
        return result;
    }

    private static boolean hasContinuation(CharSequence value) {
        int backslashes = 0;
        for (int i = value.length() - 1; i >= 0 && value.charAt(i) == '\\'; i--) backslashes++;
        return backslashes % 2 != 0;
    }

    private static void parseYaml(Path root, Path file, SourceContext context,
            List<Definition> target) throws IOException {
        for (DeclaredProperty property : declaredProperties(Files.readAllLines(file, StandardCharsets.UTF_8), true))
            target.add(new Definition(property.key(), "yaml_property", relative(root, file), property.line(), context.module(), context.sourceSet()));
    }

    private static List<DeclaredProperty> yamlProperties(List<String> lines) {
        List<DeclaredProperty> result = new ArrayList<>();
        Deque<YamlKey> parents = new ArrayDeque<>();
        for (int i = 0; i < lines.size(); i++) {
            String raw = lines.get(i);
            String stripped = raw.strip();
            if (stripped.isEmpty() || stripped.startsWith("#") || stripped.equals("---")) {
                if (stripped.equals("---")) parents.clear();
                continue;
            }
            int colon = stripped.indexOf(':');
            if (colon <= 0 || stripped.startsWith("-")) continue;
            int indent = leadingSpaces(raw);
            while (!parents.isEmpty() && parents.peekLast().indent() >= indent) {
                parents.removeLast();
            }
            String local = unquote(stripped.substring(0, colon).strip());
            if (local.isEmpty()) continue;
            String key = Stream.concat(parents.stream().map(YamlKey::key), Stream.of(local))
                    .reduce((left, right) -> left + "." + right).orElse(local);
            String value = stripYamlComment(stripped.substring(colon + 1).strip());
            if (value.isEmpty()) {
                parents.addLast(new YamlKey(indent, local));
            } else {
                result.add(new DeclaredProperty(key, unquote(value), i + 1));
            }
        }
        return List.copyOf(result);
    }

    private static void parsePersistence(Path root, Path file, SourceContext context,
            List<Definition> target) throws IOException {
        List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
        for (int i = 0; i < lines.size(); i++) {
            Matcher matcher = PERSISTENCE_UNIT.matcher(lines.get(i));
            while (matcher.find()) {
                target.add(new Definition(matcher.group(1), "persistence_unit",
                        relative(root, file), i + 1, context.module(), context.sourceSet()));
            }
        }
    }

    private static void addUsages(AnnotationInstance annotation, int classId, String className,
            ClassRecord cls, List<Usage> target, Set<String> unique) {
        if (annotation.target() == null) return;
        String annotationName = annotation.name().toString();
        List<KeyKind> keys;
        if (annotationName.equals(SPRING_VALUE)) {
            keys = strings(annotation.value()).stream()
                    .flatMap(value -> placeholders(value).stream())
                    .map(value -> new KeyKind(value, "config_key")).toList();
        } else if (annotationName.equals(MICROPROFILE_PROPERTY)) {
            String name = string(annotation.value("name"));
            if (name == null || name.isBlank()) name = inferredName(annotation.target());
            keys = name == null ? List.of() : List.of(new KeyKind(name, "config_key"));
        } else if (annotationName.equals(SPRING_PROPERTIES)
                || annotationName.equals(SMALLRYE_MAPPING)) {
            String prefix = string(annotation.value("prefix"));
            if (prefix == null) prefix = string(annotation.value());
            keys = prefix == null || prefix.isBlank() ? List.of()
                    : List.of(new KeyKind(prefix, "config_prefix"));
        } else if (PERSISTENCE_CONTEXT.contains(annotationName)) {
            String unit = string(annotation.value("unitName"));
            keys = unit == null || unit.isBlank() ? List.of()
                    : List.of(new KeyKind(unit, "persistence_unit"));
        } else {
            return;
        }
        TargetContext context = targetContext(annotation.target());
        for (KeyKind key : keys) {
            String identity = classId + "\n" + context.member() + "\n"
                    + context.parameterIndex() + "\n" + annotationName + "\n"
                    + key.kind() + "\n" + key.key();
            if (!unique.add(identity)) continue;
            target.add(new Usage(key.key(), key.kind(), classId, className, context.member(),
                    context.parameterIndex(), annotationName,
                    cls == null ? null : cls.sourceFile(), cls == null ? null : cls.module(),
                    cls == null ? null : cls.sourceSet()));
        }
    }

    private static TargetContext targetContext(AnnotationTarget target) {
        return switch (target.kind()) {
            case FIELD -> new TargetContext(target.asField().name(), null);
            case METHOD -> new TargetContext(target.asMethod().name(), null);
            case METHOD_PARAMETER -> new TargetContext(
                    target.asMethodParameter().method().name(),
                    (int) target.asMethodParameter().position());
            default -> new TargetContext(null, null);
        };
    }

    private static String inferredName(AnnotationTarget target) {
        return switch (target.kind()) {
            case FIELD -> target.asField().name();
            case METHOD_PARAMETER -> target.asMethodParameter().nameOrDefault();
            default -> null;
        };
    }

    private static List<String> strings(AnnotationValue value) {
        if (value == null) return List.of();
        try {
            if (value.kind() == AnnotationValue.Kind.ARRAY) {
                return Arrays.asList(value.asStringArray());
            }
            return List.of(value.asString());
        } catch (IllegalArgumentException ignored) {
            return List.of();
        }
    }

    private static String string(AnnotationValue value) {
        List<String> values = strings(value);
        return values.isEmpty() ? null : values.getFirst();
    }

    private static List<String> placeholders(String value) {
        List<String> result = new ArrayList<>();
        Matcher matcher = PLACEHOLDER.matcher(value);
        while (matcher.find()) result.add(matcher.group(1).strip());
        return result;
    }

    private static SourceContext context(Path root, List<Path> modules, Path file) {
        Path absolute = file.toAbsolutePath().normalize();
        Path owner = modules.stream().map(path -> path.toAbsolutePath().normalize())
                .filter(absolute::startsWith).max(Comparator.comparingInt(Path::getNameCount))
                .orElse(root);
        String module = owner.equals(root) ? "." : relative(root, owner);
        String relative = relative(owner, absolute);
        String sourceSet = relative.startsWith("src/test/") ? "test" : "main";
        return new SourceContext(module, sourceSet);
    }

    private static int leadingSpaces(String value) {
        int result = 0;
        while (result < value.length() && value.charAt(result) == ' ') result++;
        return result;
    }

    private static String stripYamlComment(String value) {
        boolean quoted = false;
        char quote = 0;
        for (int i = 0; i < value.length(); i++) {
            char current = value.charAt(i);
            if ((current == '\'' || current == '"') && (i == 0 || value.charAt(i - 1) != '\\')) {
                if (!quoted) {
                    quoted = true;
                    quote = current;
                } else if (quote == current) {
                    quoted = false;
                }
            }
            if (current == '#' && !quoted) return value.substring(0, i).strip();
        }
        return value;
    }

    private static String unquote(String value) {
        if (value.length() >= 2
                && ((value.startsWith("\"") && value.endsWith("\""))
                        || (value.startsWith("'") && value.endsWith("'")))) {
            return value.substring(1, value.length() - 1);
        }
        return value;
    }

    private static String relative(Path root, Path path) {
        Path absolute = path.toAbsolutePath().normalize();
        return (absolute.startsWith(root) ? root.relativize(absolute) : absolute)
                .toString().replace('\\', '/');
    }

    private record KeyKind(String key, String kind) {}
    private record TargetContext(String member, Integer parameterIndex) {}
    private record SourceContext(String module, String sourceSet) {}
    private record YamlKey(int indent, String key) {}
    private record LogicalProperty(String value, int line) {}
}

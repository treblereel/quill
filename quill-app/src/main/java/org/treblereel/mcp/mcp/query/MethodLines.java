package org.treblereel.mcp.mcp.query;

import com.fasterxml.jackson.databind.JsonNode;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.objectweb.asm.Type;
import org.treblereel.mcp.core.Json;
import org.treblereel.mcp.core.SourceFileHashes;
import org.treblereel.mcp.db.ReadQueryContext;
import org.treblereel.mcp.diagnostics.QuillLog;
import org.treblereel.mcp.mcp.semantic.JavaSyntaxRanges;
import org.treblereel.mcp.mcp.semantic.JavaSyntaxRanges.Range;
import org.treblereel.mcp.mcp.semantic.JavaSyntaxRanges.TypeBody;
import org.treblereel.mcp.model.ClassMemberRecord;
import org.treblereel.mcp.model.ClassRecord;

/**
 * Line ranges of source methods for tool output, so an agent can read one method instead of a
 * window or a whole file. On Apollo, Codex read about 670 Java lines per session, mostly through
 * wide windows, because no output said where a method was.
 *
 * <p>Created per tool call or packet: each file is read and checked against the index hash once. A
 * range is given only for a fresh .java file under the project root with exactly one placed
 * declaration; anything else gives none, because a wrong range is worse than no range.
 */
public final class MethodLines {
    static final int FILE_LIMIT = 64;
    private static final long SIZE_LIMIT = 2_000_000;

    public record Enclosing(String name, String descriptor, String lines) {}

    private record Source(String relative, String text, List<TypeBody> bodies) {}

    private final ReadQueryContext db;
    private final Map<String, Optional<Source>> sources = new HashMap<>();
    private final Map<Integer, List<ClassMemberRecord>> members = new HashMap<>();
    private Path root;
    private JsonNode hashes;
    private boolean metadataRead;

    public MethodLines(ReadQueryContext db) {
        this.db = db;
    }

    public static String text(Range range) {
        return range.startLine() + "-" + range.endLine();
    }

    public Optional<Range> range(String className, String method, String descriptor) {
        if (className == null) return Optional.empty();
        try {
            return db.symbols
                    .findClassByName(className)
                    .flatMap(cls -> range(cls, method, descriptor));
        } catch (Exception unavailable) {
            QuillLog.swallowed(unavailable);
            return Optional.empty();
        }
    }

    /** {@code descriptor == null}: the name must belong to one source declaration. */
    public Optional<Range> range(ClassRecord cls, String method, String descriptor) {
        if (cls == null || method == null || !named(method)) return Optional.empty();
        Source source = source(cls);
        if (source == null) return Optional.empty();
        String jvmName = isConstructor(cls, method) ? "<init>" : method;
        List<String> descriptors = new ArrayList<>();
        if (descriptor != null) descriptors.add(descriptor);
        else {
            Set<Integer> arities = new LinkedHashSet<>();
            for (ClassMemberRecord member : members(cls)) {
                if (!jvmName.equals(jvmName(cls, member)) || member.descriptor() == null) continue;
                descriptors.add(member.descriptor());
                arities.add(Type.getArgumentTypes(member.descriptor()).length);
            }
            if (arities.size() != 1) return Optional.empty();
        }
        Range placed = null;
        for (String each : descriptors) {
            List<Range> found = candidates(db, cls, jvmName, each, source.text(), source.bodies());
            if (found.size() != 1 || placed != null && !placed.equals(found.getFirst()))
                return Optional.empty();
            placed = found.getFirst();
        }
        return Optional.ofNullable(placed);
    }

    /** The class's own methods whose range holds at least one of the lines, in source order. */
    public List<Enclosing> enclosing(ClassRecord cls, Collection<Integer> lines) {
        if (cls == null || lines == null || lines.isEmpty() || source(cls) == null)
            return List.of();
        record Placed(ClassMemberRecord member, Range range) {}
        List<Placed> placed = new ArrayList<>();
        Set<Range> seen = new java.util.HashSet<>();
        for (ClassMemberRecord member : members(cls)) {
            if (!"METHOD".equals(member.kind()) && !"CONSTRUCTOR".equals(member.kind())) continue;
            String name = jvmName(cls, member);
            Optional<Range> range = range(cls, name, member.descriptor());
            if (range.isEmpty() || !seen.add(range.get())) continue;
            if (lines.stream().anyMatch(range.get()::contains))
                placed.add(new Placed(member, range.get()));
        }
        placed.sort(java.util.Comparator.comparingInt(p -> p.range().startLine()));
        return placed.stream()
                .map(
                        p ->
                                new Enclosing(
                                        p.member().name(),
                                        p.member().descriptor(),
                                        text(p.range())))
                .toList();
    }

    /**
     * " lines a-b" for a method in the file at {@code localPath}, " path:a-b" for one elsewhere, or
     * "" without a range; for packet lines, which name methods as text.
     */
    public String suffix(String className, String method, String descriptor, String localPath) {
        if (className == null) return "";
        try {
            var cls = db.symbols.findClassByName(className).orElse(null);
            if (cls == null) return "";
            var range = range(cls, method, descriptor);
            String path = sourcePath(cls);
            if (range.isEmpty() || path == null) return "";
            return path.equals(localPath)
                    ? " lines " + text(range.get())
                    : " " + path + ":" + text(range.get());
        } catch (Exception unavailable) {
            QuillLog.swallowed(unavailable);
            return "";
        }
    }

    /** The project-relative path of the class's fresh source file, or null. */
    public String sourcePath(ClassRecord cls) {
        Source source = source(cls);
        return source == null ? null : source.relative();
    }

    /**
     * Declarations of the method in the class's own body (nested types excluded when the body is
     * found), kept only if they hold every bytecode line of the method.
     */
    static List<Range> candidates(
            ReadQueryContext db,
            ClassRecord cls,
            String name,
            String descriptor,
            String text,
            List<TypeBody> bodies) {
        String simple = simpleName(cls.className());
        List<Range> ranges =
                JavaSyntaxRanges.declarations(
                        text,
                        "<init>".equals(name) ? simple : name,
                        Type.getArgumentTypes(descriptor).length);
        Range own = ownBody(cls.className(), bodies);
        if (own != null) {
            List<Range> nested =
                    bodies.stream()
                            .map(TypeBody::body)
                            .filter(body -> inside(body, own) && !body.equals(own))
                            .toList();
            ranges =
                    ranges.stream()
                            .filter(range -> inside(range, own))
                            .filter(range -> nested.stream().noneMatch(body -> inside(range, body)))
                            .toList();
        }
        List<Integer> lines = bytecodeLines(db, cls.id(), name, descriptor);
        return ranges.stream().filter(range -> lines.stream().allMatch(range::contains)).toList();
    }

    /** Lines of the method's own calls and field accesses; empty for a method without code. */
    static List<Integer> bytecodeLines(
            ReadQueryContext db, int classId, String name, String descriptor) {
        List<Integer> lines = new ArrayList<>();
        for (String row : db.usages.findMethodEvidenceLines(classId, name, descriptor)) {
            try {
                for (JsonNode line : Json.MAPPER.readTree(row))
                    if (line.isInt() && line.asInt() > 0) lines.add(line.asInt());
            } catch (Exception ignored) {
                QuillLog.swallowed(ignored); /* A malformed row places nothing. */
            }
        }
        return lines;
    }

    /** The braces of the class, found by walking its nesting chain; null if any step is unclear. */
    private static Range ownBody(String className, List<TypeBody> bodies) {
        if (bodies == null) return null;
        String binary = className.substring(className.lastIndexOf('.') + 1);
        Range current = null;
        for (String segment : binary.split("\\$")) {
            if (segment.isEmpty() || !Character.isJavaIdentifierStart(segment.charAt(0)))
                return null;
            Range parent = current;
            List<Range> matches =
                    bodies.stream()
                            .filter(body -> body.name().equals(segment))
                            .map(TypeBody::body)
                            .filter(
                                    body ->
                                            parent == null
                                                    || inside(body, parent) && !body.equals(parent))
                            .filter(body -> directlyIn(body, parent, bodies))
                            .toList();
            if (matches.size() != 1) return null;
            current = matches.getFirst();
        }
        return current;
    }

    /** No other type body sits between the body and its parent (or the file, for top level). */
    private static boolean directlyIn(Range body, Range parent, List<TypeBody> bodies) {
        return bodies.stream()
                .map(TypeBody::body)
                .filter(other -> !other.equals(body) && !other.equals(parent))
                .filter(other -> parent == null || inside(other, parent))
                .noneMatch(other -> inside(body, other));
    }

    private static boolean inside(Range inner, Range outer) {
        return inner.start() >= outer.start() && inner.end() <= outer.end();
    }

    private static boolean named(String method) {
        return !"<clinit>".equals(method)
                && !method.startsWith("lambda$")
                && !method.startsWith("access$");
    }

    private static boolean isConstructor(ClassRecord cls, String method) {
        return "<init>".equals(method) || simpleName(cls.className()).equals(method);
    }

    private static String jvmName(ClassRecord cls, ClassMemberRecord member) {
        return "CONSTRUCTOR".equals(member.kind()) ? "<init>" : member.name();
    }

    private static String simpleName(String className) {
        return className.substring(
                Math.max(className.lastIndexOf('.'), className.lastIndexOf('$')) + 1);
    }

    private List<ClassMemberRecord> members(ClassRecord cls) {
        return members.computeIfAbsent(cls.id(), id -> db.symbols.findClassMembers(id));
    }

    private Source source(ClassRecord cls) {
        String file = cls.sourceFile();
        if (file == null || !file.endsWith(".java")) return null;
        Optional<Source> cached = sources.get(file);
        if (cached != null) return cached.orElse(null);
        if (sources.size() >= FILE_LIMIT) return null;
        Source loaded = load(file);
        sources.put(file, Optional.ofNullable(loaded));
        return loaded;
    }

    private Source load(String sourceFile) {
        try {
            if (!metadataRead) {
                metadataRead = true;
                var metadata = db.index.getMetadata();
                if (metadata.containsKey("project_root"))
                    root = Path.of(metadata.get("project_root")).toRealPath();
                hashes = Json.MAPPER.readTree(metadata.getOrDefault("java_source_hashes", "{}"));
            }
            if (root == null) return null;
            Path file = root.resolve(sourceFile).toRealPath();
            if (!file.startsWith(root) || Files.size(file) > SIZE_LIMIT) return null;
            String relative = root.relativize(file).toString().replace('\\', '/');
            String expected = hashes.path(relative).asText();
            if (expected.isBlank() || !expected.equals(SourceFileHashes.hash(file))) return null;
            String text = Files.readString(file);
            return new Source(relative, text, JavaSyntaxRanges.typeBodies(text));
        } catch (Exception unavailable) {
            QuillLog.swallowed(unavailable);
            return null;
        }
    }
}

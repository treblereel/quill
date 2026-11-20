package org.treblereel.mcp.mcp.query;

import com.fasterxml.jackson.databind.JsonNode;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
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
import org.treblereel.mcp.mcp.semantic.JavaSyntaxRanges.Parsed;
import org.treblereel.mcp.mcp.semantic.JavaSyntaxRanges.Range;
import org.treblereel.mcp.mcp.semantic.JavaSyntaxRanges.TypeBody;
import org.treblereel.mcp.model.ClassMemberRecord;
import org.treblereel.mcp.model.ClassRecord;

/**
 * Line ranges of source methods for tool output, so an agent can read one method instead of a
 * window or a whole file. On Apollo, Codex read about 670 Java lines per session, mostly through
 * wide windows, because no output said where a method was.
 *
 * <p>Created per tool call or packet: each file is read, hash-checked and tokenized once. A range
 * is given only for a method the class itself declares, in a fresh .java file under the project
 * root, with exactly one placed declaration; anything else gives none, because a wrong range is
 * worse than no range. Failures give no range and never fail the tool call.
 */
public final class MethodLines {
    static final int FILE_LIMIT = 64;
    private static final long SIZE_LIMIT = 2_000_000;

    public record Enclosing(String name, String descriptor, String lines) {}

    /** The named method a lambda, anonymous or local class is written in, and its range. */
    public record Declared(String className, String name, String lines) {}

    private record Source(String relative, Parsed parsed, List<TypeBody> bodies) {}

    private record Key(int classId, String name, String descriptor) {}

    private final ReadQueryContext db;
    private final Map<String, Optional<Source>> sources = new HashMap<>();
    private final Map<Integer, List<ClassMemberRecord>> members = new HashMap<>();
    private final Map<String, Optional<ClassRecord>> classes = new HashMap<>();
    private final Map<Key, Optional<Range>> ranges = new HashMap<>();
    private final Map<Integer, List<Placed>> placedMembers = new HashMap<>();
    private Path root;
    private JsonNode hashes;
    private boolean metadataRead;
    private int loaded;
    private int parses;

    private record Placed(ClassMemberRecord member, Range range) {}

    public MethodLines(ReadQueryContext db) {
        this.db = db;
    }

    public static String text(Range range) {
        return range.startLine() + "-" + range.endLine();
    }

    /** Files tokenized so far; one per distinct source file. */
    int parses() {
        return parses;
    }

    public Optional<Range> range(String className, String method, String descriptor) {
        ClassRecord cls = classNamed(className);
        return cls == null ? Optional.empty() : range(cls, method, descriptor);
    }

    /** {@code descriptor == null}: the name must belong to one source declaration. */
    public Optional<Range> range(ClassRecord cls, String method, String descriptor) {
        if (cls == null || method == null || !named(method)) return Optional.empty();
        String jvmName = isConstructor(cls, method) ? "<init>" : method;
        return ranges.computeIfAbsent(
                new Key(cls.id(), jvmName, descriptor),
                key -> safely(() -> place(cls, jvmName, descriptor)));
    }

    /** The class's own methods whose range holds at least one of the lines, in source order. */
    public List<Enclosing> enclosing(ClassRecord cls, Collection<Integer> lines) {
        if (cls == null || lines == null || lines.isEmpty()) return List.of();
        List<Placed> placed =
                placedMembers.computeIfAbsent(
                        cls.id(),
                        id -> safely(() -> Optional.of(placeMembers(cls))).orElse(List.of()));
        return placed.stream()
                .filter(p -> lines.stream().anyMatch(p.range()::contains))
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
        ClassRecord cls = classNamed(className);
        if (cls == null) return "";
        Optional<Range> range = range(cls, method, descriptor);
        String path = sourcePath(cls);
        if (range.isEmpty() || path == null) return "";
        return path.equals(localPath)
                ? " lines " + text(range.get())
                : " " + path + ":" + text(range.get());
    }

    /** The whole declaration of a named class, from its first modifier to its closing brace. */
    public Optional<Range> classRange(ClassRecord cls) {
        if (cls == null) return Optional.empty();
        return safely(
                () -> {
                    Source source = source(cls);
                    TypeBody own =
                            source == null ? null : ownType(cls.className(), source.bodies());
                    return Optional.ofNullable(own == null ? null : own.declaration());
                });
    }

    /**
     * For a lambda body or a method of an anonymous or local class, the named method of the nearest
     * named class whose range holds its lines ({@code lines}, or the method's own bytecode lines
     * when empty). Empty for an ordinary method, or when no single named method holds them.
     */
    public Optional<Declared> declaredIn(
            ClassRecord cls, String method, String descriptor, Collection<Integer> lines) {
        if (cls == null || method == null) return Optional.empty();
        boolean lambda = method.startsWith("lambda$");
        String named = namedOwner(cls.className());
        if (!lambda && named.equals(cls.className())) return Optional.empty();
        return safely(
                () -> {
                    Collection<Integer> evidence =
                            lines != null && !lines.isEmpty()
                                    ? lines
                                    : descriptor == null
                                            ? List.of()
                                            : bytecodeLines(db, cls.id(), method, descriptor);
                    ClassRecord owner = named.equals(cls.className()) ? cls : classNamed(named);
                    if (evidence.isEmpty() || owner == null) return Optional.empty();
                    List<Enclosing> found = enclosing(owner, evidence);
                    if (found.size() != 1) return Optional.empty();
                    return Optional.of(
                            new Declared(
                                    owner.className(),
                                    found.getFirst().name(),
                                    found.getFirst().lines()));
                });
    }

    /**
     * The class name up to its first anonymous or local segment ({@code Outer$1}, {@code
     * Outer$1Local}).
     */
    public static String namedOwner(String className) {
        int dollar = className.indexOf('$', className.lastIndexOf('.') + 1);
        while (dollar >= 0 && dollar + 1 < className.length()) {
            if (Character.isDigit(className.charAt(dollar + 1)))
                return className.substring(0, dollar);
            dollar = className.indexOf('$', dollar + 1);
        }
        return className;
    }

    /** {@link #enclosing(ClassRecord, Collection)} for a class known by name. */
    public List<Enclosing> enclosing(String className, Collection<Integer> lines) {
        return enclosing(classNamed(className), lines);
    }

    /**
     * Puts "enclosing_method" ({class when it differs,} name, lines) on a node that names a lambda
     * body or a method of an anonymous or local class, so an agent opens the method it is written
     * in; leaves the node alone for anything else.
     */
    public void appendDeclaredIn(
            com.fasterxml.jackson.databind.node.ObjectNode node,
            String className,
            String method,
            String descriptor,
            Collection<Integer> lines) {
        if (className == null || method == null) return;
        if (!method.startsWith("lambda$") && namedOwner(className).equals(className)) return;
        declaredIn(classNamed(className), method, descriptor, lines)
                .ifPresent(
                        declared -> {
                            var value = node.putObject("enclosing_method");
                            if (!declared.className().equals(className))
                                value.put("class", declared.className());
                            value.put("name", declared.name()).put("lines", declared.lines());
                        });
    }

    /** The project-relative path of the class's fresh source file, or null. */
    public String sourcePath(ClassRecord cls) {
        Source source = source(cls);
        return source == null ? null : source.relative();
    }

    /**
     * Declarations of the method in the class's own body (nested types excluded when the body is
     * found), kept only if they hold every bytecode line of the method. {@code descriptor} is the
     * indexed member's, whose parameters are the source ones.
     */
    static List<Range> candidates(
            ReadQueryContext db,
            ClassRecord cls,
            String name,
            String descriptor,
            Parsed parsed,
            List<TypeBody> bodies) {
        return candidates(db, cls, name, descriptor, descriptor, parsed, bodies);
    }

    /** {@code callDescriptor}: the bytecode descriptor a call names, if it differs. */
    private static List<Range> candidates(
            ReadQueryContext db,
            ClassRecord cls,
            String name,
            String descriptor,
            String callDescriptor,
            Parsed parsed,
            List<TypeBody> bodies) {
        String simple = simpleName(cls.className());
        List<Range> found =
                JavaSyntaxRanges.declarations(
                        parsed,
                        "<init>".equals(name) ? simple : name,
                        Type.getArgumentTypes(descriptor).length);
        Range own = ownBody(cls.className(), bodies);
        if (own != null) {
            List<Range> nested =
                    bodies.stream()
                            .map(TypeBody::body)
                            .filter(body -> inside(body, own) && !body.equals(own))
                            .toList();
            found =
                    found.stream()
                            .filter(range -> inside(range, own))
                            .filter(range -> nested.stream().noneMatch(body -> inside(range, body)))
                            .toList();
        } else if ("<init>".equals(name) && cls.className().contains("$")) {
            return List.of(); // a local or anonymous class's constructor: its body is not found
        }
        Set<Integer> lines = new LinkedHashSet<>(bytecodeLines(db, cls.id(), name, descriptor));
        if (!callDescriptor.equals(descriptor))
            lines.addAll(bytecodeLines(db, cls.id(), name, callDescriptor));
        return found.stream().filter(range -> lines.stream().allMatch(range::contains)).toList();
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

    private Optional<Range> place(ClassRecord cls, String jvmName, String descriptor) {
        Source source = source(cls);
        if (source == null) return Optional.empty();
        List<String> declared = new ArrayList<>();
        for (ClassMemberRecord member : members(cls)) {
            if (!"METHOD".equals(member.kind()) && !"CONSTRUCTOR".equals(member.kind())) continue;
            if (jvmName.equals(jvmName(member)) && member.descriptor() != null)
                declared.add(member.descriptor());
        }
        List<String> matched;
        if (descriptor == null) matched = declared;
        else if (declared.contains(descriptor)) matched = List.of(descriptor);
        else {
            // A call names an enum or inner class constructor with its synthetic leading
            // parameters, which the indexed member leaves out; a method the class does not
            // declare (an inherited callee) matches nothing and is placed nowhere in this file.
            String stripped =
                    "<init>".equals(jvmName) ? withoutSyntheticPrefix(cls, descriptor) : null;
            matched =
                    stripped != null && declared.contains(stripped) ? List.of(stripped) : List.of();
        }
        Set<Integer> arities = new LinkedHashSet<>();
        matched.forEach(each -> arities.add(Type.getArgumentTypes(each).length));
        if (matched.isEmpty() || arities.size() != 1) return Optional.empty();
        Range placed = null;
        for (String each : matched) {
            List<Range> found =
                    candidates(
                            db,
                            cls,
                            jvmName,
                            each,
                            descriptor == null ? each : descriptor,
                            source.parsed(),
                            source.bodies());
            if (found.size() != 1 || placed != null && !placed.equals(found.getFirst()))
                return Optional.empty();
            placed = found.getFirst();
        }
        return Optional.ofNullable(placed);
    }

    /** The descriptor without an enum's (String, int) or an inner class's outer-instance prefix. */
    private static String withoutSyntheticPrefix(ClassRecord cls, String descriptor) {
        Type[] arguments = Type.getArgumentTypes(descriptor);
        int drop = 0;
        if ("ENUM".equals(cls.kind())
                && arguments.length >= 2
                && arguments[0].getClassName().equals("java.lang.String")
                && arguments[1].getSort() == Type.INT) drop = 2;
        else if (cls.className().contains("$")
                && arguments.length >= 1
                && arguments[0]
                        .getClassName()
                        .equals(cls.className().substring(0, cls.className().lastIndexOf('$'))))
            drop = 1;
        if (drop == 0) return null;
        Type[] rest = java.util.Arrays.copyOfRange(arguments, drop, arguments.length);
        return Type.getMethodDescriptor(Type.getReturnType(descriptor), rest);
    }

    private List<Placed> placeMembers(ClassRecord cls) {
        if (source(cls) == null) return List.of();
        List<Placed> placed = new ArrayList<>();
        Set<Range> seen = new HashSet<>();
        for (ClassMemberRecord member : members(cls)) {
            if (!"METHOD".equals(member.kind()) && !"CONSTRUCTOR".equals(member.kind())) continue;
            Optional<Range> range = range(cls, jvmName(member), member.descriptor());
            if (range.isPresent() && seen.add(range.get()))
                placed.add(new Placed(member, range.get()));
        }
        placed.sort(Comparator.comparingInt(p -> p.range().startLine()));
        return placed;
    }

    /** The braces of the class, found by walking its nesting chain; null if any step is unclear. */
    private static Range ownBody(String className, List<TypeBody> bodies) {
        TypeBody own = ownType(className, bodies);
        return own == null ? null : own.body();
    }

    private static TypeBody ownType(String className, List<TypeBody> bodies) {
        if (bodies == null) return null;
        String binary = className.substring(className.lastIndexOf('.') + 1);
        TypeBody current = null;
        for (String segment : binary.split("\\$")) {
            if (segment.isEmpty() || !Character.isJavaIdentifierStart(segment.charAt(0)))
                return null;
            Range parent = current == null ? null : current.body();
            List<TypeBody> matches =
                    bodies.stream()
                            .filter(body -> body.name().equals(segment))
                            .filter(
                                    body ->
                                            parent == null
                                                    || inside(body.body(), parent)
                                                            && !body.body().equals(parent))
                            .filter(body -> directlyIn(body.body(), parent, bodies))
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

    private static String jvmName(ClassMemberRecord member) {
        return "CONSTRUCTOR".equals(member.kind()) ? "<init>" : member.name();
    }

    private static String simpleName(String className) {
        return className.substring(
                Math.max(className.lastIndexOf('.'), className.lastIndexOf('$')) + 1);
    }

    private interface Work<T> {
        Optional<T> run() throws Exception;
    }

    private static <T> Optional<T> safely(Work<T> work) {
        try {
            return work.run();
        } catch (Exception | LinkageError unavailable) {
            QuillLog.swallowed(unavailable);
            return Optional.empty();
        }
    }

    private ClassRecord classNamed(String className) {
        if (className == null) return null;
        return classes.computeIfAbsent(
                        className, name -> safely(() -> db.symbols.findClassByName(name)))
                .orElse(null);
    }

    private List<ClassMemberRecord> members(ClassRecord cls) {
        return members.computeIfAbsent(cls.id(), id -> db.symbols.findClassMembers(id));
    }

    private Source source(ClassRecord cls) {
        String file = cls.sourceFile();
        if (file == null || !file.endsWith(".java")) return null;
        Optional<Source> cached = sources.get(file);
        if (cached != null) return cached.orElse(null);
        // Only files actually read count toward the limit; failed lookups are cheap.
        if (loaded >= FILE_LIMIT) return null;
        Source source = safely(() -> Optional.ofNullable(load(file))).orElse(null);
        sources.put(file, Optional.ofNullable(source));
        return source;
    }

    private Source load(String sourceFile) throws Exception {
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
        loaded++;
        String text = Files.readString(file);
        Parsed parsed = JavaSyntaxRanges.parse(text);
        parses++;
        return new Source(relative, parsed, JavaSyntaxRanges.typeBodies(parsed));
    }
}

package org.treblereel.mcp.javac;

import com.sun.source.tree.*;
import com.sun.source.util.JavacTask;
import com.sun.source.util.TreePath;
import com.sun.source.util.TreePathScanner;
import com.sun.source.util.Trees;
import java.io.IOException;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import javax.lang.model.element.*;
import javax.lang.model.type.*;
import javax.lang.model.util.Elements;
import javax.lang.model.util.Types;
import javax.tools.*;

/** Worker frontend: only public compiler APIs. Annotation processors and project code never run; class files are written only on request. */
public final class JavaPositionResolver implements AutoCloseable {
    public record Result(String status, String owner, String kind, String name,
                         String descriptor, String declarationFile, int startLine, int startColumn,
                         int endLine, int endColumn, long generation, boolean reused) {}
    public record Reference(String owner, String kind, String name, String descriptor,
                            String callerOwner, String callerName, String callerDescriptor,
                            String access, int line, int column, int endLine, int endColumn) {}
    public record References(String status, long generation, boolean reused, String sourceHash,
                             boolean truncated, List<Reference> references) {}
    public record CompiledClass(String binaryName, String sourceFile) {}
    /** Status {@code ok} or {@code errors}; javac writes no class at all when any file has an error. */
    public record Compiled(String status, List<CompiledClass> classes, List<String> errorFiles,
                           List<String> processorAnnotated) {}
    private record Inputs(Map<Path, String> sources, String fingerprint) {}
    private record Candidate(Element element, long width, int priority) {}
    private static final class Snapshot implements AutoCloseable {
        final StandardJavaFileManager manager;
        final Trees trees;
        final Elements elements;
        final Types types;
        final List<CompilationUnitTree> units;
        final boolean errors;
        final String fingerprint;
        Snapshot(StandardJavaFileManager manager, JavacTask task, List<CompilationUnitTree> units,
                 boolean errors, String fingerprint) {
            this.manager = manager; this.trees = Trees.instance(task);
            this.elements = task.getElements(); this.types = task.getTypes();
            this.units = units; this.errors = errors; this.fingerprint = fingerprint;
        }
        public void close() throws IOException { manager.close(); }
    }

    private final List<Path> roots;
    private final List<Path> classpath;
    private final String release;
    private final String sourceLevel, targetLevel;
    private final List<String> addExports;
    private final Runnable beforeValidation;
    private Snapshot snapshot;
    private long generation;
    private int closedSnapshots;

    public JavaPositionResolver(List<Path> roots, List<Path> classpath, String release) {
        this(roots, classpath, release, null, null, List.of(), () -> {});
    }
    public JavaPositionResolver(List<Path> roots, List<Path> classpath, String release, String source, String target) {
        this(roots, classpath, release, source, target, List.of(), () -> {});
    }
    JavaPositionResolver(List<Path> roots, List<Path> classpath, String release, Runnable beforeValidation) {
        this(roots, classpath, release, null, null, List.of(), beforeValidation);
    }
    public JavaPositionResolver(List<Path> roots, List<Path> classpath, String release,
            String source, String target, List<String> addExports) {
        this(roots, classpath, release, source, target, addExports, () -> {});
    }
    private JavaPositionResolver(List<Path> roots, List<Path> classpath, String release,
            String source, String target, List<String> addExports, Runnable beforeValidation) {
        this.roots = roots.stream().map(p -> p.toAbsolutePath().normalize()).toList();
        this.classpath = classpath.stream().map(p -> p.toAbsolutePath().normalize()).toList();
        this.release = release; this.sourceLevel = source; this.targetLevel = target;
        this.addExports = List.copyOf(addExports);
        if (release != null && !addExports.isEmpty()) throw new IllegalArgumentException("Exports conflict with release");
        for (String value : addExports) {
            if (!value.matches("[\\w.$]+/[\\w.$]+=(ALL-UNNAMED|[\\w.$]+)(,(ALL-UNNAMED|[\\w.$]+))*"))
                throw new IllegalArgumentException("Invalid module export");
        }
        this.beforeValidation = beforeValidation;
    }

    public synchronized Result resolve(Path requested, int offset) throws Exception {
        if (offset < 0) return status("invalid_position", false);
        return analyze(requested, offset);
    }
    public synchronized Result warm(Path requested) throws Exception { return analyze(requested, -1); }
    /** Enumerates compiler-selected source references once per file, never guessing synthetic callers. */
    public synchronized References references(Path requested) throws Exception {
        Path file = requested.toAbsolutePath().normalize();
        Inputs inputs = capture();
        String text = inputs.sources().get(file);
        if (text == null) return new References("source_not_in_module", generation, false, null, false, List.of());
        boolean reused = snapshot != null && snapshot.fingerprint.equals(inputs.fingerprint());
        if (!reused) { close(); snapshot = build(inputs); generation++; }
        List<Reference> references = new ArrayList<>();
        boolean[] truncated = {false};
        if (!snapshot.errors) {
            Snapshot model = snapshot;
            var unit = model.units.stream().filter(u -> Path.of(u.getSourceFile().toUri()).equals(file)).findFirst().orElseThrow();
            var positions = model.trees.getSourcePositions();
            new TreePathScanner<Void, Void>() {
                void add(Element element, long start, long end, String access) {
                    if (element == null || start < 0 || end <= start || unit.getLineMap() == null) return;
                    if (!(element instanceof ExecutableElement) && element.getKind() != ElementKind.FIELD
                            && element.getKind() != ElementKind.ENUM_CONSTANT) return;
                    if (element instanceof VariableElement && (element.getSimpleName().contentEquals("this")
                            || element.getSimpleName().contentEquals("super"))) return;
                    TreePath caller = getCurrentPath();
                    while (caller != null && !(caller.getLeaf() instanceof MethodTree)) {
                        if (caller.getLeaf() instanceof LambdaExpressionTree || caller.getLeaf() instanceof ClassTree) return;
                        caller = caller.getParentPath();
                    }
                    if (caller == null) return;
                    Element enclosing = model.trees.getElement(caller);
                    if (!(enclosing instanceof ExecutableElement method)) return;
                    TypeElement targetOwner = owner(element), callerOwner = owner(method);
                    if (targetOwner == null || callerOwner == null) return;
                    String targetDescriptor = memberDescriptor(model, element);
                    String callerDescriptor = memberDescriptor(model, method);
                    if (targetDescriptor == null || callerDescriptor == null) return;
                    if (references.size() >= 4096) { truncated[0] = true; return; }
                    references.add(new Reference(model.elements.getBinaryName(targetOwner).toString(),
                            element.getKind() == ElementKind.CONSTRUCTOR ? "CONSTRUCTOR" : element instanceof ExecutableElement ? "METHOD" : "FIELD",
                            element.getKind() == ElementKind.CONSTRUCTOR ? "<init>" : element.getSimpleName().toString(), targetDescriptor,
                            model.elements.getBinaryName(callerOwner).toString(),
                            method.getKind() == ElementKind.CONSTRUCTOR ? "<init>" : method.getSimpleName().toString(), callerDescriptor,
                            access, (int) unit.getLineMap().getLineNumber(start), rawColumn(unit, start),
                            (int) unit.getLineMap().getLineNumber(end), rawColumn(unit, end)));
                }
                String fieldAccess() {
                    TreePath parent = getCurrentPath().getParentPath();
                    if (parent == null) return "read";
                    Tree leaf = getCurrentPath().getLeaf(), enclosing = parent.getLeaf();
                    if (enclosing instanceof AssignmentTree assignment && assignment.getVariable() == leaf) return "write";
                    if (enclosing instanceof CompoundAssignmentTree assignment && assignment.getVariable() == leaf) return "read_write";
                    if (enclosing instanceof UnaryTree unary && switch (unary.getKind()) {
                        case PREFIX_INCREMENT, PREFIX_DECREMENT, POSTFIX_INCREMENT, POSTFIX_DECREMENT -> true;
                        default -> false;
                    }) return "read_write";
                    return "read";
                }
                public Void visitIdentifier(IdentifierTree tree, Void ignored) {
                    Element element = model.trees.getElement(getCurrentPath());
                    add(element, positions.getStartPosition(unit, tree), positions.getEndPosition(unit, tree),
                            element instanceof ExecutableElement ? "call" : fieldAccess());
                    return super.visitIdentifier(tree, ignored);
                }
                public Void visitMemberSelect(MemberSelectTree tree, Void ignored) {
                    long end = positions.getEndPosition(unit, tree);
                    Element element = model.trees.getElement(getCurrentPath());
                    add(element, positions.getStartPosition(unit, tree), end, element instanceof ExecutableElement ? "call" : fieldAccess());
                    return super.visitMemberSelect(tree, ignored);
                }
                public Void visitMemberReference(MemberReferenceTree tree, Void ignored) {
                    long end = positions.getEndPosition(unit, tree);
                    add(model.trees.getElement(getCurrentPath()), positions.getStartPosition(unit, tree), end, "method_reference");
                    return super.visitMemberReference(tree, ignored);
                }
                public Void visitNewClass(NewClassTree tree, Void ignored) {
                    Tree identifier = tree.getIdentifier();
                    if (identifier instanceof ParameterizedTypeTree parameterized) identifier = parameterized.getType();
                    long start = positions.getStartPosition(unit, identifier), end = positions.getEndPosition(unit, identifier);
                    add(model.trees.getElement(getCurrentPath()), start, end, "call");
                    return super.visitNewClass(tree, ignored);
                }
            }.scan(unit, null);
        }
        beforeValidation.run();
        if (!capture().fingerprint().equals(inputs.fingerprint())) {
            close(); return new References("inputs_changed", generation, false, null, false, List.of());
        }
        String hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
        return new References(snapshot.errors ? "analysis_errors" : "resolved", generation, reused, hash,
                truncated[0], List.copyOf(references));
    }

    private static String memberDescriptor(Snapshot model, Element element) {
        TypeElement owner = owner(element);
        if (element instanceof ExecutableElement executable) {
            boolean constructor = element.getKind() == ElementKind.CONSTRUCTOR;
            if (constructor && (owner.getKind() == ElementKind.ENUM || owner.getNestingKind() == NestingKind.ANONYMOUS
                    || owner.getNestingKind() == NestingKind.LOCAL)) return null;
            var erased = (ExecutableType) model.types.erasure(executable.asType());
            StringBuilder value = new StringBuilder("(");
            if (constructor && owner.getNestingKind() == NestingKind.MEMBER && !owner.getModifiers().contains(Modifier.STATIC))
                value.append(descriptor(model, owner.getEnclosingElement().asType()));
            for (TypeMirror parameter : erased.getParameterTypes()) value.append(descriptor(model, parameter));
            return value.append(')').append(constructor ? "V" : descriptor(model, erased.getReturnType())).toString();
        }
        return descriptor(model, element.asType());
    }
    private static int rawColumn(CompilationUnitTree unit, long offset) {
        long line = unit.getLineMap().getLineNumber(offset);
        return (int) (offset - unit.getLineMap().getStartPosition(line) + 1);
    }
    public synchronized Result declaration(Path file, String owner, String name, String descriptor) throws Exception {
        return analyze(file, -1, new String[]{owner,name,descriptor});
    }
    private Result analyze(Path requested, int offset) throws Exception { return analyze(requested,offset,null); }
    private Result analyze(Path requested, int offset, String[] selector) throws Exception {
        Path file = requested.toAbsolutePath().normalize();
        Inputs inputs = capture();
        String text = inputs.sources().get(file);
        if (text == null) return status("source_not_in_module", false);
        if (offset < -1 || offset >= text.length()) return status("invalid_position", false);
        boolean reused = snapshot != null && snapshot.fingerprint.equals(inputs.fingerprint());
        if (!reused) {
            close();
            snapshot = build(inputs);
            generation++;
        }
        Result result = snapshot.errors ? status("analysis_errors", reused) : selector != null ? declaration(snapshot,file,selector,reused) : offset == -1 ? status("warmed", reused) : lookup(snapshot, file, offset, reused);
        beforeValidation.run();
        if (!capture().fingerprint().equals(inputs.fingerprint())) {
            close();
            return status("inputs_changed", false);
        }
        return result;
    }

    private Inputs capture() throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        update(digest, java.util.Objects.toString(release, ""));
        update(digest, java.util.Objects.toString(sourceLevel, ""));
        update(digest, java.util.Objects.toString(targetLevel, ""));
        Map<Path, String> sources = new LinkedHashMap<>();
        for (Path root : roots) {
            update(digest, root.toString());
            List<Path> files;
            if (Files.isRegularFile(root)) files = List.of(root);
            else if (Files.isDirectory(root)) {
                try (var stream = Files.walk(root)) {
                    files = stream.filter(Files::isRegularFile)
                            .filter(p -> p.toString().endsWith(".java")).sorted().toList();
                }
            } else files = List.of();
            for (Path file : files) {
                String text = Files.readString(file, StandardCharsets.UTF_8);
                sources.put(file, text); update(digest, file.toString()); update(digest, text);
            }
        }
        for (Path entry : classpath) {
            update(digest, entry.toString());
            if (Files.isDirectory(entry)) {
                try (var stream = Files.walk(entry)) {
                    for (Path file : stream.filter(Files::isRegularFile)
                            .filter(p -> p.toString().endsWith(".class")).sorted().toList()) {
                        update(digest, file.toString()); updateFile(digest, file);
                    }
                }
            } else if (Files.isRegularFile(entry)) updateFile(digest, entry);
            else update(digest, "absent");
        }
        return new Inputs(sources, HexFormat.of().formatHex(digest.digest()));
    }

    private static void update(MessageDigest digest, String value) {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        digest.update(java.nio.ByteBuffer.allocate(4).putInt(bytes.length).array());
        digest.update(bytes);
    }

    private static void updateFile(MessageDigest digest, Path file) throws IOException {
        // Classpath validation must not allocate one byte array per dependency JAR.
        try (var input = Files.newInputStream(file);
             var sink = new java.security.DigestOutputStream(java.io.OutputStream.nullOutputStream(), digest)) {
            input.transferTo(sink);
        }
    }

    private Snapshot build(Inputs inputs) throws Exception {
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        if (compiler == null) throw new IllegalStateException("A full JDK compiler is required");
        var diagnostics = new DiagnosticCollector<JavaFileObject>();
        var manager = compiler.getStandardFileManager(diagnostics, null, StandardCharsets.UTF_8);
        boolean retained = false;
        try {
            // Every source is frozen before javac reads it, including edits restoring mtime.
            List<JavaFileObject> files = new ArrayList<>();
            for (var entry : inputs.sources().entrySet()) {
                files.add(new SimpleJavaFileObject(entry.getKey().toUri(), JavaFileObject.Kind.SOURCE) {
                    public CharSequence getCharContent(boolean ignoreEncodingErrors) { return entry.getValue(); }
                });
            }
            List<String> options = new ArrayList<>(List.of("-proc:none", "-implicit:none"));
            if (release != null) options.addAll(List.of("--release", release));
            else options.addAll(List.of("-source", sourceLevel, "-target", targetLevel));
            for (String value : addExports) options.addAll(List.of("--add-exports", value));
            // An explicit empty classpath avoids inheriting the worker's implementation classes.
            manager.setLocationFromPaths(StandardLocation.CLASS_PATH, classpath);
            // Only explicitly captured source roots participate. Otherwise javac can
            // implicitly load untracked .java files from a classpath directory.
            manager.setLocationFromPaths(StandardLocation.SOURCE_PATH, List.of());
            JavacTask task = (JavacTask) compiler.getTask(new StringWriter(), manager, diagnostics, options, null, files);
            List<CompilationUnitTree> units = new ArrayList<>();
            task.parse().forEach(units::add);
            task.analyze();
            boolean errors = diagnostics.getDiagnostics().stream().anyMatch(d -> d.getKind() == Diagnostic.Kind.ERROR);
            var model = new Snapshot(manager, task, units, errors, inputs.fingerprint());
            retained = true;
            return model;
        } finally { if (!retained) manager.close(); }
    }

    /**
     * Compiles every source of the model into {@code output}, which is emptied first. Reports each
     * class with the source that declares it, and the sources carrying an annotation whose class
     * comes from a classpath jar that declares an annotation processor: without the processor
     * their classes may lack what it would have added.
     */
    public synchronized Compiled compile(Path output, List<String> arguments) throws Exception {
        for (String argument : arguments)
            if (!argument.equals("-parameters") && !argument.matches("-g(?::[a-z,]+)?"))
                throw new IllegalArgumentException("Unsupported compiler argument");
        Path target = output.toAbsolutePath().normalize();
        clear(target);
        Files.createDirectories(target);
        Inputs inputs = capture();
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        if (compiler == null) throw new IllegalStateException("A full JDK compiler is required");
        var diagnostics = new DiagnosticCollector<JavaFileObject>();
        Map<String, String> sourceOf = new java.util.TreeMap<>();
        try (var standard = compiler.getStandardFileManager(diagnostics, null, StandardCharsets.UTF_8)) {
            List<JavaFileObject> files = new ArrayList<>();
            for (var entry : inputs.sources().entrySet()) {
                files.add(new SimpleJavaFileObject(entry.getKey().toUri(), JavaFileObject.Kind.SOURCE) {
                    public CharSequence getCharContent(boolean ignoreEncodingErrors) { return entry.getValue(); }
                });
            }
            List<String> options = new ArrayList<>(List.of("-proc:none", "-implicit:none"));
            if (release != null) options.addAll(List.of("--release", release));
            else options.addAll(List.of("-source", sourceLevel, "-target", targetLevel));
            for (String value : addExports) options.addAll(List.of("--add-exports", value));
            options.addAll(arguments);
            standard.setLocationFromPaths(StandardLocation.CLASS_PATH, classpath);
            standard.setLocationFromPaths(StandardLocation.SOURCE_PATH, List.of());
            standard.setLocationFromPaths(StandardLocation.CLASS_OUTPUT, List.of(target));
            var manager = new ForwardingJavaFileManager<StandardJavaFileManager>(standard) {
                @Override public JavaFileObject getJavaFileForOutput(Location location, String className,
                        JavaFileObject.Kind kind, FileObject sibling) throws IOException {
                    if (kind == JavaFileObject.Kind.CLASS && sibling != null)
                        sourceOf.put(className, Path.of(sibling.toUri()).toString());
                    return super.getJavaFileForOutput(location, className, kind, sibling);
                }
            };
            JavacTask task = (JavacTask) compiler.getTask(new StringWriter(), manager, diagnostics, options, null, files);
            List<CompilationUnitTree> units = new ArrayList<>();
            task.parse().forEach(units::add);
            task.analyze();
            List<String> annotated = failed(diagnostics) ? List.of() : processorAnnotated(task, standard, units);
            if (!failed(diagnostics)) task.generate();
            if (failed(diagnostics)) {
                clear(target);
                Files.createDirectories(target);
                List<String> errors = diagnostics.getDiagnostics().stream()
                        .filter(d -> d.getKind() == Diagnostic.Kind.ERROR && d.getSource() != null)
                        .map(d -> Path.of(d.getSource().toUri()).toString()).distinct().sorted().toList();
                return new Compiled("errors", List.of(), errors, List.of());
            }
            List<CompiledClass> classes = new ArrayList<>();
            sourceOf.forEach((name, source) -> classes.add(new CompiledClass(name, source)));
            return new Compiled("ok", classes, List.of(), annotated);
        }
    }
    private static boolean failed(DiagnosticCollector<JavaFileObject> diagnostics) {
        return diagnostics.getDiagnostics().stream().anyMatch(d -> d.getKind() == Diagnostic.Kind.ERROR);
    }
    private static List<String> processorAnnotated(JavacTask task, StandardJavaFileManager manager,
            List<CompilationUnitTree> units) {
        Trees trees = Trees.instance(task);
        Elements elements = task.getElements();
        Map<String, Boolean> declaresProcessor = new java.util.HashMap<>();
        Map<String, Boolean> fromProcessorJar = new java.util.HashMap<>();
        List<String> result = new ArrayList<>();
        for (CompilationUnitTree unit : units) {
            boolean[] found = {false};
            new TreePathScanner<Void, Void>() {
                @Override public Void visitAnnotation(AnnotationTree tree, Void ignored) {
                    if (!found[0] && trees.getTypeMirror(getCurrentPath()) instanceof DeclaredType declared
                            && declared.asElement() instanceof TypeElement type) {
                        String name = elements.getBinaryName(type).toString();
                        found[0] = fromProcessorJar.computeIfAbsent(name, key -> {
                            try {
                                var file = manager.getJavaFileForInput(StandardLocation.CLASS_PATH, key, JavaFileObject.Kind.CLASS);
                                if (file == null) return false;
                                String uri = file.toUri().toString();
                                if (!uri.startsWith("jar:") || !uri.contains("!/")) return false;
                                String jar = uri.substring("jar:".length(), uri.indexOf("!/"));
                                return declaresProcessor.computeIfAbsent(jar, location -> {
                                    try (var archive = new java.util.jar.JarFile(Path.of(java.net.URI.create(location)).toFile())) {
                                        return archive.getEntry("META-INF/services/javax.annotation.processing.Processor") != null;
                                    } catch (IOException | RuntimeException unreadable) { return true; }
                                });
                            } catch (IOException | RuntimeException unknown) { return true; }
                        });
                    }
                    return super.visitAnnotation(tree, ignored);
                }
            }.scan(unit, null);
            if (found[0]) result.add(Path.of(unit.getSourceFile().toUri()).toString());
        }
        return result.stream().sorted().toList();
    }
    private static void clear(Path directory) throws IOException {
        if (!Files.isDirectory(directory)) return;
        try (var files = Files.walk(directory)) {
            for (Path file : files.sorted(Comparator.reverseOrder()).toList())
                if (!file.equals(directory)) Files.delete(file);
        }
    }

    private Result lookup(Snapshot model, Path file, int offset, boolean reused) {
        var unit = model.units.stream().filter(u -> Path.of(u.getSourceFile().toUri()).equals(file))
                .findFirst().orElse(null);
        if (unit == null) return status("source_not_in_module", reused);
        List<Candidate> candidates = new ArrayList<>();
        var positions = model.trees.getSourcePositions();
        new TreePathScanner<Void, Void>() {
            void consider(Tree node, Element element, long start, long end, int priority) {
                if (element != null && start >= 0 && start <= offset && offset < end)
                    candidates.add(new Candidate(element, end - start, priority));
            }
            public Void visitIdentifier(IdentifierTree tree, Void ignored) {
                consider(tree, model.trees.getElement(getCurrentPath()), positions.getStartPosition(unit, tree),
                        positions.getEndPosition(unit, tree), 0);
                return super.visitIdentifier(tree, ignored);
            }
            public Void visitMemberSelect(MemberSelectTree tree, Void ignored) {
                long end = positions.getEndPosition(unit, tree);
                consider(tree, model.trees.getElement(getCurrentPath()), end - tree.getIdentifier().length(), end, 0);
                return super.visitMemberSelect(tree, ignored);
            }
            public Void visitMemberReference(MemberReferenceTree tree, Void ignored) {
                long end = positions.getEndPosition(unit, tree);
                consider(tree, model.trees.getElement(getCurrentPath()), end - tree.getName().length(), end, 0);
                return super.visitMemberReference(tree, ignored);
            }
            public Void visitNewClass(NewClassTree tree, Void ignored) {
                Tree identifier = tree.getIdentifier();
                if (identifier instanceof ParameterizedTypeTree parameterized) identifier = parameterized.getType();
                long start = positions.getStartPosition(unit, identifier), end = positions.getEndPosition(unit, identifier);
                if (identifier instanceof MemberSelectTree select) start = end - select.getIdentifier().length();
                consider(tree, model.trees.getElement(getCurrentPath()), start, end, 1);
                return super.visitNewClass(tree, ignored);
            }
        }.scan(unit, null);
        Candidate candidate = candidates.stream().min(Comparator.comparingLong(Candidate::width)
                .thenComparing(Comparator.comparingInt(Candidate::priority).reversed())).orElse(null);
        if (candidate == null) return status("unresolved", reused);
        return describe(model,candidate.element(),reused);
    }

    private Result declaration(Snapshot model, Path file, String[] selector, boolean reused) {
        List<Element> matches = new ArrayList<>();
        for (var unit : model.units) if (Path.of(unit.getSourceFile().toUri()).equals(file)) {
            new TreePathScanner<Void,Void>() {
                private void consider(Element e) {
                    if (e != null && owner(e) != null
                            && model.elements.getBinaryName(owner(e)).toString().equals(selector[0])
                            && e.getSimpleName().toString().equals(selector[1])
                            && selector[2].equals(memberDescriptor(model,e))) matches.add(e);
                }
                public Void visitMethod(MethodTree tree, Void ignored) {
                    consider(model.trees.getElement(getCurrentPath()));
                    return super.visitMethod(tree,ignored);
                }
                public Void visitVariable(VariableTree tree, Void ignored) {
                    Element e=model.trees.getElement(getCurrentPath());
                    if(e != null && e.getKind()==ElementKind.FIELD) consider(e);
                    return super.visitVariable(tree,ignored);
                }
            }.scan(unit,null);
        }
        return matches.size()==1 ? describe(model,matches.get(0),reused) : status("declaration_not_found",reused);
    }
    private Result describe(Snapshot model, Element element, boolean reused) {
        var positions=model.trees.getSourcePositions();
        if (element.getKind() == ElementKind.LOCAL_VARIABLE || element.getKind() == ElementKind.PARAMETER
                || element.getKind() == ElementKind.EXCEPTION_PARAMETER || element.getKind() == ElementKind.TYPE_PARAMETER
                || element.getKind() == ElementKind.BINDING_VARIABLE)
            return new Result("local", null, element.getKind().name(), element.getSimpleName().toString(), null, null,
                    -1, -1, -1, -1, generation, reused);
        TypeElement owner = owner(element);
        if (owner == null) return status("unresolved", reused);
        String name = element.getSimpleName().toString(), kind;
        String descriptor = null;
        if (element instanceof ExecutableElement executable) {
            boolean constructor = element.getKind() == ElementKind.CONSTRUCTOR;
            if (constructor && (owner.getKind() == ElementKind.ENUM || owner.getNestingKind() == NestingKind.ANONYMOUS || owner.getNestingKind() == NestingKind.LOCAL))
                return status("captured_constructor_descriptor_unknown", reused);
            kind = constructor ? "CONSTRUCTOR" : "METHOD";
            if (constructor) name = owner.getSimpleName().toString();
            var erased = (ExecutableType) model.types.erasure(executable.asType());
            StringBuilder value = new StringBuilder("(");
            if (constructor && owner.getNestingKind() == NestingKind.MEMBER && !owner.getModifiers().contains(Modifier.STATIC))
                value.append(descriptor(model, owner.getEnclosingElement().asType()));
            for (TypeMirror parameter : erased.getParameterTypes()) value.append(descriptor(model, parameter));
            value.append(')').append(constructor ? "V" : descriptor(model, erased.getReturnType()));
            descriptor = value.toString();
        } else if (element instanceof TypeElement) kind = "CLASS";
        else if (element instanceof VariableElement) {
            kind = "FIELD"; descriptor = descriptor(model, element.asType());
        } else return status("unresolved", reused);
        TreePath declaration = model.trees.getPath(element);
        String source = declaration == null ? null : Path.of(declaration.getCompilationUnit().getSourceFile().toUri()).toString();
        int startLine = -1, startColumn = -1, endLine = -1, endColumn = -1;
        if (declaration != null) {
            var declarationUnit = declaration.getCompilationUnit();
            long start = positions.getStartPosition(declarationUnit, declaration.getLeaf());
            long end = positions.getEndPosition(declarationUnit, declaration.getLeaf());
            if (start >= 0 && end > start && declarationUnit.getLineMap() != null) {
                startLine = (int) declarationUnit.getLineMap().getLineNumber(start);
                startColumn = rawColumn(declarationUnit, start);
                endLine = (int) declarationUnit.getLineMap().getLineNumber(end);
                endColumn = rawColumn(declarationUnit, end);
            }
        }
        return new Result("resolved", model.elements.getBinaryName(owner).toString(), kind, name, descriptor, source,
                startLine, startColumn, endLine, endColumn, generation, reused);
    }

    private static TypeElement owner(Element element) {
        while (element != null && !(element instanceof TypeElement)) element = element.getEnclosingElement();
        return (TypeElement) element;
    }

    private static String descriptor(Snapshot model, TypeMirror type) {
        TypeMirror erased = model.types.erasure(type);
        return switch (erased.getKind()) {
            case BOOLEAN -> "Z"; case BYTE -> "B"; case SHORT -> "S"; case INT -> "I";
            case LONG -> "J"; case CHAR -> "C"; case FLOAT -> "F"; case DOUBLE -> "D"; case VOID -> "V";
            case ARRAY -> "[" + descriptor(model, ((ArrayType) erased).getComponentType());
            case DECLARED -> "L" + model.elements.getBinaryName((TypeElement) ((DeclaredType) erased).asElement()).toString().replace('.', '/') + ";";
            default -> throw new IllegalArgumentException("Unsupported descriptor type: " + erased.getKind());
        };
    }

    private Result status(String status, boolean reused) {
        return new Result(status, null, null, null, null, null, -1, -1, -1, -1, generation, reused);
    }
    public synchronized int closedSnapshots() { return closedSnapshots; }
    public synchronized void close() throws IOException {
        if (snapshot != null) {
            Snapshot old = snapshot; snapshot = null; closedSnapshots++; old.close();
        }
    }
}

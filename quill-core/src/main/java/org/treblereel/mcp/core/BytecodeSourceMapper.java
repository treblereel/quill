package org.treblereel.mcp.core;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.Opcodes;
import org.treblereel.mcp.diagnostics.QuillLog;

/** Maps JVM classes to sources using the compiler-emitted SourceFile attribute. */
final class BytecodeSourceMapper {
    private static final String JAVA_IDENTIFIER =
            "\\p{javaJavaIdentifierStart}\\p{javaJavaIdentifierPart}*";
    private static final java.util.regex.Pattern JAVA_PACKAGE =
            java.util.regex.Pattern.compile(
                    "\\bpackage\\s+("
                            + JAVA_IDENTIFIER
                            + "(?:\\s*\\.\\s*"
                            + JAVA_IDENTIFIER
                            + ")*)\\s*;");

    private BytecodeSourceMapper() {}

    static Map<String, Path> map(ClassFileSnapshot snapshot, List<Path> sourceRoots) {
        Map<String, List<Path>> sources = sourcesByRelativePath(sourceRoots);
        Map<String, Path> result = new HashMap<>();
        // Each class's header is read on its own; the first mapping per name still wins in entry
        // order (caseflows: 13.9k headers took 0.7-1.1 s one after another).
        List<ClassFileSnapshot.Entry> entries = snapshot.entries();
        ClassSource[] classSources = new ClassSource[entries.size()];
        java.util.stream.IntStream.range(0, entries.size())
                .parallel()
                .forEach(i -> classSources[i] = classSource(entries.get(i)));
        for (int i = 0; i < entries.size(); i++) {
            ClassFileSnapshot.Entry entry = entries.get(i);
            ClassSource classSource = classSources[i];
            if (classSource == null) continue;
            Path source = select(sources.get(classSource.relativeSource()), entry);
            if (source != null) result.putIfAbsent(classSource.className(), source);
        }
        return Map.copyOf(result);
    }

    static Path source(ClassFileSnapshot.Entry entry, List<Path> sourceRoots) {
        return source(entry, sourcesByRelativePath(sourceRoots));
    }

    static Path source(ClassFileSnapshot.Entry entry, Map<String, List<Path>> sources) {
        ClassSource classSource = classSource(entry);
        return classSource == null
                ? null
                : select(sources.get(classSource.relativeSource()), entry);
    }

    private static ClassSource classSource(ClassFileSnapshot.Entry entry) {
        try {
            ClassReader reader = new ClassReader(entry.bytecode());
            String className = reader.getClassName().replace('/', '.');
            String packagePath = packagePath(reader.getClassName());
            String[] sourceFile = new String[1];
            reader.accept(
                    new ClassVisitor(Opcodes.ASM9) {
                        @Override
                        public void visitSource(String source, String debug) {
                            sourceFile[0] = source;
                        }
                    },
                    ClassReader.SKIP_CODE | ClassReader.SKIP_FRAMES);
            if (sourceFile[0] == null || sourceFile[0].isBlank()) return null;
            String relative =
                    packagePath.isEmpty() ? sourceFile[0] : packagePath + "/" + sourceFile[0];
            return new ClassSource(className, relative);
        } catch (RuntimeException ignored) {
            QuillLog.swallowed(ignored);
            // The regular indexer reports malformed bytecode; source mapping stays best effort.
            return null;
        }
    }

    private static String packagePath(String internalClassName) {
        int separator = internalClassName.lastIndexOf('/');
        return separator < 0 ? "" : internalClassName.substring(0, separator);
    }

    static Map<String, List<Path>> sourcesByRelativePath(List<Path> sourceRoots) {
        Map<String, List<Path>> result = new LinkedHashMap<>();
        for (Path root : sourceRoots) {
            if (!Files.isDirectory(root)) continue;
            SourceContentCache.Volume volume = SourceContentCache.volume(root);
            try (Stream<Path> files = Files.walk(root)) {
                files.filter(Files::isRegularFile)
                        .filter(JvmSourceFiles::isSourceFile)
                        .sorted()
                        .forEach(
                                path -> {
                                    String relative =
                                            root.relativize(path).toString().replace('\\', '/');
                                    String pkg;
                                    try {
                                        // Read again only when the file changed (see
                                        // SourceContentCache).
                                        pkg =
                                                SourceContentCache.hash(
                                                        path,
                                                        volume,
                                                        BytecodeSourceMapper::declaredPackage,
                                                        SourceContentCache.PACKAGES);
                                    } catch (IOException ignored) {
                                        return;
                                    }
                                    if (path.toString().endsWith(".kt"))
                                        relative =
                                                (pkg.isEmpty() ? "" : pkg.replace('.', '/') + "/")
                                                        + path.getFileName();
                                    else if (!pkg.equals(NO_PACKAGE))
                                        relative = pkg.replace('.', '/') + "/" + path.getFileName();
                                    result.computeIfAbsent(relative, key -> new ArrayList<>())
                                            .add(path);
                                });
            } catch (IOException ignored) {
                // Unreadable roots simply cannot contribute source mappings.
            }
        }
        return result;
    }

    private static final String NO_PACKAGE = "-";

    /** The package a source declares; for Java "-" when it declares none the scanner can read. */
    private static String declaredPackage(Path path) throws IOException {
        if (path.toString().endsWith(".kt"))
            return KotlinSourceText.packageName(Files.readString(path));
        var declaration = JAVA_PACKAGE.matcher(KotlinSourceText.code(Files.readString(path)));
        return declaration.find() ? declaration.group(1).replaceAll("\\s", "") : NO_PACKAGE;
    }

    private static Path select(List<Path> paths, ClassFileSnapshot.Entry entry) {
        if (paths == null) return null;
        List<Path> candidates = new ArrayList<>(new LinkedHashSet<>(paths));
        Path output = entry.classesDirectory().toAbsolutePath().normalize();
        Path module = output;
        while (module != null
                && module.getFileName() != null
                && !module.getFileName().toString().equals("build")
                && !module.getFileName().toString().equals("target")) module = module.getParent();
        if (module != null && module.getParent() != null) {
            Path owner = module.getParent();
            var local =
                    candidates.stream()
                            .filter(path -> path.toAbsolutePath().normalize().startsWith(owner))
                            .toList();
            if (local.isEmpty()) return null;
            candidates = new ArrayList<>(local);
            String set =
                    output.toString().replace('\\', '/').matches(".*/(?:test|test-classes)$")
                            ? "test"
                            : "main";
            var sameSet =
                    candidates.stream()
                            .filter(
                                    path ->
                                            path.toString()
                                                    .replace('\\', '/')
                                                    .contains("/" + set + "/"))
                            .toList();
            if (!sameSet.isEmpty()) candidates = new ArrayList<>(sameSet);
            else
                candidates.removeIf(
                        path ->
                                path.toString()
                                        .replace('\\', '/')
                                        .matches(".*/src/(?:main|test)/.*"));
        }
        // Duplicate declarations must remain unresolved instead of picking a random file.
        return candidates.size() == 1 ? candidates.getFirst() : null;
    }

    private record ClassSource(String className, String relativeSource) {}
}

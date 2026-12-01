package org.treblereel.mcp.javac;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

/** Versioned, dependency-free transport. No build code or annotation processors are executed. */
public final class JavaWorker {
    private static String encode(String value) {
        return value == null ? "-" : Base64.getEncoder().encodeToString(value.getBytes(StandardCharsets.UTF_8));
    }
    private static List<Path> paths(Properties settings, String prefix) {
        return strings(settings, prefix).stream().map(Path::of).toList();
    }
    private static List<String> strings(Properties settings, String prefix) {
        int count = Integer.parseInt(settings.getProperty(prefix + ".count"));
        if (count < 0 || count > 8192) throw new IllegalArgumentException("Input limit");
        List<String> result = new ArrayList<>();
        for (int i = 0; i < count; i++) result.add(settings.getProperty(prefix + "." + i));
        return result;
    }
    public static void main(String[] args) throws Exception {
        var models = new LinkedHashMap<String, JavaPositionResolver>(4, 0.75f, true);
        try (var reader = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8))) {
            System.out.println("QUILL_JAVA_7");
            for (String line; (line = reader.readLine()) != null;) {
                try {
                    var parts = line.split("\t", -1);
                    if ((parts.length != 4 && parts.length != 5) || line.length() > 1_500_000) throw new IllegalArgumentException("Invalid request");
                    String key = decode(parts[0]);
                    JavaPositionResolver model = models.get(key);
                    if (model == null) {
                        Properties settings = new Properties();
                        settings.load(new StringReader(decode(parts[1])));
                        model = new JavaPositionResolver(paths(settings, "roots"), paths(settings, "classpath"),
                                settings.getProperty("release"), settings.getProperty("source"), settings.getProperty("target"),
                                strings(settings, "addExports"));
                        models.put(key, model);
                        if (models.size() > 2) {
                            var eldest = models.entrySet().iterator().next();
                            eldest.getValue().close(); models.remove(eldest.getKey());
                        }
                    }
                    Path file = Path.of(decode(parts[2]));
                    int offset = Integer.parseInt(parts[3]);
                    if (offset == -4) {
                        if (parts.length != 5) throw new IllegalArgumentException("Output directory required");
                        Properties settings = new Properties();
                        settings.load(new StringReader(decode(parts[1])));
                        var result = model.compile(Path.of(decode(parts[4])),
                                settings.containsKey("arguments.count") ? strings(settings, "arguments") : List.of());
                        Properties values = new Properties();
                        values.setProperty("status", result.status());
                        values.setProperty("class.count", Integer.toString(result.classes().size()));
                        for (int i = 0; i < result.classes().size(); i++)
                            values.setProperty("class." + i, result.classes().get(i).binaryName() + "\t" + result.classes().get(i).sourceFile());
                        values.setProperty("error.count", Integer.toString(result.errorFiles().size()));
                        for (int i = 0; i < result.errorFiles().size(); i++) values.setProperty("error." + i, result.errorFiles().get(i));
                        values.setProperty("annotated.count", Integer.toString(result.processorAnnotated().size()));
                        for (int i = 0; i < result.processorAnnotated().size(); i++) values.setProperty("annotated." + i, result.processorAnnotated().get(i));
                        var serialized = new StringWriter(); values.store(serialized, "compiled");
                        System.out.println("COMPILED\t" + encode(serialized.toString()));
                        continue;
                    }
                    if (offset == -2) {
                        var result = model.references(file);
                        Properties values = new Properties();
                        values.setProperty("status", result.status());
                        values.setProperty("generation", Long.toString(result.generation()));
                        values.setProperty("reused", Boolean.toString(result.reused()));
                        values.setProperty("truncated", Boolean.toString(result.truncated()));
                        if (result.sourceHash() != null) values.setProperty("source_hash", result.sourceHash());
                        values.setProperty("count", Integer.toString(result.references().size()));
                        for (int i = 0; i < result.references().size(); i++) {
                            var reference = result.references().get(i);
                            values.setProperty("reference." + i, String.join("\t", reference.owner(), reference.kind(), reference.name(),
                                    reference.descriptor(), reference.callerOwner(), reference.callerName(), reference.callerDescriptor(), reference.access(),
                                    Integer.toString(reference.line()), Integer.toString(reference.column()),
                                    Integer.toString(reference.endLine()), Integer.toString(reference.endColumn())));
                        }
                        var serialized = new StringWriter(); values.store(serialized, "references");
                        System.out.println("REFERENCES\t" + encode(serialized.toString()));
                        continue;
                    }
                    JavaPositionResolver.Result result;
                    if (offset == -3 && parts.length == 5) {
                        String[] selector=decode(parts[4]).split("\t",-1);
                        if (selector.length!=3) throw new IllegalArgumentException("Invalid selector");
                        result=model.declaration(file,selector[0],selector[1],selector[2]);
                    } else {
                        if(parts.length!=4) throw new IllegalArgumentException("Unexpected selector");
                        result=offset == -1 ? model.warm(file) : model.resolve(file, offset);
                    }
                    System.out.println(String.join("\t", result.status(), encode(result.owner()), encode(result.kind()),
                            encode(result.name()), encode(result.descriptor()), encode(result.declarationFile()),
                            Integer.toString(result.startLine()), Integer.toString(result.startColumn()),
                            Integer.toString(result.endLine()), Integer.toString(result.endColumn()),
                            Long.toString(result.generation()), Boolean.toString(result.reused())));
                } catch (Exception error) { System.out.println("ERROR\t" + error.getClass().getSimpleName()); }
            }
        } finally {
            for (var model : models.values()) model.close();
        }
    }
    private static String decode(String value) { return new String(Base64.getDecoder().decode(value), StandardCharsets.UTF_8); }
}

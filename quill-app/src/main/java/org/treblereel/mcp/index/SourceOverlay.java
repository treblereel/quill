package org.treblereel.mcp.index;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import org.treblereel.mcp.core.ClassFileSnapshot;
import org.treblereel.mcp.core.Json;
import org.treblereel.mcp.diagnostics.QuillLog;
import org.treblereel.mcp.model.IndexDrift;

/**
 * Classes of Java sources nobody built in this checkout, compiled by Quill itself. After a merge
 * from a worktree the build outputs are older than the merged sources; the changed source sets
 * are compiled into {@code .quill/source-overlay} with the captured compiler settings, and the
 * classes of the changed files replace the stale ones in the snapshot an indexing run reads.
 * Annotation processors and project code never run and nothing is written to a build directory.
 * A source the overlay cannot compile faithfully keeps its previous hash in the index, so it
 * stays among the changes since the index.
 */
public final class SourceOverlay {
    /** Metadata key of what a generation took from sources. */
    public static final String METADATA = "source_overlay";

    private static final ObjectMapper JSON = Json.MAPPER;
    private static final String DIRECTORY = ".quill/source-overlay";

    /**
     * Compiles a source set from its compiler capture. The implementation lives with the javac
     * worker; without one no source is taken from sources.
     */
    public interface Compiler {
        /** The validated request of the source set holding {@code anchor}, or a status object. */
        JsonNode request(Path root, Path anchor, Map<Path, Path> overlayBefore);

        JsonNode compile(Path root, Path anchor, Path output, Map<Path, Path> overlayBefore);
    }

    private static volatile Compiler compiler;

    /** Registered once by the process that owns the javac worker. */
    public static void use(Compiler implementation) {
        compiler = implementation;
    }

    private SourceOverlay() {}

    /**
     * @param classFiles the snapshot to index
     * @param inputHashes the source hashes the generation records
     * @param metadata the {@link #METADATA} value, or null when no source was unbuilt
     */
    record Result(
            ClassFileSnapshot classFiles,
            Map<String, String> inputHashes,
            String metadata,
            long millis) {}

    /** One source set with unbuilt sources and the compile request of its capture. */
    private static final class Unit {
        final String module;
        final String sourceSet;
        final JsonNode request;
        /** The build's output directory: its real path, and as the snapshot names it. */
        final Path output;
        final Path snapshotDirectory;
        final Path overlay;
        final Set<String> sources = new LinkedHashSet<>();
        final List<String> files = new ArrayList<>();
        String key;
        boolean compiled;
        /** Has no unbuilt source; compiled because a module it compiles against changed its API. */
        boolean downstream;

        Unit(String module, String sourceSet, JsonNode request, Path output,
                Path snapshotDirectory, Path overlay) {
            this.snapshotDirectory = snapshotDirectory;
            this.module = module;
            this.sourceSet = sourceSet;
            this.request = request;
            this.output = output;
            this.overlay = overlay;
            request.path("sources").forEach(source -> sources.add(source.asText()));
        }
    }

    static Result apply(
            Path projectRoot,
            ProjectLayout.ClassesDiscovery discovery,
            ClassFileSnapshot disk,
            Map<String, String> current,
            Map<String, String> baseMetadata) {
        long started = System.nanoTime();
        Result identity = new Result(disk, current, null, 0);
        Compiler javac = compiler;
        if (baseMetadata == null || javac == null) return identity;
        Set<String> candidates = new TreeSet<>();
        try {
            Path root = projectRoot.toRealPath();
            Map<String, String> base = strings(baseMetadata.get("source_input_hashes"));
            if (base == null) return identity;
            JsonNode previous = JSON.readTree(baseMetadata.getOrDefault(METADATA, "{}"));
            // A class written before the index was taken cannot hold a change made since.
            long indexedAt = java.time.Instant.parse(baseMetadata.get("indexed_at")).toEpochMilli();

            for (var entry : current.entrySet())
                if (entry.getKey().endsWith(".java")
                        && !entry.getKey().endsWith("/package-info.java")
                        && !entry.getKey().endsWith("/module-info.java")
                        && !entry.getValue().equals(base.get(entry.getKey())))
                    candidates.add(entry.getKey());
            previous.path("files").forEach(file -> candidates.add(file.asText()));
            previous.path("fallback").fieldNames().forEachRemaining(candidates::add);
            candidates.removeIf(path -> !current.containsKey(path));
            Set<String> gone = new TreeSet<>();
            for (String path : base.keySet())
                if (path.endsWith(".java") && !current.containsKey(path)) gone.add(path);
            previous.path("removed").forEach(file -> gone.add(file.asText()));
            gone.removeIf(current::containsKey);
            if (candidates.isEmpty() && gone.isEmpty()) return identity;

            Map<String, String> fallback = new TreeMap<>();
            // What the compiler capture said for a fallback, to tell a stale capture from a
            // missing jar when reading telemetry.
            Map<String, String> details = new TreeMap<>();
            Map<String, Unit> units = new LinkedHashMap<>();
            Map<String, Unit> unitOf = new HashMap<>();
            int unbuilt = 0;
            for (String path : candidates) {
                Path file = root.resolve(path);
                Unit unit = null;
                for (Unit known : units.values())
                    if (known.sources.contains(file.toString())) unit = known;
                if (unit == null) {
                    JsonNode request = javac.request(root, file, Map.of());
                    if (!request.has("sources")) {
                        // Without a capture the usual layout says where the build writes the
                        // class; a layout Quill cannot read is taken as built, as before.
                        Path built = conventionalClassFile(root, discovery, path);
                        if (built != null && !built(built, file, indexedAt, current, base, path)) {
                            fallback.put(path, "capture_unavailable");
                            details.put(path, request.path("status").asText());
                            unbuilt++;
                        }
                        continue;
                    }
                    String module = relative(root, Path.of(request.path("module").asText()));
                    String set = request.path("source_set").asText();
                    Path snapshotDirectory =
                            output(discovery, Path.of(request.path("module").asText()), set);
                    if (snapshotDirectory == null) {
                        Path built = conventionalClassFile(root, discovery, path);
                        if (built != null && !built(built, file, indexedAt, current, base, path)) {
                            fallback.put(path, "capture_unavailable");
                            details.put(path, "output_unknown");
                            unbuilt++;
                        }
                        continue;
                    }
                    unit =
                            new Unit(
                                    module,
                                    set,
                                    request,
                                    snapshotDirectory.toRealPath(),
                                    snapshotDirectory,
                                    root.resolve(DIRECTORY)
                                            .resolve(module.equals(".") ? "_root" : module)
                                            .resolve(set)
                                            .resolve("classes"));
                    units.put(module + ":" + set, unit);
                }
                Path classFile = classFile(unit, file);
                if (classFile != null && built(classFile, file, indexedAt, current, base, path))
                    continue;
                unit.files.add(path);
                unitOf.put(path, unit);
                unbuilt++;
            }

            // Classes of deleted sources stay in the output until a build removes them.
            Map<Path, Set<String>> removedClasses = new HashMap<>();
            List<String> removed = new ArrayList<>();
            Set<String> diskClasses = disk.classHashes().keySet();
            for (String path : gone) {
                for (var output : discovery.outputs()) {
                    String prefix = relative(root, output.moduleDirectory());
                    String inside =
                            (prefix.equals(".") ? "" : prefix + "/")
                                    + "src/"
                                    + output.sourceSet()
                                    + "/java/";
                    if (!path.startsWith(inside)) continue;
                    String name =
                            path.substring(inside.length(), path.length() - ".java".length());
                    if (!Files.isRegularFile(output.directory().resolve(name + ".class"))) continue;
                    String top = name.replace('/', '.');
                    Set<String> names =
                            removedClasses.computeIfAbsent(
                                    output.directory().toAbsolutePath().normalize(),
                                    ignored -> new TreeSet<>());
                    names.addAll(declaredBy(output.directory(), top, diskClasses));
                    removed.add(path);
                }
            }
            if (unbuilt == 0 && removed.isEmpty()) return identity;

            boolean limit = unbuilt > IndexDrift.MAX_FILES;
            Map<String, Unit> done = new LinkedHashMap<>();
            ClassFileSnapshot result = disk;
            Set<String> classes = new TreeSet<>();
            List<String> files = new ArrayList<>();
            // Compiled with settings captured before a build file changed.
            Set<String> staleSettings = new TreeSet<>();
            // Unchanged sources whose classes the compile wrote differently from the build.
            Set<String> dependents = new TreeSet<>();
            // Modules compiled because one they compile against changed a signature, and those of
            // them that could not be compiled against it.
            Set<String> unchecked = new TreeSet<>();
            // Build outputs of source sets that fell back: compiled against, they are stale.
            Set<Path> fellBack = new java.util.HashSet<>();
            List<Unit> round = ordered(units.values());
            for (int rounds = 0; !round.isEmpty(); rounds++) {
            // Build outputs whose classes the compile changed in more than code: what compiles
            // against them may compile differently too.
            Set<Path> apiChanged = new java.util.HashSet<>();
            for (Unit unit : round) {
                if (unit.files.isEmpty() && !unit.downstream) continue;
                String reason = limit ? "limit" : unitFallback(root, unit, current);
                if (reason == null) {
                    for (JsonNode entry : unit.request.path("classpath"))
                        if (fellBack.contains(outputOf(entry))) reason = "upstream_fallback";
                }
                if (reason == null && !safeOverlay(root, unit)) reason = "unsafe_output";
                JsonNode compiled = null;
                if (reason == null) {
                    compiled = compile(javac, root, unit, done, disk.fingerprint());
                    if (!compiled.has("classes")) {
                        reason =
                                transientFailure(compiled)
                                        ? TRANSIENT
                                        : "capture_unavailable";
                        for (String path : unit.files)
                            details.put(path, compiled.path("status").asText());
                    }
                    else if (!compiled.path("status").asText().equals("ok"))
                        reason = "compile_error";
                }
                if (reason != null) {
                    for (String path : unit.files) fallback.put(path, reason);
                    if (unit.downstream) unchecked.add(unit.module + ":" + unit.sourceSet);
                    fellBack.add(unit.output);
                    continue;
                }
                unit.compiled = true;
                done.put(unit.module + ":" + unit.sourceSet, unit);
                Set<String> annotated = new TreeSet<>();
                if (!unit.request.path("proc").asText().equals("none"))
                    compiled.path("annotated").forEach(file -> annotated.add(file.asText()));
                Map<String, String> absolute = new HashMap<>();
                for (String path : unit.files) {
                    String file = root.resolve(path).toString();
                    if (annotated.contains(file)) fallback.put(path, "processor_annotation");
                    else absolute.put(file, path);
                }
                Map<String, byte[]> replaced = new HashMap<>();
                for (JsonNode item : compiled.path("classes")) {
                    String source = item.path("source").asText();
                    String name = item.path("name").asText();
                    byte[] bytes =
                            Files.readAllBytes(
                                    unit.overlay.resolve(name.replace('.', '/') + ".class"));
                    Path built = unit.output.resolve(name.replace('.', '/') + ".class");
                    if (absolute.containsKey(source)) {
                        replaced.put(name, bytes);
                        if (Files.isRegularFile(built) && !sameApi(bytes, Files.readAllBytes(built)))
                            apiChanged.add(unit.output);
                        continue;
                    }
                    // A class of an unchanged source compiles differently when what it uses
                    // changed: the bytes on disk still name the old members.
                    if (annotated.contains(source) || !Path.of(source).startsWith(root)) continue;
                    String path = relative(root, Path.of(source));
                    if (!current.containsKey(path) || fallback.containsKey(path)) continue;
                    if (!Files.isRegularFile(built)) continue;
                    byte[] before = Files.readAllBytes(built);
                    if (sameCode(bytes, before)) continue;
                    if (!sameApi(bytes, before)) apiChanged.add(unit.output);
                    replaced.put(name, bytes);
                    dependents.add(path);
                    if (unit.request.path("settings_stale").asBoolean()) staleSettings.add(path);
                }
                // A nested class the new source no longer declares is still in the output.
                Set<String> dropped =
                        removedClasses.computeIfAbsent(
                                unit.snapshotDirectory,
                                ignored -> new TreeSet<>());
                for (String path : absolute.values()) {
                    Path classFile = classFile(unit, root.resolve(path));
                    if (classFile == null) continue;
                    String top =
                            unit.output
                                    .relativize(classFile)
                                    .toString()
                                    .replace('\\', '/')
                                    .replaceAll("\\.class$", "")
                                    .replace('/', '.');
                    for (String known : declaredBy(unit.output, top, diskClasses))
                        if (!replaced.containsKey(known)) dropped.add(known);
                    files.add(path);
                    if (unit.request.path("settings_stale").asBoolean()) staleSettings.add(path);
                }
                classes.addAll(replaced.keySet());
                result = result.overlay(unit.snapshotDirectory, replaced, dropped);
                removedClasses.remove(unit.snapshotDirectory);
            }
            round =
                    apiChanged.isEmpty() || rounds >= MAX_DOWNSTREAM_ROUNDS
                            ? List.of()
                            : ordered(downstream(root, discovery, javac, current, units, apiChanged));
            }
            for (var entry : removedClasses.entrySet())
                if (!entry.getValue().isEmpty())
                    result = result.overlay(entry.getKey(), Map.of(), entry.getValue());

            Map<String, String> recorded = new TreeMap<>(current);
            ObjectNode metadata = JSON.createObjectNode();
            var unitNames = metadata.putArray("units");
            done.keySet().forEach(unitNames::add);
            metadata.set("files", JSON.valueToTree(new TreeSet<>(files)));
            metadata.set("classes", JSON.valueToTree(classes));
            metadata.set("removed", JSON.valueToTree(removed));
            metadata.set("stale_settings", JSON.valueToTree(staleSettings));
            metadata.set("dependents", JSON.valueToTree(dependents));
            if (!unchecked.isEmpty()) metadata.set("dependents_unchecked", JSON.valueToTree(unchecked));
            ObjectNode failed = metadata.putObject("fallback");
            for (var entry : fallback.entrySet()) {
                String path = entry.getKey(), hash = current.get(path), known = base.get(path);
                // The index keeps a hash the file does not have, so it stays a change since the
                // index; a file indexed from its source before has no older hash to keep.
                if (known == null) recorded.remove(path);
                else recorded.put(path, known.equals(hash) ? sha256("quill:unbuilt:" + hash) : known);
                ObjectNode item =
                        failed.putObject(path).put("reason", entry.getValue()).put("sha256", hash);
                if (details.containsKey(path)) item.put("detail", details.get(path));
            }
            long millis = (System.nanoTime() - started) / 1_000_000L;
            metadata.put("overlay_ms", millis);
            return new Result(result, recorded, metadata.toString(), millis);
        } catch (IOException | RuntimeException unavailable) {
            QuillLog.info("Source overlay failed: " + unavailable);
            QuillLog.swallowed(unavailable);
            return failed(disk, current, baseMetadata, candidates, unavailable, started);
        }
    }

    /**
     * A run that gave up: the stale classes are indexed as they are, and the sources it was
     * looking at stay changes since the index, so a later run looks at them again.
     */
    private static Result failed(
            ClassFileSnapshot disk,
            Map<String, String> current,
            Map<String, String> baseMetadata,
            Set<String> candidates,
            Exception cause,
            long started) {
        Map<String, String> known;
        try {
            known = strings(baseMetadata.get("source_input_hashes"));
        } catch (IOException | RuntimeException unreadable) {
            QuillLog.swallowed(unreadable);
            known = null;
        }
        if (known == null || candidates.isEmpty()) return new Result(disk, current, null, 0);
        Map<String, String> recorded = new TreeMap<>(current);
        ObjectNode metadata = JSON.createObjectNode();
        for (String field : List.of("units", "files", "classes", "removed", "stale_settings", "dependents"))
            metadata.putArray(field);
        ObjectNode fallback = metadata.putObject("fallback");
        for (String path : candidates) {
            String hash = current.get(path), base = known.get(path);
            if (hash == null) continue;
            if (base == null) recorded.remove(path);
            else recorded.put(path, base.equals(hash) ? sha256("quill:unbuilt:" + hash) : base);
            fallback.putObject(path)
                    .put("reason", FAILED)
                    .put("sha256", hash)
                    .put("detail", cause.getClass().getSimpleName());
        }
        long millis = (System.nanoTime() - started) / 1_000_000L;
        metadata.put("overlay_ms", millis);
        return new Result(disk, recorded, metadata.toString(), millis);
    }

    /** A fallback reason of a run that failed as a whole; a later run looks again. */
    static final String FAILED = "overlay_failed";

    /**
     * Whether two class files hold the same declarations and code. Debug tables are left out: a
     * build writes them by its own settings, which the compiler capture does not record.
     */
    static boolean sameCode(byte[] first, byte[] second) {
        if (java.util.Arrays.equals(first, second)) return true;
        try {
            return java.util.Arrays.equals(withoutDebug(first), withoutDebug(second));
        } catch (RuntimeException unreadable) {
            QuillLog.swallowed(unreadable);
            return false;
        }
    }

    private static byte[] withoutDebug(byte[] bytes) {
        var writer = new org.objectweb.asm.ClassWriter(0);
        new org.objectweb.asm.ClassReader(bytes)
                .accept(writer, org.objectweb.asm.ClassReader.SKIP_DEBUG);
        return writer.toByteArray();
    }

    /**
     * Whether an indexing run would take something new from sources: one of the Java sources
     * changed since the index is not a recorded fallback at its present content.
     */
    public static boolean pending(Path root, Map<String, String> metadata, List<String> changed) {
        Compiler javac = compiler;
        if (changed == null || javac == null) return false;
        try {
            // A deleted source the index still records: a run drops its classes, no compile needed.
            Map<String, String> recorded = strings(metadata.get("source_input_hashes"));
            Set<String> removed = new java.util.HashSet<>();
            JSON.readTree(metadata.getOrDefault(METADATA, "{}"))
                    .path("removed")
                    .forEach(file -> removed.add(file.asText()));
            for (String path : changed)
                if (path.endsWith(".java")
                        && !Files.exists(root.resolve(path))
                        && recorded != null
                        && recorded.containsKey(path)
                        && !removed.contains(path)) return true;
            // Without a usable compiler capture a run could take nothing from sources.
            boolean compilable = false;
            for (String path : changed) {
                if (!path.endsWith(".java") || !Files.isRegularFile(root.resolve(path))) continue;
                if (javac.request(root.toRealPath(), root.toRealPath().resolve(path), Map.of())
                        .has("sources")) {
                    compilable = true;
                    break;
                }
            }
            if (!compilable) return false;
            JsonNode fallback = JSON.readTree(metadata.getOrDefault(METADATA, "{}")).path("fallback");
            for (String path : changed) {
                if (!path.endsWith(".java")) continue;
                Path file = root.resolve(path);
                if (!Files.isRegularFile(file)) {
                    if (!fallback.has(path)) return true;
                    continue;
                }
                String hash = org.treblereel.mcp.core.SourceFileHashes.hash(file);
                if (!hash.equals(fallback.path(path).path("sha256").asText())) return true;
                String reason = fallback.path(path).path("reason").asText();
                if (reason.equals(TRANSIENT) || reason.equals(FAILED)) return true;
            }
            return false;
        } catch (Exception unavailable) {
            QuillLog.swallowed(unavailable);
            return false;
        }
    }

    /**
     * Modules, as project-relative paths with {@code .} for the root, whose main sources were
     * taken from source without a fallback and have not changed since the index: their build
     * output is older than their sources, and the index does not rest on it.
     */
    public static Set<String> coveredModules(Map<String, String> metadata, List<String> changed) {
        Set<String> covered = new TreeSet<>();
        if (changed == null) return covered;
        try {
            JsonNode overlay = JSON.readTree(metadata.getOrDefault(METADATA, "{}"));
            for (JsonNode unit : overlay.path("units")) {
                String name = unit.asText();
                if (name.endsWith(":main")) covered.add(name.substring(0, name.length() - 5));
            }
            Set<String> open = new TreeSet<>(changed);
            overlay.path("fallback").fieldNames().forEachRemaining(open::add);
            // Compiled with settings captured before a build file changed: nobody built the
            // module with the present ones, so it still asks for a build.
            overlay.path("stale_settings").forEach(file -> open.add(file.asText()));
            covered.removeIf(
                    module ->
                            open.stream()
                                    .anyMatch(
                                            path ->
                                                    module.equals(".")
                                                            || path.startsWith(module + "/")));
            return covered;
        } catch (IOException | RuntimeException unavailable) {
            QuillLog.swallowed(unavailable);
            return Set.of();
        }
    }

    /** Counts of a {@link #METADATA} value for telemetry: files, classes, fallbacks by reason. */
    public static Map<String, Object> summary(String metadata) {
        Map<String, Object> result = new LinkedHashMap<>();
        try {
            JsonNode overlay = JSON.readTree(metadata == null ? "{}" : metadata);
            Map<String, Integer> reasons = new TreeMap<>();
            overlay.path("fallback")
                    .forEach(item -> reasons.merge(item.path("reason").asText(), 1, Integer::sum));
            result.put("files", overlay.path("files").size());
            result.put("classes", overlay.path("classes").size());
            result.put("removed", overlay.path("removed").size());
            result.put("stale_settings", overlay.path("stale_settings").size());
            result.put("fallback", reasons);
            result.put("overlay_ms", overlay.path("overlay_ms").asLong());
        } catch (IOException | RuntimeException unavailable) {
            QuillLog.swallowed(unavailable);
        }
        return result;
    }

    /** {@link #coveredModules(Map, List)} for the generation that serves {@code root} now. */
    public static Set<String> coveredModules(Path root) {
        try {
            Path database = ProjectIndexStore.findBestAvailableDb(root);
            if (database == null) return Set.of();
            return coveredModules(root, ProjectUpdater.metadata(database));
        } catch (RuntimeException unavailable) {
            QuillLog.swallowed(unavailable);
            return Set.of();
        }
    }

    /** {@link #coveredModules(Map, List)} against the sources as they are now. */
    public static Set<String> coveredModules(Path projectRoot, Map<String, String> metadata) {
        if (!metadata.containsKey(METADATA)) return Set.of();
        try {
            Path root = projectRoot.toAbsolutePath().normalize();
            Map<String, String> recorded = strings(metadata.get("source_input_hashes"));
            List<String> rootNames =
                    JSON.readValue(
                            metadata.getOrDefault("source_input_roots", "null"),
                            new TypeReference<List<String>>() {});
            if (recorded == null || rootNames == null) return Set.of();
            List<Path> roots = new ArrayList<>();
            for (String name : rootNames) roots.add(root.resolve(name).normalize());
            Map<String, String> present =
                    org.treblereel.mcp.core.SourceFileHashes.captureInputsCached(root, roots);
            List<String> changed = new ArrayList<>();
            for (var entry : recorded.entrySet())
                if (!entry.getValue().equals(present.get(entry.getKey()))) changed.add(entry.getKey());
            for (String path : present.keySet()) if (!recorded.containsKey(path)) changed.add(path);
            return coveredModules(metadata, changed);
        } catch (IOException | RuntimeException unavailable) {
            QuillLog.swallowed(unavailable);
            return Set.of();
        }
    }

    /** Why a whole source set cannot be compiled faithfully, or null. */
    private static String unitFallback(Path root, Unit unit, Map<String, String> current)
            throws IOException {
        String prefix = unit.module.equals(".") ? "" : unit.module + "/";
        for (String path : current.keySet())
            if (path.endsWith(".kt") && path.startsWith(prefix + "src/" + unit.sourceSet + "/"))
                return "kotlin_sources";
        if (!unit.request.path("proc").asText().equals("none")
                && unit.request.has("generated_sources")) {
            Path generated = Path.of(unit.request.path("generated_sources").asText());
            if (Files.isDirectory(generated)) {
                try (var files = Files.walk(generated)) {
                    if (files.anyMatch(file -> file.toString().endsWith(".java")))
                        return "generated_classes";
                }
            }
        }
        if (!unit.request.path("proc").asText().equals("none")
                && lombokChangesUnannotatedClasses(root, root.resolve(prefix.isEmpty() ? "." : prefix).normalize(), unit.sourceSet))
            return "processor_config";
        return null;
    }

    private static final java.util.regex.Pattern FIELD_DEFAULTS =
            java.util.regex.Pattern.compile(
                    "(?m)^\\s*lombok\\.fieldDefaults\\.default(Private|Final)\\s*=\\s*true");

    /**
     * Whether a {@code lombok.config} that applies to the source set turns on field defaults,
     * which change every class in scope without an annotation in its source.
     */
    private static boolean lombokChangesUnannotatedClasses(Path root, Path module, String set)
            throws IOException {
        List<Path> configs = new ArrayList<>();
        for (Path directory = module; directory != null && directory.startsWith(root); directory = directory.getParent())
            configs.add(directory.resolve("lombok.config"));
        Path sources = module.resolve("src").resolve(set).resolve("java");
        if (Files.isDirectory(sources)) {
            try (var files = Files.walk(sources)) {
                files.filter(file -> file.getFileName().toString().equals("lombok.config"))
                        .forEach(configs::add);
            }
        }
        for (Path config : configs)
            if (Files.isRegularFile(config) && FIELD_DEFAULTS.matcher(Files.readString(config)).find())
                return true;
        return false;
    }

    /** Whether no directory on the way to the set's overlay output is a link. */
    private static boolean safeOverlay(Path root, Unit unit) {
        Path quill = root.resolve(".quill");
        if (!unit.overlay.normalize().startsWith(quill)) return false;
        for (Path step = unit.overlay.normalize(); step != null && step.startsWith(quill); step = step.getParent())
            if (Files.isSymbolicLink(step)) return false;
        return true;
    }

    /**
     * The classes a source declared, as its classes in the build output name them: its top-level
     * class, the classes nested in it, and other top-level classes whose SourceFile is that source.
     */
    private static Set<String> declaredBy(Path output, String top, Set<String> diskClasses) {
        Set<String> result = new TreeSet<>();
        int dot = top.lastIndexOf('.');
        String packagePrefix = dot < 0 ? "" : top.substring(0, dot + 1);
        String sourceFile = top.substring(dot + 1) + ".java";
        for (String known : diskClasses) {
            if (known.equals(top) || known.startsWith(top + "$")) {
                result.add(known);
                continue;
            }
            if (!known.startsWith(packagePrefix) || known.indexOf('.', packagePrefix.length()) >= 0)
                continue;
            Path file = output.resolve(known.replace('.', '/') + ".class");
            try {
                if (Files.isRegularFile(file) && sourceFile.equals(sourceFileOf(Files.readAllBytes(file))))
                    result.add(known);
            } catch (IOException | RuntimeException unreadable) {
                QuillLog.swallowed(unreadable);
            }
        }
        return result;
    }

    private static String sourceFileOf(byte[] bytes) {
        String[] found = {null};
        new org.objectweb.asm.ClassReader(bytes)
                .accept(
                        new org.objectweb.asm.ClassVisitor(org.objectweb.asm.Opcodes.ASM9) {
                            @Override
                            public void visitSource(String source, String debug) {
                                found[0] = source;
                            }
                        },
                        org.objectweb.asm.ClassReader.SKIP_CODE | org.objectweb.asm.ClassReader.SKIP_FRAMES);
        return found[0];
    }

    /** Compiles a source set, or reuses the classes an earlier run compiled from the same inputs. */
    private static JsonNode compile(
            Compiler javac, Path root, Unit unit, Map<String, Unit> done, String diskFingerprint)
            throws IOException {
        Map<Path, Path> before = new LinkedHashMap<>();
        StringBuilder dependencies = new StringBuilder();
        for (JsonNode entry : unit.request.path("classpath")) {
            for (Unit earlier : done.values()) {
                if (!earlier.output.equals(outputOf(entry))) continue;
                before.put(Path.of(entry.asText()), earlier.overlay);
                dependencies.append(earlier.key).append('\n');
            }
        }
        // A downstream set has no unbuilt source; any of its sources names it.
        Path anchor =
                unit.files.isEmpty()
                        ? Path.of(unit.sources.iterator().next())
                        : root.resolve(unit.files.getFirst());
        JsonNode request = javac.request(root, anchor, before);
        if (!request.has("sources")) return request;
        // A jar replaced in place keeps its path; its size and time tell the replacement apart.
        StringBuilder jars = new StringBuilder();
        for (JsonNode entry : request.path("classpath")) {
            Path jar = Path.of(entry.asText());
            if (Files.isRegularFile(jar))
                jars.append(jar).append(' ').append(Files.size(jar)).append(' ')
                        .append(Files.getLastModifiedTime(jar).toMillis()).append('\n');
        }
        unit.key =
                sha256(
                        request.path("inputs_sha256").asText()
                                + "\n"
                                + diskFingerprint
                                + "\n"
                                + dependencies
                                + jars);
        Path keyFile = unit.overlay.resolveSibling("key.sha256");
        Path listing = unit.overlay.resolveSibling("compiled.json");
        if (Files.isRegularFile(keyFile)
                && Files.isRegularFile(listing)
                && Files.readString(keyFile).equals(unit.key)) return JSON.readTree(listing.toFile());
        Files.deleteIfExists(keyFile);
        JsonNode compiled = javac.compile(root, anchor, unit.overlay, before);
        // A worker that timed out or died is started afresh by the next request.
        if (transientFailure(compiled)) compiled = javac.compile(root, anchor, unit.overlay, before);
        // An error is kept too: the same inputs fail the same way, and recompiling them would
        // hold the index lock on every run.
        if (compiled.has("classes") && Set.of("ok", "errors").contains(compiled.path("status").asText())) {
            ObjectNode kept = JSON.createObjectNode().put("status", compiled.path("status").asText());
            kept.set("classes", compiled.path("classes"));
            kept.set("annotated", compiled.path("annotated"));
            Files.writeString(listing, kept.toString());
            Files.writeString(keyFile, unit.key);
        }
        return compiled;
    }

    private static final int MAX_DOWNSTREAM_ROUNDS = 3;
    private static final int MAX_DOWNSTREAM_UNITS = 50;

    /**
     * Captured source sets not compiled yet whose classpath holds one of {@code changed}: their
     * classes on disk were compiled against signatures that are gone. They join {@code units}.
     */
    private static List<Unit> downstream(
            Path root,
            ProjectLayout.ClassesDiscovery discovery,
            Compiler javac,
            Map<String, String> current,
            Map<String, Unit> units,
            Set<Path> changed)
            throws IOException {
        List<Unit> found = new ArrayList<>();
        long existing = units.values().stream().filter(unit -> unit.downstream).count();
        for (var output : discovery.outputs()) {
            if (existing + found.size() >= MAX_DOWNSTREAM_UNITS) break;
            if (!Files.isDirectory(output.moduleDirectory())) continue;
            String module = relative(root, output.moduleDirectory());
            String set = output.sourceSet();
            if (units.containsKey(module + ":" + set)) continue;
            String inside = (module.equals(".") ? "" : module + "/") + "src/" + set + "/java/";
            String anchor = null;
            for (String path : current.keySet())
                if (path.startsWith(inside)
                        && path.endsWith(".java")
                        && !path.endsWith("/package-info.java")
                        && !path.endsWith("/module-info.java")) {
                    anchor = path;
                    break;
                }
            if (anchor == null) continue;
            JsonNode request = javac.request(root, root.resolve(anchor), Map.of());
            if (!request.has("sources")) continue;
            boolean compilesAgainst = false;
            for (JsonNode entry : request.path("classpath"))
                if (changed.contains(outputOf(entry))) compilesAgainst = true;
            if (!compilesAgainst) continue;
            Path snapshotDirectory =
                    output(discovery, Path.of(request.path("module").asText()), set);
            if (snapshotDirectory == null || !Files.isDirectory(snapshotDirectory)) continue;
            Unit unit =
                    new Unit(
                            module,
                            set,
                            request,
                            snapshotDirectory.toRealPath(),
                            snapshotDirectory,
                            root.resolve(DIRECTORY)
                                    .resolve(module.equals(".") ? "_root" : module)
                                    .resolve(set)
                                    .resolve("classes"));
            unit.downstream = true;
            units.put(module + ":" + set, unit);
            found.add(unit);
        }
        return found;
    }

    /**
     * Whether two class files declare the same non-private members with the same signatures and
     * constants: what another module's compile can see of them.
     */
    static boolean sameApi(byte[] first, byte[] second) {
        try {
            return java.util.Arrays.equals(api(first), api(second));
        } catch (RuntimeException unreadable) {
            QuillLog.swallowed(unreadable);
            return false;
        }
    }

    private static byte[] api(byte[] bytes) {
        var writer = new org.objectweb.asm.ClassWriter(0);
        int hidden = org.objectweb.asm.Opcodes.ACC_PRIVATE | org.objectweb.asm.Opcodes.ACC_SYNTHETIC;
        var visible =
                new org.objectweb.asm.ClassVisitor(org.objectweb.asm.Opcodes.ASM9, writer) {
                    @Override
                    public org.objectweb.asm.FieldVisitor visitField(
                            int access, String name, String descriptor, String signature, Object value) {
                        return (access & hidden) != 0
                                ? null
                                : super.visitField(access, name, descriptor, signature, value);
                    }

                    @Override
                    public org.objectweb.asm.MethodVisitor visitMethod(
                            int access, String name, String descriptor, String signature, String[] exceptions) {
                        return (access & hidden) != 0
                                ? null
                                : super.visitMethod(access, name, descriptor, signature, exceptions);
                    }
                };
        new org.objectweb.asm.ClassReader(bytes)
                .accept(
                        visible,
                        org.objectweb.asm.ClassReader.SKIP_CODE
                                | org.objectweb.asm.ClassReader.SKIP_DEBUG
                                | org.objectweb.asm.ClassReader.SKIP_FRAMES);
        return writer.toByteArray();
    }

    /** A fallback reason that says nothing about the source: a later run compiles it again. */
    static final String TRANSIENT = "compile_unavailable";

    private static boolean transientFailure(JsonNode compiled) {
        return !compiled.has("classes")
                && Set.of("timeout", "worker_unavailable", "interrupted")
                        .contains(compiled.path("status").asText());
    }

    /** Source sets a later one compiles against come first. */
    /**
     * The build output a classpath entry holds. From package on, a build hands a module's jar to
     * the modules compiled after it instead of its classes directory: Maven's {@code target/x.jar}
     * stands for {@code target/classes} ({@code -tests.jar} for {@code target/test-classes}),
     * Gradle's {@code build/libs/x.jar} for {@code build/classes/java/main}.
     */
    static Path outputOf(JsonNode entry) {
        Path path = Path.of(entry.asText());
        String name = path.getFileName() == null ? "" : path.getFileName().toString();
        Path directory = path.getParent();
        if (!name.endsWith(".jar") || directory == null || !Files.isRegularFile(path)) return path;
        if (name.endsWith("-sources.jar") || name.endsWith("-javadoc.jar")) return path;
        boolean tests = name.endsWith("-tests.jar");
        Path classes =
                directory.getFileName() != null
                                && directory.getFileName().toString().equals("libs")
                                && directory.getParent() != null
                        ? directory.getParent().resolve(tests ? "classes/java/test" : "classes/java/main")
                        : directory.resolve(tests ? "test-classes" : "classes");
        return Files.isDirectory(classes) ? classes : path;
    }

    /** Metadata: whether the overlay compiled every structural change of the worktree. */
    public static final String COVERS_WORKTREE = "source_overlay_covers_worktree";

    /**
     * Whether the overlay of {@code metadata} compiled, with the settings the build uses, every
     * structural change of the worktree: uncommitted edits it covers are no longer a worktree
     * nobody compiled. A build file, a fallback or a source compiled with earlier settings is not
     * covered.
     */
    static boolean covers(
            String metadata, List<org.treblereel.mcp.core.WorktreeInspector.Change> changes) {
        if (metadata == null || changes.isEmpty()) return false;
        try {
            JsonNode overlay = JSON.readTree(metadata);
            Set<String> compiled = new java.util.HashSet<>();
            overlay.path("files").forEach(file -> compiled.add(file.asText()));
            overlay.path("removed").forEach(file -> compiled.add(file.asText()));
            overlay.path("stale_settings").forEach(file -> compiled.remove(file.asText()));
            overlay.path("fallback").fieldNames().forEachRemaining(compiled::remove);
            return changes.stream().allMatch(change -> compiled.contains(change.projectPath()));
        } catch (IOException | RuntimeException unreadable) {
            return false;
        }
    }

    private static List<Unit> ordered(java.util.Collection<Unit> units) {
        List<Unit> pending = new ArrayList<>(units), result = new ArrayList<>();
        while (!pending.isEmpty()) {
            Unit next = null;
            for (Unit unit : pending) {
                boolean waits = false;
                for (Unit other : pending) {
                    if (other == unit) continue;
                    for (JsonNode entry : unit.request.path("classpath"))
                        if (other.output.equals(outputOf(entry))) waits = true;
                }
                if (!waits) {
                    next = unit;
                    break;
                }
            }
            // A cycle between outputs cannot be ordered; take them as they come.
            if (next == null) next = pending.getFirst();
            pending.remove(next);
            result.add(next);
        }
        return result;
    }

    /**
     * Whether a build compiled the source as it is now: its class file is not older than the
     * source and, for a source that changed since the index, was written after that index. A
     * source edited with its modification time restored is therefore not taken as built.
     */
    private static boolean built(
            Path classFile,
            Path source,
            long indexedAt,
            Map<String, String> current,
            Map<String, String> base,
            String path)
            throws IOException {
        if (!Files.isRegularFile(classFile)) return false;
        var written = Files.getLastModifiedTime(classFile);
        if (written.compareTo(Files.getLastModifiedTime(source)) < 0) return false;
        return current.get(path).equals(base.get(path)) || written.toMillis() > indexedAt;
    }

    /** The class file of a source under {@code src/<set>/java} of a module, or null. */
    private static Path conventionalClassFile(
            Path root, ProjectLayout.ClassesDiscovery discovery, String path) throws IOException {
        Path found = null;
        int width = -1;
        for (var output : discovery.outputs()) {
            String prefix = relative(root, output.moduleDirectory());
            String inside =
                    (prefix.equals(".") ? "" : prefix + "/") + "src/" + output.sourceSet() + "/java/";
            if (!path.startsWith(inside) || inside.length() <= width) continue;
            width = inside.length();
            String name = path.substring(inside.length(), path.length() - ".java".length());
            found = output.directory().resolve(name + ".class");
        }
        return found;
    }

    /** Where the build writes the class named after a source file. */
    private static Path classFile(Unit unit, Path file) {
        for (JsonNode sourceRoot : unit.request.path("java_roots")) {
            Path directory = Path.of(sourceRoot.asText());
            if (!file.startsWith(directory)) continue;
            String name = directory.relativize(file).toString();
            return unit.output.resolve(name.substring(0, name.length() - ".java".length()) + ".class");
        }
        return null;
    }

    private static Path output(ProjectLayout.ClassesDiscovery discovery, Path module, String set)
            throws IOException {
        List<Path> matching = new ArrayList<>();
        for (var output : discovery.outputs())
            if (output.sourceSet().equals(set)
                    && Files.isDirectory(output.moduleDirectory())
                    && output.moduleDirectory().toRealPath().equals(module))
                matching.add(output.directory().toAbsolutePath().normalize());
        return matching.size() == 1 ? matching.getFirst() : null;
    }

    private static String relative(Path root, Path module) throws IOException {
        Path real = Files.exists(module) ? module.toRealPath() : module;
        String value = root.relativize(real).toString().replace('\\', '/');
        return value.isEmpty() ? "." : value;
    }

    private static Map<String, String> strings(String json) throws IOException {
        if (json == null) return null;
        return JSON.readValue(json, new TypeReference<TreeMap<String, String>>() {});
    }

    private static String sha256(String value) {
        try {
            return HexFormat.of()
                    .formatHex(
                            MessageDigest.getInstance("SHA-256")
                                    .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}

package org.treblereel.mcp.index;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.TreeSet;
import org.jboss.jandex.ClassInfo;
import org.jboss.jandex.DotName;
import org.jboss.jandex.IndexView;
import org.jdbi.v3.core.Handle;
import org.treblereel.mcp.core.ClassFileSnapshot;
import org.treblereel.mcp.core.GitAnalyzer;
import org.treblereel.mcp.core.Json;
import org.treblereel.mcp.db.BeanRepository;
import org.treblereel.mcp.db.IndexSchema;
import org.treblereel.mcp.db.QuillDatabase;
import org.treblereel.mcp.diagnostics.QuillLog;
import org.treblereel.mcp.model.ClassOccurrenceRecord;
import org.treblereel.mcp.model.ClassRecord;
import org.treblereel.mcp.model.DependencyRecord;
import org.treblereel.mcp.model.ExternalBeanRecord;
import org.treblereel.mcp.model.ExternalDepRecord;
import org.treblereel.mcp.model.FrameworkEndpointRecord;
import org.treblereel.mcp.model.ModuleClasspathRecord;

/**
 * Prototype B of incremental preparation: the previous index database is the state. An update works
 * out which classes changed since the base generation, recomputes the per-class facts of those
 * classes (and of the classes whose facts depend on them) only, reads the facts of every other
 * class back from the base database, and recomputes the global facts in full.
 *
 * <p>Row ownership. Per-class tables, owned by the class in their owner column: class_occurrences,
 * class_annotations, class_members, jvm_api, kotlin_source_debug (class_id) and method_calls,
 * field_accesses, method_evidence (from_class_id). Their rows depend on the class's own bytes and
 * source plus the names of other application classes, so they are kept for unaffected classes. The
 * dependencies table mixes per-class bytecode edges (kept for unaffected classes) with DI and
 * service edges (recomputed). Every other table is global and recomputed in full: classes, files,
 * beans, injection_points, cdi_problems, configuration_*, resource_usages, class_external_deps,
 * kotlin_declarations, module_classpath, external_beans, git_* and metadata.
 */
final class DatabaseDelta {

    static final String MODE_UNCHANGED = "unchanged_inputs";
    static final String MODE_CLASSES = "class_delta";

    /** Metadata the delta needs from its base; a base without them takes the full path. */
    static final String CLASS_FILE_HASHES = "class_file_hashes";

    static final String GIT_SOURCE_CLASSES = "git_source_classes";
    static final String DEPENDENCY_FINGERPRINT = "dependency_jars_fingerprint";
    static final String BUILD_FILES_FINGERPRINT = "build_files_fingerprint";
    static final String INDEXER_VERSION = "indexer_version";

    /** Dependency kinds only the bytecode scan emits (SERVICE_* also come from service files). */
    private static final Set<String> BYTECODE_KINDS =
            Set.of(
                    "BOOTSTRAP_REFERENCE",
                    "CALLBACK_REFERENCE",
                    "CALLS",
                    "CONSTRUCTS",
                    "FIELD_ACCESS",
                    "FIELD_HANDLE_REFERENCE",
                    "METHOD_HANDLE_REFERENCE",
                    "TYPE_USE");

    /** Above this share of affected classes the full path is cheaper. */
    private static final double MAX_AFFECTED_SHARE = 0.5;

    private static final int SMALL_PROJECT = 50;

    private static final ObjectMapper JSON = Json.MAPPER;

    private DatabaseDelta() {}

    /** What the delta reads from the base generation. */
    record Base(
            Path path,
            Map<String, String> metadata,
            Map<String, ClassRecord> classes,
            List<ModuleClasspathRecord> moduleClasspath,
            Set<String> serviceClasses) {

        SortedMap<String, String> classHashes() {
            return json(
                    metadata.get(CLASS_FILE_HASHES),
                    new TypeReference<TreeMap<String, String>>() {});
        }

        SortedMap<String, String> sourceInputHashes() {
            return json(
                    metadata.get("source_input_hashes"),
                    new TypeReference<TreeMap<String, String>>() {});
        }

        SortedMap<String, String> gitSourceClasses() {
            return json(
                    metadata.get(GIT_SOURCE_CLASSES),
                    new TypeReference<TreeMap<String, String>>() {});
        }
    }

    /** The classes whose per-class facts this update recomputes. */
    record Plan(
            Base base,
            Set<String> affected,
            Set<Integer> owners,
            Set<String> seeds,
            Set<String> removed) {}

    /** The base generation, or null when it cannot serve as delta state. */
    static Base read(Path database) {
        if (database == null || !Files.isRegularFile(database)) return null;
        try {
            return QuillDatabase.open(database)
                    .withHandle(
                            h -> {
                                int version =
                                        h.createQuery("PRAGMA user_version")
                                                .mapTo(Integer.class)
                                                .one();
                                if (version != IndexSchema.VERSION) return null;
                                Map<String, String> metadata = new HashMap<>();
                                h.createQuery("SELECT key, value FROM metadata")
                                        .map(
                                                (rs, ctx) ->
                                                        Map.entry(
                                                                rs.getString(1),
                                                                "" + rs.getString(2)))
                                        .forEach(
                                                entry ->
                                                        metadata.put(
                                                                entry.getKey(), entry.getValue()));
                                for (String key :
                                        List.of(
                                                CLASS_FILE_HASHES,
                                                GIT_SOURCE_CLASSES,
                                                DEPENDENCY_FINGERPRINT,
                                                BUILD_FILES_FINGERPRINT,
                                                INDEXER_VERSION,
                                                "source_input_hashes"))
                                    if (!metadata.containsKey(key)) return null;
                                return new Base(
                                        database,
                                        Map.copyOf(metadata),
                                        classes(h),
                                        moduleClasspath(h),
                                        serviceClasses(h));
                            });
        } catch (RuntimeException unreadable) {
            QuillLog.info(
                    "Delta update not possible: unreadable base (" + unreadable.getMessage() + ")");
            return null;
        }
    }

    /**
     * The external beans of the base generation when they still hold, else null. They are read from
     * the dependency jars only, so they hold while the jar fingerprint and the indexer version
     * match the base's.
     */
    static List<ExternalBeanRecord> reusableExternalBeans(
            Path database, Map<String, String> inputs) {
        if (database == null || !Files.isRegularFile(database)) return null;
        try {
            return QuillDatabase.open(database)
                    .withHandle(
                            h -> {
                                int version =
                                        h.createQuery("PRAGMA user_version")
                                                .mapTo(Integer.class)
                                                .one();
                                if (version != IndexSchema.VERSION) return null;
                                for (String key :
                                        List.of(DEPENDENCY_FINGERPRINT, INDEXER_VERSION)) {
                                    String stored =
                                            h.createQuery(
                                                            "SELECT value FROM metadata WHERE key ="
                                                                    + " :key")
                                                    .bind("key", key)
                                                    .mapTo(String.class)
                                                    .findOne()
                                                    .orElse(null);
                                    if (stored == null || !stored.equals(inputs.get(key)))
                                        return null;
                                }
                                List<ExternalBeanRecord> beans =
                                        new ArrayList<>(
                                                new BeanRepository(h).findExternalBeans(null));
                                beans.sort(Comparator.comparingInt(ExternalBeanRecord::id));
                                return List.copyOf(beans);
                            });
        } catch (RuntimeException unreadable) {
            return null;
        }
    }

    /**
     * The git history at HEAD built from the base generation's history: the base's commits plus
     * those made since, when they extend it in a single-parent chain (see {@link
     * GitAnalyzer#extend}); else null. The class of each changed file is looked up again in {@code
     * sourceFileToClassId}, because classes may have been added or removed since.
     */
    static GitAnalyzer.GitAnalysisResult reusableGit(
            Path database,
            Map<String, String> inputs,
            Path projectRoot,
            Map<String, Integer> sourceFileToClassId,
            int maxCommits) {
        if (database == null || !Files.isRegularFile(database)) return null;
        record Stored(String head, int scanned, int repository, List<GitAnalyzer.Commit> commits) {}
        Stored stored;
        try {
            stored =
                    QuillDatabase.open(database)
                            .withHandle(
                                    h -> {
                                        int version =
                                                h.createQuery("PRAGMA user_version")
                                                        .mapTo(Integer.class)
                                                        .one();
                                        if (version != IndexSchema.VERSION) return null;
                                        Map<String, String> metadata = new HashMap<>();
                                        h.createQuery(
                                                        "SELECT key, value FROM metadata WHERE key"
                                                                + " IN (:version, 'last_commit',"
                                                                + " 'git_scanned_commits',"
                                                                + " 'git_repository_commits')")
                                                .bind("version", INDEXER_VERSION)
                                                .map(
                                                        (rs, ctx) ->
                                                                Map.entry(
                                                                        rs.getString(1),
                                                                        rs.getString(2)))
                                                .forEach(
                                                        e ->
                                                                metadata.put(
                                                                        e.getKey(), e.getValue()));
                                        String version0 = metadata.get(INDEXER_VERSION);
                                        String head = metadata.get("last_commit");
                                        if (version0 == null
                                                || !version0.equals(inputs.get(INDEXER_VERSION))
                                                || head == null
                                                || head.length() != 40
                                                || metadata.get("git_scanned_commits") == null
                                                || metadata.get("git_repository_commits") == null)
                                            return null;
                                        Map<Integer, List<GitAnalyzer.Change>> changes =
                                                new HashMap<>();
                                        h.createQuery(
                                                        "SELECT commit_id, file_path, change_type"
                                                                + " FROM git_commit_files ORDER BY"
                                                                + " commit_id, id")
                                                .map(
                                                        (rs, ctx) -> {
                                                            changes.computeIfAbsent(
                                                                            rs.getInt(1),
                                                                            id -> new ArrayList<>())
                                                                    .add(
                                                                            new GitAnalyzer.Change(
                                                                                    rs.getString(2),
                                                                                    rs.getString(
                                                                                            3)));
                                                            return 0;
                                                        })
                                                .list();
                                        List<GitAnalyzer.Commit> commits =
                                                h.createQuery(
                                                                "SELECT id, hash, author,"
                                                                        + " author_email,"
                                                                        + " committed_at, message"
                                                                        + " FROM git_commits ORDER"
                                                                        + " BY id")
                                                        .map(
                                                                (rs, ctx) ->
                                                                        new GitAnalyzer.Commit(
                                                                                rs.getString(2),
                                                                                rs.getString(3),
                                                                                rs.getString(4),
                                                                                rs.getString(5),
                                                                                rs.getString(6),
                                                                                List.copyOf(
                                                                                        changes
                                                                                                .getOrDefault(
                                                                                                        rs
                                                                                                                .getInt(
                                                                                                                        1),
                                                                                                        List
                                                                                                                .of()))))
                                                        .list();
                                        return new Stored(
                                                head,
                                                Integer.parseInt(
                                                        metadata.get("git_scanned_commits")),
                                                Integer.parseInt(
                                                        metadata.get("git_repository_commits")),
                                                commits);
                                    });
        } catch (RuntimeException unreadable) {
            return null;
        }
        if (stored == null) return null;
        return GitAnalyzer.extend(
                projectRoot,
                maxCommits,
                sourceFileToClassId,
                stored.head(),
                stored.commits(),
                stored.scanned(),
                stored.repository());
    }

    /**
     * The base's framework endpoints of classes the plan does not recompute and that still exist.
     * An endpoint depends on its owner and the owner's supertypes, which the plan treats as one.
     */
    static List<FrameworkEndpointRecord> keptEndpoints(Plan plan, Map<String, Integer> classIds) {
        String detail = plan.base().metadata().get("framework_endpoints_detail");
        if (detail == null || detail.isBlank() || detail.equals("null")) return List.of();
        List<Map<String, Object>> rows =
                json(detail, new TypeReference<List<Map<String, Object>>>() {});
        List<FrameworkEndpointRecord> result = new ArrayList<>();
        for (Map<String, Object> row : rows) {
            String owner = (String) row.get("className");
            if (plan.affected().contains(owner) || !classIds.containsKey(owner)) continue;
            result.add(
                    new FrameworkEndpointRecord(
                            ((Number) row.get("classId")).intValue(),
                            owner,
                            (String) row.get("methodName"),
                            (String) row.get("signature"),
                            (String) row.get("descriptor"),
                            (String) row.get("framework"),
                            strings(row.get("httpMethods")),
                            strings(row.get("classPaths")),
                            strings(row.get("methodPaths")),
                            strings(row.get("annotations")),
                            row.get("declaringClassId") == null
                                    ? null
                                    : ((Number) row.get("declaringClassId")).intValue(),
                            (String) row.get("declaringClassName"),
                            strings(row.get("mappingSources"))));
        }
        return result;
    }

    /** Endpoints ordered as a full extraction orders them: by owner name, owners kept whole. */
    static List<FrameworkEndpointRecord> mergeEndpoints(
            List<FrameworkEndpointRecord> kept, List<FrameworkEndpointRecord> extracted) {
        java.util.SortedMap<String, List<FrameworkEndpointRecord>> byOwner = new TreeMap<>();
        for (List<FrameworkEndpointRecord> part : List.of(kept, extracted))
            for (FrameworkEndpointRecord endpoint : part)
                byOwner.computeIfAbsent(endpoint.className(), owner -> new ArrayList<>())
                        .add(endpoint);
        List<FrameworkEndpointRecord> result = new ArrayList<>();
        byOwner.values().forEach(result::addAll);
        return result;
    }

    @SuppressWarnings("unchecked")
    private static List<String> strings(Object value) {
        return value == null ? null : List.copyOf((List<String>) value);
    }

    private static Map<String, ClassRecord> classes(Handle h) {
        Map<String, ClassRecord> result = new LinkedHashMap<>();
        h.createQuery(
                        "SELECT id, class_name, kind, superclass, interfaces, source_file,"
                                + " source_line, is_bean, source_tokens, file_id, origin, lifecycle,"
                                + " module, source_set FROM classes ORDER BY id")
                .map(
                        (rs, ctx) ->
                                new ClassRecord(
                                        rs.getInt(1),
                                        rs.getString(2),
                                        rs.getString(3),
                                        rs.getString(4),
                                        json(rs.getString(5), new TypeReference<List<String>>() {}),
                                        rs.getString(6),
                                        rs.getInt(7),
                                        rs.getInt(8) != 0,
                                        rs.getInt(9),
                                        (Integer) rs.getObject(10),
                                        rs.getString(11),
                                        rs.getString(12),
                                        rs.getString(13),
                                        rs.getString(14)))
                .forEach(cls -> result.put(cls.className(), cls));
        return result;
    }

    private static List<ModuleClasspathRecord> moduleClasspath(Handle h) {
        return h.createQuery(
                        "SELECT application_module, visible_module, distance, relation FROM"
                                + " module_classpath")
                .map(
                        (rs, ctx) ->
                                new ModuleClasspathRecord(
                                        rs.getString(1),
                                        rs.getString(2),
                                        rs.getInt(3),
                                        rs.getString(4)))
                .list();
    }

    /**
     * Classes with a SERVICE_* row: those come from bytecode and from service files alike, so the
     * rows cannot be told apart and such classes are always recomputed.
     */
    private static Set<String> serviceClasses(Handle h) {
        return new HashSet<>(
                h.createQuery(
                                "SELECT c.class_name FROM dependencies d JOIN classes c ON c.id ="
                                        + " d.from_class_id WHERE substr(d.kind, 1, 8) = 'SERVICE_'"
                                        + " UNION SELECT c.class_name FROM class_external_deps e JOIN"
                                        + " classes c ON c.id = e.class_id WHERE substr(e.usage_kind, 1, 8) ="
                                        + " 'SERVICE_'")
                        .mapTo(String.class)
                        .list());
    }

    /** Why the base cannot serve this update, or null when the global inputs match. */
    static String globalMismatch(
            Base base, Map<String, String> current, List<ModuleClasspathRecord> classpath) {
        for (var entry : current.entrySet()) {
            if (!Objects.equals(entry.getValue(), base.metadata().get(entry.getKey())))
                return entry.getKey() + " changed";
        }
        if (!new HashSet<>(classpath).equals(new HashSet<>(base.moduleClasspath()))
                || classpath.size() != base.moduleClasspath().size())
            return "module classpath changed";
        return null;
    }

    /**
     * The affected classes: changed, added or source-changed classes, every class whose bytes
     * mention one of them or a removed class, the subclasses and implementors of changed classes,
     * the classes using an affected annotation type (meta-annotations are resolved transitively),
     * and every class with a service row. Null when too many classes are affected.
     */
    static Plan plan(
            Base base,
            ClassFileSnapshot classFiles,
            SortedMap<String, String> classHashes,
            Map<String, String> inputHashes,
            IndexView index,
            Map<String, Integer> classIds) {
        SortedMap<String, String> previous = base.classHashes();
        Set<String> seeds = new TreeSet<>();
        Set<String> removed = new TreeSet<>();
        classHashes.forEach(
                (name, hash) -> {
                    if (!hash.equals(previous.get(name))) seeds.add(name);
                });
        previous.keySet()
                .forEach(
                        name -> {
                            if (!classHashes.containsKey(name)) removed.add(name);
                        });
        // A class can lose its last class file yet stay in the base classes table under another
        // name form; anything the base knows and the scan does not is removed.
        base.classes()
                .keySet()
                .forEach(
                        name -> {
                            if (!classIds.containsKey(name)) removed.add(name);
                        });
        Set<String> changedSources = new HashSet<>();
        SortedMap<String, String> previousInputs = base.sourceInputHashes();
        inputHashes.forEach(
                (path, hash) -> {
                    if (!hash.equals(previousInputs.get(path))) changedSources.add(path);
                });
        previousInputs
                .keySet()
                .forEach(
                        path -> {
                            if (!inputHashes.containsKey(path)) changedSources.add(path);
                        });
        changedSources.removeIf(path -> !path.endsWith(".java") && !path.endsWith(".kt"));
        if (!changedSources.isEmpty())
            seeds.addAll(sourceClasses(base, classIds.keySet(), changedSources));
        seeds.retainAll(classIds.keySet());

        Set<String> affected = new TreeSet<>(seeds);
        Set<String> mentioned = new HashSet<>(seeds);
        mentioned.addAll(removed);
        affected.addAll(classFiles.referrers(mentioned));
        for (String seed : seeds) {
            DotName name = DotName.createSimple(seed);
            index.getAllKnownSubclasses(name).forEach(info -> affected.add(info.name().toString()));
            index.getAllKnownImplementors(name)
                    .forEach(info -> affected.add(info.name().toString()));
        }
        Set<String> annotationsDone = new HashSet<>();
        while (true) {
            Set<String> annotations = new HashSet<>();
            for (String name : affected) {
                ClassInfo info = index.getClassByName(DotName.createSimple(name));
                if (info != null && info.isAnnotation() && annotationsDone.add(name))
                    annotations.add(name);
            }
            if (annotations.isEmpty()) break;
            affected.addAll(classFiles.referrers(annotations));
        }
        affected.addAll(base.serviceClasses());
        affected.retainAll(classIds.keySet());
        // Small projects always take the delta; there the share says nothing about the cost.
        if (classIds.size() > SMALL_PROJECT
                && affected.size() > MAX_AFFECTED_SHARE * classIds.size()) return null;
        Set<Integer> owners = new HashSet<>();
        affected.forEach(name -> owners.add(classIds.get(name)));
        removed.forEach(
                name -> {
                    ClassRecord cls = base.classes().get(name);
                    if (cls != null) owners.add(cls.id());
                });
        return new Plan(base, affected, owners, seeds, removed);
    }

    /** Classes declared in, or conventionally named after, one of the changed source files. */
    private static Set<String> sourceClasses(
            Base base, Collection<String> current, Set<String> paths) {
        Set<String> result = new HashSet<>();
        for (ClassRecord cls : base.classes().values()) {
            if (cls.sourceFile() != null && paths.contains(cls.sourceFile().replace('\\', '/')))
                result.add(cls.className());
        }
        Set<String> names = new HashSet<>(current);
        names.addAll(base.classes().keySet());
        for (String name : names) {
            String topLevel = name.contains("$") ? name.substring(0, name.indexOf('$')) : name;
            String stem = "/" + topLevel.replace('.', '/');
            for (String path : paths) {
                String normalized = "/" + path;
                if (normalized.endsWith(stem + ".java") || normalized.endsWith(stem + ".kt")) {
                    result.add(name);
                    break;
                }
            }
        }
        return result;
    }

    /** Whether a class takes part in dependency edges (see keepCurrentClassDependencies). */
    static boolean current(ClassRecord cls) {
        return cls.lifecycle().equals("current") && !cls.origin().equals("orphan_output");
    }

    /** Classes present in both generations whose dependency-edge eligibility changed. */
    static Set<String> eligibilityChanged(Base base, List<ClassRecord> classes) {
        Set<String> result = new TreeSet<>();
        for (ClassRecord cls : classes) {
            ClassRecord before = base.classes().get(cls.className());
            if (before != null && current(before) != current(cls)) result.add(cls.className());
        }
        return result;
    }

    /** Occurrences of classes outside the plan, as the base holds them. */
    static List<ClassOccurrenceRecord> keptOccurrences(Plan plan) {
        return query(
                plan,
                "SELECT id, class_id, class_name, module, source_set, output_directory, class_file,"
                        + " source_file, origin FROM class_occurrences",
                "class_id",
                (rs, ctx) ->
                        new ClassOccurrenceRecord(
                                rs.getInt(1),
                                rs.getInt(2),
                                rs.getString(3),
                                rs.getString(4),
                                rs.getString(5),
                                rs.getString(6),
                                rs.getString(7),
                                rs.getString(8),
                                rs.getString(9)));
    }

    static int maxOccurrenceId(Base base) {
        return QuillDatabase.open(base.path())
                .withHandle(
                        h ->
                                h.createQuery("SELECT COALESCE(MAX(id), 0) FROM class_occurrences")
                                        .mapTo(Integer.class)
                                        .one());
    }

    /** Bytecode dependency edges of classes outside {@code owners}, as the base holds them. */
    static List<DependencyRecord> keptBytecodeDependencies(Plan plan, Set<Integer> owners) {
        String kinds = String.join("', '", BYTECODE_KINDS);
        return query(
                plan.base(),
                owners,
                "SELECT from_class_id, to_class_id, kind, occurrence_count, evidence_lines FROM"
                        + " dependencies WHERE injection_point_id IS NULL AND kind IN ('"
                        + kinds
                        + "')",
                "from_class_id",
                (rs, ctx) ->
                        new DependencyRecord(
                                rs.getInt(1),
                                rs.getInt(2),
                                rs.getString(3),
                                null,
                                rs.getInt(4),
                                json(rs.getString(5), new TypeReference<List<Integer>>() {})));
    }

    /** Method-body references to types outside the index, of the classes the delta keeps. */
    static List<ExternalDepRecord> keptCodeReferences(Plan plan, Set<Integer> owners) {
        return query(
                plan.base(),
                owners,
                "SELECT class_id, external_type, usage_kind FROM class_external_deps"
                        + " WHERE usage_kind = '"
                        + ExternalDepRecord.CODE
                        + "'",
                "class_id",
                (rs, ctx) -> new ExternalDepRecord(rs.getInt(1), rs.getString(2), rs.getString(3)));
    }

    static boolean bytecodeKind(String kind) {
        return BYTECODE_KINDS.contains(kind);
    }

    private static <T> List<T> query(
            Plan plan,
            String select,
            String ownerColumn,
            org.jdbi.v3.core.mapper.RowMapper<T> mapper) {
        return query(plan.base(), plan.owners(), select, ownerColumn, mapper);
    }

    /** Rows of {@code select} whose owner column is not one of {@code owners}. */
    private static <T> List<T> query(
            Base base,
            Set<Integer> owners,
            String select,
            String ownerColumn,
            org.jdbi.v3.core.mapper.RowMapper<T> mapper) {
        return QuillDatabase.open(base.path())
                .withHandle(
                        h -> {
                            List<T> rows = new ArrayList<>();
                            h.createQuery(select)
                                    .map(
                                            (rs, ctx) -> {
                                                int owner = rs.getInt(ownerColumn);
                                                return owners.contains(owner)
                                                        ? null
                                                        : mapper.map(rs, ctx);
                                            })
                                    .forEach(
                                            row -> {
                                                if (row != null) rows.add(row);
                                            });
                            return rows;
                        });
    }

    /** One fingerprint over the dependency jars: path, size and modification time. */
    static String dependencyFingerprint(String status, List<Path> jars) {
        MessageDigest digest = sha256();
        update(digest, status);
        jars.stream()
                .map(Path::toString)
                .sorted()
                .forEach(
                        jar -> {
                            update(digest, jar);
                            Path path = Path.of(jar);
                            try {
                                update(
                                        digest,
                                        Files.size(path)
                                                + ":"
                                                + Files.getLastModifiedTime(path).toMillis());
                            } catch (IOException missing) {
                                update(digest, "missing");
                            }
                        });
        return HexFormat.of().formatHex(digest.digest());
    }

    private static final List<String> BUILD_FILES =
            List.of(
                    "pom.xml",
                    "build.gradle",
                    "build.gradle.kts",
                    "settings.gradle",
                    "settings.gradle.kts",
                    "gradle.properties",
                    "gradle/libs.versions.toml",
                    ".mvn/maven.config",
                    ".mvn/extensions.xml");

    /** One fingerprint over the build files of the root and of every module. */
    static String buildFilesFingerprint(Path root, List<Path> modules) {
        MessageDigest digest = sha256();
        Set<Path> directories = new TreeSet<>();
        directories.add(root.toAbsolutePath().normalize());
        modules.forEach(module -> directories.add(module.toAbsolutePath().normalize()));
        for (Path directory : directories) {
            for (String name : BUILD_FILES) {
                Path file = directory.resolve(name);
                if (!Files.isRegularFile(file)) continue;
                update(digest, file.toString());
                try {
                    digest.update(Files.readAllBytes(file));
                } catch (IOException unreadable) {
                    update(digest, "unreadable");
                }
            }
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    static String toJson(Object value) {
        try {
            return JSON.writeValueAsString(value);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private static <T> T json(String text, TypeReference<T> type) {
        try {
            return JSON.readValue(text == null ? "null" : text, type);
        } catch (IOException e) {
            throw new IllegalStateException("Unreadable base index value", e);
        }
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void update(MessageDigest digest, String value) {
        digest.update(value.getBytes(StandardCharsets.UTF_8));
        digest.update((byte) 0);
    }

    static <K, V> SortedMap<K, V> sorted(Map<K, V> map) {
        return new TreeMap<>(map);
    }
}

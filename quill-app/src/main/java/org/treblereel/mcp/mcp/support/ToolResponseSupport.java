package org.treblereel.mcp.mcp.support;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import org.treblereel.mcp.core.Json;
import org.treblereel.mcp.core.WorktreeInspector;
import org.treblereel.mcp.core.WorktreeSnapshotCache;
import org.treblereel.mcp.db.ReadQueryContext;
import org.treblereel.mcp.index.ProjectIndexStore;
import org.treblereel.mcp.model.MetaEnvelope;

public final class ToolResponseSupport {

    private static final ObjectMapper JSON = Json.MAPPER;
    private static final int SCOPE_PAGE = 50;

    private ToolResponseSupport() {}

    public static void appendMeta(ObjectNode root, ReadQueryContext reader, int naiveTokens) {
        appendMeta(root, reader, naiveTokens, null, null);
    }

    /** For an answer about several classes: confident only when no change bears on any. */
    public static void appendMetaForTargets(
            ObjectNode root, ReadQueryContext reader, int naiveTokens, List<String> sources) {
        if (sources.size() == 1) {
            appendMeta(root, reader, naiveTokens, sources.getFirst(), null);
            return;
        }
        appendMeta(root, reader, naiveTokens, null, null, sources);
    }

    public static void appendMeta(
            ObjectNode root,
            ReadQueryContext reader,
            int naiveTokens,
            String targetSource,
            String targetModule) {
        appendMeta(
                root,
                reader,
                naiveTokens,
                targetSource,
                targetModule,
                targetSource == null ? List.of() : List.of(targetSource));
    }

    private static void appendMeta(
            ObjectNode root,
            ReadQueryContext reader,
            int naiveTokens,
            String targetSource,
            String targetModule,
            List<String> targetSources) {
        MetaEnvelope meta = org.treblereel.mcp.index.BuildStatusInspector.freshness(reader, 0, 0);
        ObjectNode metaNode = root.putObject("_meta");
        metaNode.put("index_id", meta.indexId());
        if (fresh(meta)) {
            // Every response carries _meta; when nothing is stale the full freshness breakdown is
            // all false/zero/empty, so only the identifying fields and the verdict are kept. Edits
            // that change no structure (docs, benchmark notes) only add the changed-file count.
            metaNode.put("indexed_at", meta.indexedAt());
            metaNode.put("indexed_commit", meta.lastCommit());
            if (meta.worktreeDirty()) {
                metaNode.put("worktree_dirty", true);
                metaNode.put("worktree_changed_files", meta.worktreeChangedFiles());
            }
            metaNode.put("stale_warning", false);
            metaNode.put("stale_scope", "current");
            metaNode.put("answer_confidence", "high");
            appendSourceOverlay(reader, metaNode, targetSources, false);
            capEarlierSettings(metaNode);
            appendRecovery(reader, metaNode);
            return;
        }
        if (reader.snapshot() != null) {
            metaNode.put(
                    "freshness_basis",
                    meta.staleReasons().contains("previous_generation")
                            ? "previous_prepared_generation"
                            : "prepared_input_observation");
            metaNode.set(
                    "input_observed_at",
                    reader.snapshot().worktree().path("observed_at").deepCopy());
        }
        metaNode.put("indexed_at", meta.indexedAt());
        metaNode.put("indexed_commit", meta.lastCommit());
        if (meta.currentCommit() == null) metaNode.putNull("current_commit");
        else metaNode.put("current_commit", meta.currentCommit());
        metaNode.put("commit_stale", meta.commitStale());
        metaNode.put("worktree_dirty", meta.worktreeDirty());
        metaNode.put("worktree_changed_files", meta.worktreeChangedFiles());
        metaNode.put("structural_changed_files", meta.structuralChangedFiles());
        metaNode.put("structure_stale", meta.structureStale());
        metaNode.set("stale_reasons", JSON.valueToTree(meta.staleReasons()));
        metaNode.put("stale_warning", meta.staleWarning());
        appendSourceOverlay(reader, metaNode, targetSources, true);
        String projectRoot = reader.index.getMetadata().get("project_root");
        if (unrelatedChanges(reader, root, metaNode, meta, projectRoot, targetSources)) {
            capEarlierSettings(metaNode);
            appendRecovery(reader, metaNode);
            return;
        }
        appendStaleScope(reader, metaNode, meta, projectRoot, targetSource, targetModule);
        capEarlierSettings(metaNode);
        appendRecovery(reader, metaNode);
    }

    /**
     * A target compiled with settings captured before a build file changed is not a high answer:
     * a changed dependency or language level can alter what its references resolve to.
     */
    private static void capEarlierSettings(ObjectNode metaNode) {
        if (metaNode.path("source_overlay").path("targets_built_with_earlier_settings").isEmpty())
            return;
        if (metaNode.path("answer_confidence").asText().equals("high"))
            metaNode.put("answer_confidence", "medium");
    }

    /**
     * What the generation took from sources nobody built in this checkout, and which of the
     * answer's targets are among them: their facts come from classes Quill compiled itself. A
     * current answer says so only when it is about such a target.
     */
    private static void appendSourceOverlay(
            ReadQueryContext reader,
            ObjectNode metaNode,
            List<String> targetSources,
            boolean always) {
        String recorded =
                reader.index.getMetadata().get(org.treblereel.mcp.index.SourceOverlay.METADATA);
        if (recorded == null) return;
        try {
            var overlay = JSON.readTree(recorded);
            java.util.Set<String> files = new java.util.HashSet<>();
            overlay.path("files").forEach(file -> files.add(file.asText()));
            overlay.path("dependents").forEach(file -> files.add(file.asText()));
            var targets = JSON.createArrayNode();
            for (String source : targetSources)
                if (source != null && files.contains(normalize(source)))
                    targets.add(normalize(source));
            if (!always && targets.isEmpty()) return;
            var node = metaNode.putObject("source_overlay");
            node.put("classes", overlay.path("classes").size());
            node.put("files", overlay.path("files").size());
            node.put("fallback", overlay.path("fallback").size());
            node.set("targets", targets);
            // A target compiled with settings captured before a build file changed: its facts
            // hold unless that change altered what the compiler resolves.
            java.util.Set<String> stale = new java.util.HashSet<>();
            overlay.path("stale_settings").forEach(file -> stale.add(file.asText()));
            var uncertain = JSON.createArrayNode();
            targets.forEach(target -> { if (stale.contains(target.asText())) uncertain.add(target.asText()); });
            if (!uncertain.isEmpty()) node.set("targets_built_with_earlier_settings", uncertain);
        } catch (java.io.IOException | RuntimeException unavailable) {
            org.treblereel.mcp.diagnostics.QuillLog.swallowed(unavailable);
        }
    }

    /**
     * Real use (caseflows, 2026-11): an active project's index lags some commit almost always, so
     * every answer said stale_scope "repository" and low confidence, whatever the commits changed.
     * When no change since the index bears on the target class, the answer keeps its confidence and
     * states only how many files changed.
     */
    private static boolean unrelatedChanges(
            ReadQueryContext reader,
            ObjectNode answer,
            ObjectNode metaNode,
            MetaEnvelope meta,
            String projectRoot,
            List<String> targetSources) {
        if (projectRoot == null || targetSources.isEmpty()) return false;
        try {
            Path root = Path.of(projectRoot);
            List<String> worktree =
                    reader.snapshot() == null
                            ? WorktreeSnapshotCache.shared().get(root).structuralChanges().stream()
                                    .map(WorktreeInspector.Change::projectPath)
                                    .map(ToolResponseSupport::normalize)
                                    .toList()
                            : reader.snapshot().structuralPaths();
            java.util.Set<String> changed = new java.util.TreeSet<>();
            if (!StaleRelevance.changedSinceIndex(
                    root, reader.index.getMetadata(), meta, worktree, changed)) return false;
            java.util.Set<String> names = new java.util.LinkedHashSet<>();
            java.util.Set<String> sources = new java.util.LinkedHashSet<>();
            for (String targetSource : targetSources) {
                if (targetSource == null || targetSource.isBlank()) return false;
                String source = normalize(targetSource);
                String name = source.substring(source.lastIndexOf('/') + 1);
                if (name.contains(".")) name = name.substring(0, name.lastIndexOf('.'));
                sources.add(source);
                names.add(name);
            }
            String stated = answer.toString();
            java.util.Set<String> listed =
                    StaleRelevance.listed(
                            reader.snapshot() == null ? null : reader.snapshot().drift(),
                            changed,
                            stated);
            if (listed == null
                    || !StaleRelevance.unrelated(
                            root, meta, changed, names, sources, stated, listed)) {
                if (listed != null && StaleRelevance.comparable(meta, changed, listed))
                    appendBearingChanges(reader, root, metaNode, changed);
                return false;
            }
            for (String field :
                    List.of(
                            "current_commit",
                            "commit_stale",
                            "worktree_dirty",
                            "worktree_changed_files",
                            "structural_changed_files",
                            "structure_stale",
                            "stale_reasons",
                            "freshness_basis",
                            "input_observed_at")) metaNode.remove(field);
            metaNode.put("stale_warning", false);
            metaNode.put("stale_scope", "unrelated_changes");
            metaNode.put("answer_confidence", "high");
            metaNode.putObject("changes_since_index")
                    .put("files", changed.size())
                    .put("relation", "none is or names the target");
            return true;
        } catch (RuntimeException unavailable) {
            org.treblereel.mcp.diagnostics.QuillLog.swallowed(unavailable);
            return false;
        }
    }

    /**
     * Whether a source changed since the index could hold a class this search pattern finds: a
     * class added or renamed after the index is not among the results, so an answer cannot be
     * called current by the classes it lists alone. True when the changes are unknown.
     */
    public static boolean changedSourceMatches(ReadQueryContext reader, String pattern) {
        MetaEnvelope meta = org.treblereel.mcp.index.BuildStatusInspector.freshness(reader, 0, 0);
        String projectRoot = reader.index.getMetadata().get("project_root");
        if (projectRoot == null || pattern == null) return true;
        try {
            Path root = Path.of(projectRoot);
            java.util.Set<String> changed = new java.util.TreeSet<>();
            List<String> worktree =
                    reader.snapshot() == null
                            ? WorktreeSnapshotCache.shared().get(root).structuralChanges().stream()
                                    .map(WorktreeInspector.Change::projectPath)
                                    .map(ToolResponseSupport::normalize)
                                    .toList()
                            : reader.snapshot().structuralPaths();
            if (!StaleRelevance.changedSinceIndex(
                    root, reader.index.getMetadata(), meta, worktree, changed)) return true;
            if (reader.snapshot() != null
                    && StaleRelevance.listed(reader.snapshot().drift(), changed, "") == null)
                return true;
            String simple = pattern.substring(pattern.lastIndexOf('.') + 1);
            var glob =
                    java.util.regex.Pattern.compile(
                            java.util.Arrays.stream(simple.split("\\*", -1))
                                    .map(java.util.regex.Pattern::quote)
                                    .collect(java.util.stream.Collectors.joining(".*")),
                            java.util.regex.Pattern.CASE_INSENSITIVE);
            for (String path : changed) {
                String name = path.substring(path.lastIndexOf('/') + 1);
                int dot = name.lastIndexOf('.');
                if (dot <= 0 || !Set.of(".java", ".kt", ".groovy", ".scala").contains(name.substring(dot)))
                    continue;
                if (glob.matcher(name.substring(0, dot)).matches()) return true;
            }
            return false;
        } catch (RuntimeException unavailable) {
            org.treblereel.mcp.diagnostics.QuillLog.swallowed(unavailable);
            return true;
        }
    }

    private static final int MAX_COMMAND_MODULES = 20;

    /**
     * The changes bear on the answer and are known file by file: name the modules that hold them
     * and the command that compiles those. caseflows (2026-11-27): the stale-classes warning
     * counted 172 modules by file times when 10 held the changed sources, and its command was a
     * second request away.
     */
    private static void appendBearingChanges(
            ReadQueryContext reader, Path root, ObjectNode metaNode, java.util.Set<String> changed) {
        ObjectNode changes = changesIn(reader, root, changed);
        if (changes == null) return;
        changes.put("relation", "some bear on the target");
        metaNode.set("changes_since_index", changes);
    }

    /**
     * The modules these changed files are in and the command that compiles them; null when a file
     * belongs to no module.
     */
    public static ObjectNode changesIn(
            ReadQueryContext reader, Path root, java.util.Collection<String> changed) {
        java.util.Set<String> modules = new java.util.TreeSet<>();
        for (String path : changed) {
            String module = moduleOf(root, path);
            if (module == null) return null;
            modules.add(module);
        }
        ObjectNode changes = JSON.createObjectNode();
        changes.put("files", changed.size());
        changes.set("modules", JSON.valueToTree(modules));
        if (modules.isEmpty() || modules.size() > MAX_COMMAND_MODULES) return changes;
        try {
            var contexts = JSON.createArrayNode();
            modules.forEach(
                    module -> contexts.addObject().putObject("resolution").put("module", module));
            for (com.fasterxml.jackson.databind.JsonNode command :
                    new org.treblereel.mcp.mcp.project.VerificationPlanQueries()
                            .plan(reader, root, contexts, JSON.createObjectNode())
                            .path("commands"))
                if (command.path("scope").asText().equals("quick_compile")) {
                    changes.put("compile", command.path("display").asText());
                    break;
                }
        } catch (RuntimeException unavailable) {
            org.treblereel.mcp.diagnostics.QuillLog.swallowed(unavailable);
        }
        return changes;
    }

    /** The nearest directory with a build file at or above this path; null when there is none. */
    private static String moduleOf(Path root, String path) {
        for (String at = path; at.contains("/"); ) {
            at = at.substring(0, at.lastIndexOf('/'));
            for (String build : List.of("pom.xml", "build.gradle", "build.gradle.kts"))
                if (java.nio.file.Files.isRegularFile(root.resolve(at).resolve(build))) return at;
        }
        for (String build : List.of("pom.xml", "build.gradle", "build.gradle.kts"))
            if (java.nio.file.Files.isRegularFile(root.resolve(build))) return ".";
        return null;
    }

    private static boolean fresh(MetaEnvelope meta) {
        return !meta.staleWarning()
                && !meta.structureStale()
                && !meta.commitStale()
                && meta.structuralChangedFiles() == 0
                && meta.staleReasons().isEmpty()
                && meta.currentCommit() != null;
    }

    private static void appendRecovery(ReadQueryContext reader, ObjectNode metaNode) {
        String projectRoot = reader.index.getMetadata().get("project_root");
        if (projectRoot == null) return;
        ProjectIndexStore.readRecovery(Path.of(projectRoot))
                .ifPresent(
                        recovery -> {
                            ObjectNode recoveryNode = metaNode.putObject("index_recovery");
                            recoveryNode.put("reason", recovery.reason());
                            recoveryNode.put("selected_index_id", recovery.selectedIndexId());
                            recoveryNode.put("recovered_at", recovery.recoveredAt());
                        });
    }

    private static void appendStaleScope(
            ReadQueryContext reader,
            ObjectNode metaNode,
            MetaEnvelope meta,
            String projectRoot,
            String targetSource,
            String targetModule) {
        if (!meta.structureStale()) {
            metaNode.put("stale_scope", "current");
            metaNode.put("answer_confidence", "high");
            return;
        }
        if (meta.staleReasons().contains("previous_generation")) {
            metaNode.put("stale_scope", "repository");
            metaNode.put("answer_confidence", "low");
            metaNode.put(
                    "recommended_action",
                    "Using the previous prepared generation; retry after background refresh");
            return;
        }
        if (meta.commitStale()
                && meta.structuralChangedFiles() == 0
                && !meta.staleReasons().contains("indexed_java_sources_changed")
                && !meta.staleReasons().contains("indexed_jvm_sources_changed")
                && !meta.staleReasons().contains("compiled_snapshot_changed")) {
            metaNode.put("stale_scope", "repository");
            metaNode.put("answer_confidence", "low");
            metaNode.put(
                    "recommended_action",
                    "Refresh the Quill index at the current commit; rebuilding is unnecessary when inputs are unchanged");
            return;
        }
        if (projectRoot == null || targetSource == null || targetSource.isBlank()) {
            metaNode.put("stale_scope", "repository");
            metaNode.put("answer_confidence", "low");
            metaNode.put(
                    "recommended_action",
                    "Compile structural changes, then refresh the Quill index");
            return;
        }
        if (meta.commitStale()) {
            metaNode.put("stale_scope", "repository");
            metaNode.put("answer_confidence", "low");
            metaNode.put("target_source_changed", false);
            metaNode.put("target_module_changed", false);
            metaNode.put(
                    "recommended_action",
                    "Refresh the Quill index at the current commit before consequential decisions");
            return;
        }

        String source = normalize(targetSource);
        String module =
                targetModule == null || targetModule.isBlank() ? "." : normalize(targetModule);
        List<String> changed =
                reader.snapshot() == null
                        ? WorktreeSnapshotCache.shared()
                                .get(Path.of(projectRoot))
                                .structuralChanges()
                                .stream()
                                .map(WorktreeInspector.Change::projectPath)
                                .map(ToolResponseSupport::normalize)
                                .toList()
                        : reader.snapshot().structuralPaths();
        boolean targetChanged = changed.stream().anyMatch(path -> path.equals(source));
        boolean moduleChanged =
                !".".equals(module)
                        && changed.stream()
                                .anyMatch(
                                        path ->
                                                path.equals(module)
                                                        || path.startsWith(module + "/"));
        if (targetChanged) {
            metaNode.put("stale_scope", "target");
            metaNode.put("answer_confidence", "low");
        } else if (moduleChanged) {
            metaNode.put("stale_scope", "module");
            metaNode.put("answer_confidence", "medium");
        } else {
            metaNode.put("stale_scope", "outside_target_module");
            metaNode.put("answer_confidence", "medium");
        }
        metaNode.put("target_source_changed", targetChanged);
        metaNode.put("target_module_changed", moduleChanged);
        metaNode.put(
                "recommended_action",
                "Compile structural changes, then refresh the Quill index before consequential decisions");
    }

    private static String normalize(String value) {
        String normalized = value.replace('\\', '/');
        while (normalized.startsWith("./")) normalized = normalized.substring(2);
        return normalized;
    }

    public static void appendPage(ObjectNode root, int showing, int total, int limit, int offset) {
        boolean hasMore = offset + showing < total;
        root.put("showing", showing);
        root.put("total", total);
        root.put("limit", limit);
        root.put("offset", offset);
        root.put("has_more", hasMore);
        root.put("truncated", offset > 0 || hasMore);
        if (hasMore) root.put("next_offset", offset + showing);
    }

    public static String errorResponse(String message) {
        return errorResponse("INVALID_ARGUMENT", message);
    }

    public static String errorResponse(String code, String message) {
        return errorNode(code, message).toString();
    }

    /** An INVALID_ARGUMENT error answer. */
    public static ObjectNode errorNode(String message) {
        return errorNode("INVALID_ARGUMENT", message);
    }

    public static ObjectNode errorNode(String code, String message) {
        return appendError(JSON.createObjectNode(), code, message);
    }

    public static ObjectNode appendError(ObjectNode root, String code, String message) {
        root.put("error_code", code);
        root.put("message", message);
        root.put("retryable", false);
        return root;
    }

    public static void appendRetryWith(ObjectNode root, String argument, String guidance) {
        root.put("retryable", true);
        root.putObject("retry_with").put(argument, guidance);
    }

    public static String classLookupError(
            ReadQueryContext reader, ClassTargetResolver.Lookup lookup, String target) {
        return classLookupErrorNode(reader, lookup, target).toString();
    }

    public static ObjectNode classLookupErrorNode(
            ReadQueryContext reader, ClassTargetResolver.Lookup lookup, String target) {
        ObjectNode root = ClassTargetResolver.errorResponse(JSON, lookup, target);
        appendDependencyHint(root, reader, lookup, target);
        appendMeta(root, reader, 0);
        return root;
    }

    /**
     * Framework and library classes (VertxProducer, jakarta Event, ...) are not in the application
     * index; point at the dependency index instead of a dead end. A miss inside a package the
     * application itself declares is more likely a misspelled application class.
     */
    private static void appendDependencyHint(
            ObjectNode root,
            ReadQueryContext reader,
            ClassTargetResolver.Lookup lookup,
            String target) {
        if (!"CLASS_NOT_FOUND".equals(lookup.errorCode())
                || !root.path("candidates").isEmpty()
                || target == null
                || target.contains("/")) return;
        int lastDot = target.lastIndexOf('.');
        if (lastDot <= 0) return;
        String packageName = target.substring(0, lastDot);
        if (!reader.symbols.searchClasses(packageName + ".%", 1).isEmpty()) {
            root.put(
                    "reason",
                    "No such class in application package "
                            + packageName
                            + "; check the name with search_classes");
            return;
        }
        root.put(
                "reason",
                "Not in indexed application bytecode; it may be a dependency, "
                        + "build-time (deployment) or runtime-generated class");
        root.putObject("next_step")
                .put("tool", "get_external_symbol_details")
                .putObject("arguments")
                .put("class_name", target);
        appendApplicationReferences(root, reader, target, null);
        if (root.has("application_references"))
            root.put(
                    "reason",
                    "Dependency class, not in the application index; application_references lists the application "
                            + "classes and members using it");
    }

    private static final int REFERENCE_LIMIT = 20;

    /**
     * What a usage, bean or hierarchy question about a dependency class can still be answered with:
     * the application classes referencing it and the members it annotates.
     */
    public static void appendApplicationReferences(
            ObjectNode root, ReadQueryContext reader, String target, java.util.Set<String> kinds) {
        appendApplicationReferences(root, reader, target, kinds, REFERENCE_LIMIT);
    }

    public static void appendApplicationReferences(
            ObjectNode root,
            ReadQueryContext reader,
            String target,
            java.util.Set<String> kinds,
            int limit) {
        java.util.Map<String, java.util.Set<String>> references = new java.util.TreeMap<>();
        reader.usages.findCurrentExternalTypeUses(target).stream()
                .filter(row -> kinds == null || kinds.contains(String.valueOf(row.usageKind())))
                .forEach(
                        row ->
                                references
                                        .computeIfAbsent(
                                                String.valueOf(row.className()),
                                                ignored -> new java.util.TreeSet<>())
                                        .add(String.valueOf(row.usageKind())));
        if (kinds == null || kinds.contains("ANNOTATION"))
            reader.symbols
                    .findMembersAnnotatedWith(target)
                    .forEach(
                            member ->
                                    references
                                            .computeIfAbsent(
                                                    member, ignored -> new java.util.TreeSet<>())
                                            .add("ANNOTATION"));
        if (references.isEmpty()) return;
        var lines = root.putArray("application_references");
        references.entrySet().stream()
                .limit(limit)
                .forEach(entry -> lines.add(entry.getKey() + " " + entry.getValue()));
        if (references.size() > limit)
            root.putObject("application_references_truncated")
                    .put("shown", limit)
                    .put("total", references.size());
    }

    public static String queryEvidence(
            String json,
            String tool,
            java.util.Map<String, Object> arguments,
            boolean full,
            int offset) {
        try {
            var root = JSON.readTree(json);
            presentQueryEvidence(root, tool, JSON.valueToTree(arguments), full, offset);
            return root.toString();
        } catch (com.fasterxml.jackson.core.JsonProcessingException invalid) {
            return json;
        }
    }

    /**
     * {@link #queryEvidence(String, String, java.util.Map, boolean, int)} applied to a parsed
     * answer in place.
     */
    public static void queryEvidence(
            ObjectNode root,
            String tool,
            java.util.Map<String, Object> arguments,
            boolean full,
            int offset) {
        presentQueryEvidence(root, tool, JSON.valueToTree(arguments), full, offset);
    }

    /**
     * Coverage that states nothing beyond "all indexed scopes scanned and fresh". Apollo: every
     * find_usages and get_call_hierarchy answer carried it at 1.1-1.4 KB, 7-11 calls per case.
     */
    /** The only gap is an open page window, which has_more already states. */
    private static boolean pageWindowOnly(ObjectNode coverage) {
        var reasons = coverage.path("incomplete_reasons");
        return reasons.size() == 1 && "page_window_incomplete".equals(reasons.get(0).asText());
    }

    private static boolean nominal(ObjectNode coverage) {
        com.fasterxml.jackson.databind.JsonNode outputs = coverage.path("compiled_outputs");
        return coverage.path("scan_complete").asBoolean()
                && (coverage.path("page_complete").asBoolean() || pageWindowOnly(coverage))
                && (coverage.path("indexed_scope_verified").asBoolean() || pageWindowOnly(coverage))
                && !coverage.path("scope_inventory_truncated").asBoolean()
                && coverage.path("incomplete_reasons").isArray()
                && (coverage.path("incomplete_reasons").isEmpty() || pageWindowOnly(coverage))
                && "complete".equals(coverage.path("module_discovery").asText())
                && "matching".equals(coverage.path("source_snapshot").path("state").asText())
                && "fresh".equals(outputs.path("state").asText())
                && !outputs.path("changed_after_index").asBoolean()
                && outputs.path("stale_module_count").asInt(0) == 0
                && coverage.path("missing_test_output_module_count").asInt(0) == 0
                && coverage.path("unclassified_handle_reference_groups").asInt(0) == 0
                && coverage.path("legacy_dynamic_reference_groups").asInt(0) == 0;
    }

    private static ObjectNode evidenceRequest(String tool, ObjectNode arguments, int offset) {
        var request = JSON.createObjectNode().put("tool", tool);
        var args =
                arguments.deepCopy().put("evidence_detail", "full").put("evidence_offset", offset);
        request.set("arguments", args);
        return request;
    }

    private static void presentQueryEvidence(
            com.fasterxml.jackson.databind.JsonNode value,
            String tool,
            ObjectNode arguments,
            boolean full,
            int offset) {
        if (value instanceof ObjectNode object) {
            if (!full
                    && object.path("decision_owner").asText().equals("mcp_client")
                    && (object.has("verification_plan") || object.has("diagnostics"))) {
                var summary = ProjectAvailabilityResponses.summary(object);
                object.removeAll();
                object.setAll(summary);
            }
            if (!tool.equals("find_workspace_usages") && object.path("project").isTextual()) {
                arguments = arguments.deepCopy();
                arguments.set("project", object.path("project").deepCopy());
            }
            for (var entry : List.copyOf(object.properties())) {
                String field = entry.getKey();
                if (field.equals("coverage") && entry.getValue() instanceof ObjectNode coverage) {
                    coverage.put("evidence_detail", full ? "full" : "summary");
                    var scopes = coverage.path("indexed_scopes");
                    if (full && scopes.isArray()) {
                        // 50 scopes per evidence page keep a full page inside the response budget
                        // even for long module paths.
                        int total = scopes.size(),
                                from = Math.min(offset, total),
                                to = from + Math.min(SCOPE_PAGE, total - from);
                        var page = JSON.createArrayNode();
                        scopes.valueStream().skip(from).limit(to - from).forEach(page::add);
                        coverage.set("indexed_scopes", page);
                        var paging = coverage.putObject("indexed_scopes_page");
                        appendPage(paging, to - from, total, SCOPE_PAGE, offset);
                        var indexId =
                                coverage.has("index_id")
                                        ? coverage.path("index_id")
                                        : object.path("_meta").path("index_id");
                        if (!indexId.isMissingNode()) paging.set("index_id", indexId.deepCopy());
                        if (to < total)
                            paging.set("next_page_request", evidenceRequest(tool, arguments, to));
                    } else if (!full) {
                        countOnly(coverage, "indexed_scopes", "indexed_scope_count");
                        countOnly(
                                coverage,
                                "missing_test_output_modules",
                                "missing_test_output_module_count");
                        if (coverage.path("compiled_outputs") instanceof ObjectNode outputs)
                            countOnly(outputs, "stale_modules", "stale_module_count");
                        coverage.set("details_request", evidenceRequest(tool, arguments, 0));
                        if (nominal(coverage)) {
                            ObjectNode compact = JSON.createObjectNode();
                            compact.put("state", "complete");
                            compact.put(
                                    "meaning",
                                    "every indexed scope scanned, sources and compiled outputs match the index");
                            compact.set("not_covered", coverage.path("not_covered").deepCopy());
                            compact.set(
                                    "incomplete_reasons",
                                    coverage.path("incomplete_reasons").deepCopy());
                            compact.set(
                                    "details_request", coverage.path("details_request").deepCopy());
                            object.set("coverage", compact);
                        }
                    }
                } else if (!full
                        && Set.of("project_warnings", "unavailable_projects").contains(field)
                        && entry.getValue().isArray()) {
                    var warnings = JSON.createArrayNode();
                    entry.getValue()
                            .forEach(
                                    // A workspace answer may already hold them as lines.
                                    warning ->
                                            warnings.add(
                                                    warning.isObject()
                                                            ? ProjectAvailabilityResponses.summary(
                                                                    warning)
                                                            : warning));
                    object.set(field, warnings);
                } else {
                    presentQueryEvidence(entry.getValue(), tool, arguments, full, offset);
                }
            }
        } else if (value.isArray()) {
            for (var item : value) presentQueryEvidence(item, tool, arguments, full, offset);
        }
    }

    private static void countOnly(ObjectNode object, String field, String count) {
        var values = object.remove(field);
        if (values == null) return;
        if (values.isArray()) {
            if (!object.has(count)) object.put(count, values.size());
        } else if (values.isNull()) object.putNull(count);
    }

    private static final java.util.Set<String> SUMMARY_INVENTORIES =
            java.util.Set.of(
                    "source_sets",
                    "stale_source_sets",
                    "directories",
                    "indexed_modules",
                    "modules",
                    "requested_modules",
                    "command_modules",
                    "quick_compile_modules",
                    "unresolved_modules",
                    "missing_modules",
                    "missing_classpath_modules",
                    "stale_modules",
                    "repository_stale_modules",
                    "changed_inputs");

    /** Presentation only: call after decisions that require complete inventories. */
    public static List<String> summarizeInventories(ObjectNode root) {
        var omitted = new java.util.ArrayList<String>();
        summarizeInventories(root, "", omitted);
        return List.copyOf(omitted);
    }

    private static void summarizeInventories(
            com.fasterxml.jackson.databind.JsonNode value, String path, List<String> omitted) {
        if (value instanceof ObjectNode object) {
            for (var entry : List.copyOf(object.properties())) {
                String field = entry.getKey();
                var items = object.path(field);
                String child = path.isEmpty() ? field : path + "." + field;
                if (items.isArray()
                        && SUMMARY_INVENTORIES.contains(field)
                        && !object.has(field + "_count")) {
                    object.put(field + "_count", items.size());
                    object.put(field + "_has_more", items.size() > 5);
                    if (field.equals("source_sets")) {
                        var counts = object.putObject("source_sets_status_counts");
                        for (var item : items) {
                            String status = item.path("status").asText("unknown");
                            counts.put(status, counts.path(status).asInt() + 1);
                        }
                    }
                    if (items.size() > 5) {
                        var sample = JSON.createArrayNode();
                        items.valueStream().limit(5).forEach(sample::add);
                        object.set(field, sample);
                        items = sample;
                        omitted.add(child + "_after_first_5");
                    }
                }
                summarizeInventories(items, child, omitted);
            }
        } else if (value.isArray()) {
            for (var item : value) summarizeInventories(item, path, omitted);
        }
    }

    public static boolean isProducer(String kind) {
        return "PRODUCER_METHOD".equals(kind) || "PRODUCER_FIELD".equals(kind);
    }
}

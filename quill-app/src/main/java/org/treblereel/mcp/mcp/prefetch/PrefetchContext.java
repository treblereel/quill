package org.treblereel.mcp.mcp.prefetch;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.*;
import java.nio.file.*;
import java.util.*;
import java.util.regex.Pattern;
import org.treblereel.mcp.core.*;
import org.treblereel.mcp.db.ReadQueryContext;
import org.treblereel.mcp.diagnostics.QuillLog;
import org.treblereel.mcp.mcp.change.MethodImpactQueries;
import org.treblereel.mcp.mcp.config.ConfigurationDeclarationLocations;
import org.treblereel.mcp.mcp.config.ConfigurationReferenceQueries;
import org.treblereel.mcp.mcp.config.ConfigurationSourceEvidence;
import org.treblereel.mcp.mcp.query.StructureToolQueries;
import org.treblereel.mcp.mcp.query.SymbolToolQueries;
import org.treblereel.mcp.mcp.support.ClassTargetResolver;
import org.treblereel.mcp.mcp.support.ConfigurationEvidenceCompaction;
import org.treblereel.mcp.mcp.support.ResponseCompaction;
import org.treblereel.mcp.model.*;

/** Generic identifier lookup, never a classifier of question wording or benchmark tasks. */
public final class PrefetchContext {
    private static final ObjectMapper JSON = Json.MAPPER;
    private static final Pattern IDENTIFIER = Pattern.compile("[\\p{L}_$][\\p{L}\\p{N}_$.]*");
    private static final Pattern CONFIG_KEY = Pattern.compile("%?[\\p{L}_][\\p{L}\\p{N}_.-]*");
    private static final Pattern METHOD =
            Pattern.compile(
                    "([\\p{L}_$][\\p{L}\\p{N}_$.]*)#([\\p{L}_$][\\p{L}\\p{N}_$]*\\([^()\\n]*\\))");
    // Class#member without a parameter list names a field; injected fields carry the resolution.
    private static final Pattern FIELD =
            Pattern.compile(
                    "([\\p{L}_$][\\p{L}\\p{N}_$.]*)#([\\p{L}_$][\\p{L}\\p{N}_$]*)(?![\\p{L}\\p{N}_$(])");

    // "the holder parameter of the constructor of a.B" or "parameter holder of the constructor of
    // a.B": constructor injection named in words, as Spring beans usually take dependencies.
    private static final Pattern CONSTRUCTOR_PARAMETER =
            Pattern.compile(
                    "(?:\\b([\\p{L}_$][\\p{L}\\p{N}_$]*) parameter|\\bparameter ([\\p{L}_$][\\p{L}\\p{N}_$]*))"
                            + " of (?:the )?constructor of ([\\p{L}_$][\\p{L}\\p{N}_$.]*[\\p{L}\\p{N}_$])");

    public static ObjectNode collect(ReadQueryContext db, Path root, String prompt)
            throws Exception {
        return collect(db, root, prompt, null);
    }

    public static ObjectNode collect(
            ReadQueryContext db, Path root, String prompt, String previousEndpoint)
            throws Exception {
        return collect(db, root, prompt, previousEndpoint, false);
    }

    public static ObjectNode collect(
            ReadQueryContext db,
            Path root,
            String prompt,
            String previousEndpoint,
            boolean deliveredCurrentIndex)
            throws Exception {
        WorktreeSnapshotCache.shared().invalidate(root);
        var freshness = org.treblereel.mcp.index.BuildStatusInspector.freshness(db, 0, 0);
        ObjectNode result = facts(db, root, prompt, previousEndpoint, deliveredCurrentIndex);
        // casehub 2026-11: a failed Maven log named in the prompt says what failed.
        List<ObjectNode> logs = BuildLogFact.facts(root, prompt);
        for (int i = logs.size() - 1; i >= 0; i--) result.withArray("facts").insert(0, logs.get(i));
        if (!logs.isEmpty() && !result.has("index_id"))
            result.put("index_id", db.index.getMetadata().getOrDefault("index_id", "unknown"));
        if (!logs.isEmpty() && !result.has("status")) result.put("status", "ready");
        // Real use (2026-11-21): a stale index sent only {"status":"index_stale"}, and an active
        // project's index lags its commits most of the time. Each target's own source is still
        // checked by hash; its relations may miss what the changed files did.
        if (freshness.structureStale() && "ready".equals(result.path("status").asText())) {
            java.util.TreeSet<String> changed = new java.util.TreeSet<>();
            boolean known = changedSinceIndex(root, db.index.getMetadata(), freshness, changed);
            // caseflows 2026-11: an active project's index always lags some commit, so half its
            // packets were stale and, by the instructions, to be re-read. Changes that cannot
            // bear on these facts leave them as indexed.
            if (known
                    && org.treblereel.mcp.mcp.support.StaleRelevance.unrelated(
                            root, freshness, changed, result.path("facts")))
                result.putObject("changes_since_index")
                        .put("files", changed.size())
                        .put("relation", "none names a target or is named in these facts");
            else
                result.put("status", "stale")
                        .set("stale_scope", staleScope(freshness, changed, known));
        }
        ObjectNode unbuilt = unbuiltChanges(db, root, freshness);
        if (unbuilt != null) {
            // Alone in the packet it is the whole message: no stale status about facts that are
            // not there.
            if (result.path("facts").isEmpty()) {
                result.put("status", "ready");
                result.remove("stale_scope");
            }
            result.withArray("facts").add(unbuilt);
            if (!result.has("index_id"))
                result.put("index_id", db.index.getMetadata().getOrDefault("index_id", "unknown"));
            if (!result.has("status")) result.put("status", "ready");
        }
        return result;
    }

    private static final Set<String> COMPILED_INPUTS =
            Set.of(".java", ".kt", ".groovy", ".scala");
    private static final Set<String> BUILD_FILES =
            Set.of("pom.xml", "build.gradle", "build.gradle.kts", "settings.gradle", "settings.gradle.kts");

    /**
     * Commits in this checkout that nobody compiled here: which modules they are in and the command
     * that compiles those. caseflows (2026-11-27): an agent built in worktrees and merged, and the
     * main checkout's index stayed six commits behind for hours with nothing saying why. As a fact
     * of the packet it is delivered once, and again when another merge changes it. Nothing is said
     * while a build result waits to be indexed.
     */
    private static ObjectNode unbuiltChanges(
            ReadQueryContext db, Path root, org.treblereel.mcp.model.MetaEnvelope freshness) {
        try {
            if (!freshness.commitStale()) return null;
            Path events = root.resolve(".quill/build-events");
            if (java.nio.file.Files.isDirectory(events)) {
                try (var pending = java.nio.file.Files.list(events)) {
                    if (pending.findAny().isPresent()) return null;
                }
            }
            List<String> committed =
                    org.treblereel.mcp.core.GitAnalyzer.changedPaths(
                            root,
                            db.index.getMetadata().get("last_commit"),
                            freshness.currentCommit(),
                            org.treblereel.mcp.model.IndexDrift.MAX_FILES + 1);
            if (committed == null
                    || committed.size() > org.treblereel.mcp.model.IndexDrift.MAX_FILES) return null;
            List<String> compiled =
                    committed.stream()
                            .filter(
                                    path -> {
                                        String name = path.substring(path.lastIndexOf('/') + 1);
                                        int dot = name.lastIndexOf('.');
                                        return BUILD_FILES.contains(name)
                                                || dot > 0
                                                        && COMPILED_INPUTS.contains(
                                                                name.substring(dot));
                                    })
                            .sorted()
                            .toList();
            if (compiled.isEmpty()) return null;
            ObjectNode changes =
                    org.treblereel.mcp.mcp.support.ToolResponseSupport.changesIn(db, root, compiled);
            if (changes == null || changes.path("modules").isEmpty()) return null;
            ObjectNode fact = JSON.createObjectNode();
            fact.put("kind", "unbuilt_changes");
            fact.put("indexed_commit", db.index.getMetadata().get("last_commit"));
            fact.setAll(changes);
            fact.put(
                    "effect",
                    "Quill facts about these modules come from the build before these commits");
            return fact;
        } catch (Exception unavailable) {
            org.treblereel.mcp.diagnostics.QuillLog.swallowed(unavailable);
            return null;
        }
    }

    private static boolean changedSinceIndex(
            Path root,
            Map<String, String> metadata,
            org.treblereel.mcp.model.MetaEnvelope freshness,
            java.util.Set<String> changed) {
        return org.treblereel.mcp.mcp.support.StaleRelevance.changedSinceIndex(
                root,
                metadata,
                freshness,
                WorktreeSnapshotCache.shared().get(root).structuralChanges().stream()
                        .map(org.treblereel.mcp.core.WorktreeInspector.Change::projectPath)
                        .toList(),
                changed);
    }

    /**
     * The changes a stale index does not reflect: its reasons and the structural files involved.
     */
    static ObjectNode staleScope(
            org.treblereel.mcp.model.MetaEnvelope freshness,
            java.util.SortedSet<String> changed,
            boolean known) {
        ObjectNode scope = JSON.createObjectNode();
        var reasons = scope.putArray("reasons");
        freshness.staleReasons().forEach(reasons::add);
        if (!known) scope.put("committed_changes", "unknown");
        var files = scope.putArray("changed_files");
        changed.stream().limit(10).forEach(files::add);
        if (changed.size() > 10) scope.put("changed_files_total", changed.size());
        return scope;
    }

    private static boolean quoted(String prompt, int start, int end) {
        if (start == 0 || end >= prompt.length()) return false;
        char before = prompt.charAt(start - 1), after = prompt.charAt(end);
        return before == after && (before == '`' || before == '"' || before == '\'');
    }

    private static ObjectNode facts(
            ReadQueryContext db,
            Path root,
            String prompt,
            String previousEndpoint,
            boolean deliveredCurrentIndex)
            throws Exception {
        ObjectNode result = JSON.createObjectNode().put("basis", "literal indexed identifiers");
        var metadata = db.index.getMetadata();
        if (EndpointPrefetch.hasRoute(prompt)) return EndpointPrefetch.collect(db, root, prompt);
        JsonNode hashes = JSON.readTree(metadata.getOrDefault("java_source_hashes", "{}"));
        var method = METHOD.matcher(prompt);
        boolean methods = method.find();
        var field = FIELD.matcher(prompt);
        boolean fields = field.find();
        var parameter = CONSTRUCTOR_PARAMETER.matcher(prompt);
        boolean parameters = parameter.find();
        if (methods || fields || parameters) {
            result.put(
                            "basis",
                            methods
                                    ? "exact indexed method impact"
                                    : "exact indexed injection points")
                    .put("index_id", metadata.getOrDefault("index_id", "unknown"));
            var selected = result.putArray("facts");
            var missing = result.putArray("unavailable");
            result.putArray("ambiguities");
            Set<String> selectors = new HashSet<>();
            if (parameters)
                do {
                    String owner = parameter.group(3),
                            name =
                                    parameter.group(1) != null
                                            ? parameter.group(1)
                                            : parameter.group(2);
                    if (!selectors.add(owner + "#" + name)) continue;
                    if (selectors.size() > 3) {
                        missing.addObject().put("status", "member_target_limit");
                        break;
                    }
                    JsonNode point = memberFact(db, root, hashes, owner, name, missing);
                    if (!point.isNull()) selected.add(point);
                } while (parameter.find());
            if (fields)
                do {
                    String owner = field.group(1), name = field.group(2);
                    if (!selectors.add(owner + "#" + name)) continue;
                    if (selectors.size() > 3) {
                        missing.addObject().put("status", "member_target_limit");
                        break;
                    }
                    JsonNode point = memberFact(db, root, hashes, owner, name, missing);
                    if (!point.isNull()) selected.add(point);
                } while (field.find());
            if (methods)
                do {
                    String target = method.group(1), selector = method.group(2);
                    if (!selectors.add(target + "#" + selector)) continue;
                    if (selectors.size() > 3) {
                        missing.addObject().put("status", "method_target_limit");
                        break;
                    }
                    JsonNode impact = methodFact(db, root, hashes, target, selector, missing);
                    if (!impact.isNull()) selected.add(impact);
                } while (method.find());
            ProfileActivation.annotate(db, root, result, prompt);
            return restated(result).put("status", "ready");
        }
        Map<String, List<ClassRecord>> names = new HashMap<>();
        for (var cls : db.symbols.findAllClasses())
            if ("current".equals(cls.lifecycle()) && !"orphan_output".equals(cls.origin())) {
                names.computeIfAbsent(cls.className(), k -> new ArrayList<>()).add(cls);
                String shortName = cls.className().substring(cls.className().lastIndexOf('.') + 1);
                names.computeIfAbsent(shortName, k -> new ArrayList<>()).add(cls);
            }
        var facts = result.putArray("facts");
        var ambiguous = result.putArray("ambiguities");
        var unavailable = result.putArray("unavailable");
        Set<String> configurationKeys = db.references.findConfigurationKeys();
        configurationKeys.stream()
                .map(ConfigurationSourceEvidence::baseKey)
                .toList()
                .forEach(configurationKeys::add);
        Set<String> emittedKeys = new HashSet<>();
        var keys = CONFIG_KEY.matcher(prompt);
        while (keys.find() && facts.size() < 3) {
            String key = keys.group().replaceAll("\\.+$", "");
            // Apollo v3: "spring.profiles.active=github,auth" in every prompt's context took the
            // budget;
            // a key the prompt assigns a value to is a given, not a question.
            if (assignedInPrompt(prompt, keys.end())) continue;
            // caseflows 2026-11: "of", "from", "timeout" and the project's own name answered as
            // keys. A key of one segment is a common word; only a quoted one names a key.
            if (!key.contains(".") && !quoted(prompt, keys.start(), keys.end())) continue;
            if (!configurationKeys.contains(key) || !emittedKeys.add(key)) continue;
            ObjectNode evidence =
                    (ObjectNode)
                            new ConfigurationReferenceQueries()
                                    .find(db, key, null, "all", null, 12, 0, "declared");
            ConfigurationPrefetchAnnotations.append(db, evidence);
            // Related declarations name framework keys the lookup itself did not.
            ConfigurationReferenceQueries.frameworkKeyPhases(db, key, evidence);
            ConfigurationMethodSource.append(db, evidence);
            ConfigurationPrefetchAnnotations.compact(evidence);
            ConfigurationDeclarationLocations.compact(evidence);
            ConfigurationEvidenceCompaction.compact(evidence);
            evidence.remove("_meta");
            var fact =
                    facts.addObject()
                            .put("kind", "configuration")
                            .put("tool", "find_configuration_references");
            fact.putObject("arguments").put("key", key).put("view", "declared").put("limit", 12);
            // Scope is carried by indexed_references_complete, resource coverage and
            // runtime/activation flags.
            fact.set("evidence", evidence);
        }
        Set<Integer> seen = new HashSet<>();
        Set<String> seenNames = new HashSet<>();
        var matcher = IDENTIFIER.matcher(prompt);
        while (matcher.find() && facts.size() + ambiguous.size() + unavailable.size() < 3) {
            String token = matcher.group().replaceAll("\\.+$", "");
            List<ClassRecord> matches =
                    names.getOrDefault(token, List.of()).stream().distinct().toList();
            if (matches.isEmpty() && token.contains(".") && seenNames.add(token)) {
                // A qualified name that is no application class: a package, or a type from
                // dependencies.
                // Apollo AQ-048: a generated source says where it comes from; its implementer alone
                // did not.
                ObjectNode named = GeneratedSourceFact.fact(db, root, token);
                if (named == null) named = NameTargetPrefetch.packageFact(db, token);
                if (named == null) named = NameTargetPrefetch.typeProviders(db, token);
                if (named == null) named = NameTargetPrefetch.generatedClassFact(db, token);
                if (named != null) {
                    facts.add(named);
                    continue;
                }
            }
            while (matches.isEmpty() && token.contains(".")) {
                token = token.substring(0, token.lastIndexOf('.'));
                matches = names.getOrDefault(token, List.of()).stream().distinct().toList();
            }
            if (matches.size() > 1) {
                ambiguous.addObject().put("identifier", token).put("status", "ambiguous");
                continue;
            }
            if (matches.size() != 1 || !seen.add(matches.get(0).id())) continue;
            var cls = matches.get(0);
            String source = cls.sourceFile();
            if (source == null) {
                unavailable
                        .addObject()
                        .put("class", cls.className())
                        .put("status", "source_unknown");
                continue;
            }
            Path file = root.resolve(source).toRealPath();
            if (!file.startsWith(root.toRealPath())) {
                unavailable
                        .addObject()
                        .put("class", cls.className())
                        .put("status", "source_outside_root");
                continue;
            }
            String relative = root.toRealPath().relativize(file).toString().replace('\\', '/');
            String hash = hashes.path(relative).asText();
            if (hash.isBlank() || !hash.equals(SourceFileHashes.hash(file))) {
                unavailable
                        .addObject()
                        .put("class", cls.className())
                        .put("status", "source_hash_unavailable_or_changed");
                continue;
            }
            ObjectNode fact =
                    (ObjectNode)
                            new SymbolToolQueries()
                                    .getSymbolDetails(db, cls.className(), false, null, 10, 0);
            ClassPrefetchRelations.append(db, fact, cls);
            // A walk over the callers: only for questions about scope or call context.
            if (QuestionFocus.fields(prompt).contains("entry_contexts")) {
                var entries = EntryContexts.of(db, cls);
                if (entries != null) {
                    fact.set("entry_contexts", entries);
                    fact.put("entry_contexts_basis", EntryContexts.BASIS);
                }
            }
            NameTargetPrefetch.appendGenerated(db, fact, cls.className(), root);
            fact.put("source_sha256", hash);
            facts.add(fact);
        }
        if (facts.isEmpty()
                && ambiguous.isEmpty()
                && unavailable.isEmpty()
                && previousEndpoint != null)
            return EndpointPrefetch.collect(db, root, previousEndpoint, deliveredCurrentIndex);
        result.put("index_id", metadata.getOrDefault("index_id", "unknown"));
        ProfileActivation.annotate(db, root, result, prompt);
        return restated(result).put("status", "ready");
    }

    private static ObjectNode restated(ObjectNode result) {
        for (JsonNode fact : result.path("facts"))
            if (fact instanceof ObjectNode object) PrefetchRestatements.strip(object);
        return result;
    }

    /** The injection point a field target names, with its owner's bean, or why there is none. */
    /** The method impact of {@code target#selector}, or null after recording why not. */
    private static JsonNode methodFact(
            ReadQueryContext db,
            Path root,
            JsonNode hashes,
            String target,
            String selector,
            ArrayNode missing)
            throws Exception {
        var lookup = ClassTargetResolver.resolve(db, target);
        if (lookup.error() != null) {
            missing.add(ClassTargetResolver.errorResponse(JSON, lookup, target));
            return com.fasterxml.jackson.databind.node.NullNode.getInstance();
        }
        String source = lookup.cls().sourceFile();
        if (source == null) {
            missing.addObject().put("status", "source_unknown");
            return com.fasterxml.jackson.databind.node.NullNode.getInstance();
        }
        Path file = root.resolve(source).toRealPath();
        String hash =
                hashes.path(root.toRealPath().relativize(file).toString().replace('\\', '/'))
                        .asText();
        if (!file.startsWith(root.toRealPath())
                || hash.isBlank()
                || !hash.equals(SourceFileHashes.hash(file))) {
            missing.addObject().put("status", "source_hash_unavailable_or_changed");
            return com.fasterxml.jackson.databind.node.NullNode.getInstance();
        }
        ObjectNode impact = new MethodImpactQueries().get(db, target, selector, 200);
        if (impact.has("error") || impact.has("error_code")) {
            missing.add(impact);
            return com.fasterxml.jackson.databind.node.NullNode.getInstance();
        }
        if (!hash.equals(SourceFileHashes.hash(file))) {
            missing.addObject().put("status", "inputs_changed");
            return com.fasterxml.jackson.databind.node.NullNode.getInstance();
        }
        impact.remove("_meta");
        MethodPrefetchRelations.compactImpact(impact);
        MethodPrefetchRelations.append(db, root, impact);
        impact.put("source_sha256", hash);
        return impact;
    }

    /**
     * {@code Class#name} without a parameter list: an injected field; else a field its constructor
     * sets from an injected parameter (Apollo AQ-015: Spring constructor injection); else a method
     * of that name (Apollo AQ-028: "ReleaseController#createRelease" got no packet).
     */
    private static JsonNode memberFact(
            ReadQueryContext db,
            Path root,
            JsonNode hashes,
            String owner,
            String name,
            ArrayNode missing)
            throws Exception {
        ArrayNode probe = JSON.createArrayNode();
        JsonNode point =
                injectionPointFact(
                        db,
                        owner,
                        name,
                        probe,
                        candidate ->
                                name.equals(candidate.path("field").asText())
                                        || name.equals(candidate.path("member").asText()));
        if (!point.isNull()) return point;
        var lookup = ClassTargetResolver.resolve(db, owner);
        if (lookup.error() == null) {
            var members = db.symbols.findClassMembers(lookup.cls().id());
            var field =
                    members.stream()
                            .filter(m -> "FIELD".equals(m.kind()) && name.equals(m.name()))
                            .findFirst();
            if (field.isPresent()) {
                var select = constructorParameter(members, name, field.get().typeName());
                if (select != null) {
                    JsonNode viaConstructor =
                            injectionPointFact(db, owner, name, JSON.createArrayNode(), select);
                    if (!viaConstructor.isNull()) {
                        ((ObjectNode) viaConstructor).put("set_by_constructor_parameter", name);
                        return viaConstructor;
                    }
                }
            } else if (members.stream()
                    .anyMatch(m -> "METHOD".equals(m.kind()) && name.equals(m.name())))
                return methodFact(db, root, hashes, owner, name, missing);
            else {
                // A constructor parameter no field is named after.
                for (var constructor : members) {
                    int index =
                            "CONSTRUCTOR".equals(constructor.kind())
                                    ? constructor.parameterNames().indexOf(name)
                                    : -1;
                    if (index < 0 || index >= constructor.parameterTypes().size()) continue;
                    var select =
                            constructorParameter(
                                    members, name, constructor.parameterTypes().get(index));
                    JsonNode viaConstructor =
                            select == null
                                    ? com.fasterxml.jackson.databind.node.NullNode.getInstance()
                                    : injectionPointFact(
                                            db, owner, name, JSON.createArrayNode(), select);
                    if (!viaConstructor.isNull()) return viaConstructor;
                }
            }
        }
        missing.addAll(probe);
        return com.fasterxml.jackson.databind.node.NullNode.getInstance();
    }

    /**
     * Picks the constructor-parameter injection point a field is set from: the parameter named like
     * the field, else the only parameter of its type; points come in parameter order.
     */
    private static java.util.function.Predicate<JsonNode> constructorParameter(
            List<org.treblereel.mcp.model.ClassMemberRecord> members, String field, String type) {
        for (var constructor : members) {
            if (!"CONSTRUCTOR".equals(constructor.kind())) continue;
            List<String> types = constructor.parameterTypes();
            int index = constructor.parameterNames().indexOf(field);
            if (index < 0 && types.stream().filter(type::equals).count() == 1)
                index = types.indexOf(type);
            if (index < 0 || index >= types.size()) continue;
            String required = types.get(index);
            int rank = (int) types.subList(0, index).stream().filter(required::equals).count();
            int[] seen = {0};
            return point ->
                    "CONSTRUCTOR_PARAM".equals(point.path("kind").asText())
                            && required.equals(point.path("required_type").asText())
                            && seen[0]++ == rank;
        }
        return null;
    }

    private static JsonNode injectionPointFact(
            ReadQueryContext db,
            String owner,
            String name,
            ArrayNode missing,
            java.util.function.Predicate<JsonNode> select)
            throws Exception {
        JsonNode points = new StructureToolQueries().getInjectionPoints(db, owner);
        if (points.has("error") || points.has("error_code")) {
            ObjectNode gap = missing.addObject().put("target", owner + "#" + name);
            gap.put(
                    "status",
                    points.path("error_code").asText(points.path("error").asText("lookup_failed")));
            return com.fasterxml.jackson.databind.node.NullNode.getInstance();
        }
        for (JsonNode point : points.path("injection_points")) {
            if (!select.test(point)) continue;
            ObjectNode fact =
                    JSON.createObjectNode()
                            .put("kind", "injection_point")
                            .put("tool", "list_injection_points")
                            .put("target", points.path("target").asText() + "#" + name)
                            .put("owner_scope", points.path("scope").asText())
                            .put("owner_bean_kind", points.path("bean_kind").asText());
            fact.set("injection_point", point);
            fact.set(
                    "qualifier_origin",
                    JSON.valueToTree(
                            QualifierOrigin.lines(db, points.path("target").asText(), point)));
            List<String> selection =
                    SpringCandidateSelection.forPoint(
                            db, points.path("target").asText(), name, point);
            if (selection != null) fact.set("spring_selection", JSON.valueToTree(selection));
            if (points.has("resolution_context"))
                fact.set("resolution_context", points.get("resolution_context"));
            String required = point.path("required_type").asText();
            var candidates = ClassPrefetchRelations.instanceCandidates(db, required);
            if (!candidates.isEmpty())
                fact.set("instance_candidates", JSON.valueToTree(candidates));
            ClassPrefetchRelations.appendCandidateConditions(fact, candidates);
            var observers = ClassPrefetchRelations.eventObservers(db, required);
            if (!observers.isEmpty()) fact.set("observers", JSON.valueToTree(observers));
            if ("FIELD".equals(point.path("kind").asText())
                    || "CONSTRUCTOR_PARAM".equals(point.path("kind").asText())) {
                var used = fieldReads(db, points.path("target").asText(), name);
                if (!used.isEmpty()) fact.set("used_in", JSON.valueToTree(used));
            }
            if (point.path("resolved_to").isNull() || point.path("resolved_to").isMissingNode()) {
                String checked = applicationCandidatesChecked(db, required);
                if (checked != null) fact.put("application_candidates_checked", checked);
            }
            return fact;
        }
        missing.addObject()
                .put("target", owner + "#" + name)
                .put("status", "not_an_injection_point");
        return com.fasterxml.jackson.databind.node.NullNode.getInstance();
    }

    private static final int FIELD_READ_LIMIT = 6;

    /**
     * Where an injected field is read, as "method line N: source line". V41 CQ-023: given the
     * injection point and its candidates, agents still opened the source to see how it is used.
     */
    static List<String> fieldReads(ReadQueryContext db, String owner, String field)
            throws Exception {
        var rows = db.usages.findFieldReads(owner, field);
        String projectRoot = db.index.getMetadata().get("project_root");
        List<String> lines = new ArrayList<>();
        Map<String, List<String>> sources = new HashMap<>();
        for (var row : rows) {
            String method =
                    String.valueOf(row.fromMethod())
                            .replaceFirst("^lambda\\$(.+)\\$\\d+$", "$1 (lambda)");
            String reader = String.valueOf(row.reader());
            String label = reader.equals(owner) ? method : reader + "#" + method;
            List<String> file = List.of();
            if (projectRoot != null && row.sourceFile() != null) {
                file =
                        sources.computeIfAbsent(
                                row.sourceFile(),
                                path -> {
                                    try {
                                        return java.nio.file.Files.readAllLines(
                                                java.nio.file.Path.of(projectRoot).resolve(path));
                                    } catch (Exception unreadable) {
                                        QuillLog.swallowed(unreadable);
                                        return List.of();
                                    }
                                });
            }
            for (JsonNode number : JSON.readTree(String.valueOf(row.evidenceLines()))) {
                int n = number.asInt();
                // A multi-line statement starts at the evidence line; show the line naming the
                // field, through its end.
                int at = n;
                for (int i = n; i > 0 && i <= file.size() && i < n + 5; i++)
                    if (file.get(i - 1).contains(field)) {
                        at = i;
                        break;
                    }
                StringBuilder statement = new StringBuilder();
                for (int i = at; i > 0 && i <= file.size() && i < at + 3; i++) {
                    statement
                            .append(statement.isEmpty() ? "" : " ")
                            .append(file.get(i - 1).strip());
                    String part = file.get(i - 1).strip();
                    if (part.endsWith(";") || part.endsWith("{") || part.endsWith("}")) break;
                }
                n = at;
                String code = statement.toString();
                if (code.length() > 140) code = code.substring(0, 140) + "...";
                String line = label + " line " + n + (code.isEmpty() ? "" : ": " + code);
                if (!lines.contains(line)) lines.add(line);
                if (lines.size() >= FIELD_READ_LIMIT) return lines;
            }
        }
        return lines;
    }

    /**
     * The scope a "no application bean" rests on: application classes extending or implementing the
     * raw required type (transitively through indexed classes) and beans listing it, @Typed
     * included. V55 CQ-010: without it Codex re-proved the absence with rg.
     */
    static String applicationCandidatesChecked(ReadQueryContext db, String required) {
        String raw =
                required.contains("<") ? required.substring(0, required.indexOf('<')) : required;
        if (raw.isBlank()) return null;
        var classes = db.symbols.findAllClasses();
        java.util.Set<String> reached = new java.util.HashSet<>(java.util.List.of(raw));
        boolean changed = true;
        while (changed) {
            changed = false;
            for (var cls : classes) {
                if (reached.contains(cls.className())) continue;
                if (reached.contains(cls.superclass())
                        || cls.interfaces().stream().anyMatch(reached::contains)) {
                    reached.add(cls.className());
                    changed = true;
                }
            }
        }
        int subtypes = reached.size() - 1;
        long beans = db.beans.countBeansOfRawType(raw);
        long totalBeans = db.beans.countAllBeanRows();
        if (subtypes > 0 && beans > 0) return null;
        return (subtypes == 0
                        ? "no application class extends or implements " + raw
                        : subtypes + " application classes extend or implement " + raw)
                + " (of "
                + classes.size()
                + " indexed); "
                + (beans == 0
                        ? "no application bean has it among its bean types, @Typed included"
                        : beans + " application beans have it among their bean types")
                + " (of "
                + totalBeans
                + ")";
    }

    private static boolean assignedInPrompt(String prompt, int end) {
        int i = end;
        while (i < prompt.length() && prompt.charAt(i) == ' ') i++;
        return i < prompt.length() && prompt.charAt(i) == '=';
    }

    /**
     * Every session pays for this context once. The hosts cap hook context at about twice this:
     * Claude Code at 10,000 characters (beyond it only a 2,000-character preview), Codex at about
     * 2,500 tokens. At 5,000 bytes half of 88 recorded benchmark contexts were cut; at 7,500 under
     * a third are, for about 840 bytes more per session on average.
     */
    static final int CONTEXT_LIMIT_BYTES = 7500;

    /**
     * In removal order, at any depth; these hold little that an answer needs. Limits and coverage
     * never go.
     */
    private static final List<String> OPTIONAL_FIELDS =
            List.of(
                    "caller_result_use",
                    "class_occurrences",
                    "meta_annotations",
                    "dependency_metrics",
                    "external_dependencies",
                    "external_dependency_breakdown",
                    "test_classes",
                    "related_source_files",
                    // Apollo AQ-028: a hundred bytes over, these went whole in the shrink step and
                    // marked a packet partial whose asked-for facts were all there. A question
                    // about tests keeps declaring_class_tests (QuestionFocus).
                    "name_in_source",
                    "declaring_class_tests",
                    "symbol_id",
                    "descriptor",
                    "_meta",
                    "generated_classes",
                    "generated_creation_evidence",
                    "override_evidence",
                    "methods",
                    "field_read_source",
                    "same_event_observers",
                    // Provenance and navigation of a configuration fact (V68 CQ-039).
                    "related_declaration_provenance",
                    "declaration_basis",
                    "configuration_resources",
                    "key_constants",
                    // Apollo AQ-035: the creating @Bean methods of a method's non-bean class went
                    // whole, marking the packet partial; questions about creation ask for them.
                    "created_by_bean_methods",
                    // Apollo AQ-013: how Spring picks among candidates matters only to questions
                    // about that choice; AQ-004/AQ-007 lost the bean fact to it.
                    "spring_candidate_selection",
                    "spring_selection",
                    // Apollo AQ-007/AQ-045: candidates of a class's ambiguous points matter only to
                    // injection questions, which ask for them and so keep them.
                    "ambiguous_candidates");

    /**
     * What a fact is about and how far it reaches: the rest can go first, so the fact can still be
     * followed up.
     */
    private static final Set<String> FACT_IDENTITY =
            Set.of(
                    "kind",
                    "tool",
                    "arguments",
                    "target",
                    "class",
                    "method",
                    "signature",
                    "parameter_names",
                    "jvm_name",
                    "source",
                    "location",
                    "coverage",
                    "counts",
                    "limitations",
                    "status",
                    "injection_point");

    /** How far a fact reaches: removing these would make what remains read as complete. */
    private static final Set<String> REACH =
            Set.of(
                    "has_more",
                    "truncated",
                    "total",
                    "showing",
                    "limit",
                    "offset",
                    "complete",
                    "scope",
                    "runtime_execution_proven");

    private static final List<String> REACH_SUFFIXES =
            List.of("_truncated", "_scope", "_basis", "_complete");

    /**
     * Cut only when nothing else is left: without the selected body, recorded agents read the whole
     * file; without the bound interceptors (V62 CQ-026) they searched for them over three more
     * turns; an endpoint's methods, once halved to its handler, hold the handler body (other facts'
     * methods go with OPTIONAL_FIELDS); halved calls (V66 CQ-027) lost ObjectMapper#readValue from
     * every answer, though the body stayed; halved same_type_providers (Apollo AQ-005) lost the
     * LDAP provider while 25 consumers stayed.
     */
    private static final Set<String> LAST_RESORT =
            Set.of(
                    "selected_method_source",
                    "framework_contract",
                    "thread_hops",
                    "beans_reached_after",
                    "dependency_interceptors",
                    "methods",
                    "calls",
                    "same_type_providers",
                    "framework_lookups",
                    "produced_bean_injected_into",
                    "produces",
                    "references",
                    "source_precedence",
                    "application_key_phase",
                    "programmatic_property_sources");

    /**
     * Calls this many lines long are the method's own work; a longer list (a factory's internals)
     * may be halved.
     */
    private static final int LAST_RESORT_CALLS = 6;

    /**
     * Apollo AQ-011: a producer's 16-line factory calls were kept whole while its consumers went.
     */
    /**
     * Never removed whole while anything else can go, yet their lists may be halved: Apollo AQ-041
     * asks for Java callers, tests and SpEL callers together.
     */
    private static final Set<String> WHOLE_ONLY =
            Set.of("expression_references", "production_callers", "test_callers", "delegate_tests");

    private static boolean lastResort(String field, JsonNode value, JsonNode owner) {
        // An empty expression list says only "none"; it must not outlive the callers (Apollo
        // AQ-011).
        if ("expression_references".equals(field)) return value.path("total").asInt() > 0;
        if (WHOLE_ONLY.contains(field)) return true;
        if ("calls".equals(field)) return value.size() <= LAST_RESORT_CALLS;
        // A configuration key's definitions and reads; Apollo AQ-041: other "references" lists
        // (SpEL calls) are not.
        if ("references".equals(field)) return owner != null && owner.has("resolution_scope");
        return LAST_RESORT.contains(field);
    }

    /**
     * A shorter field is a statement rather than a body of evidence, and removing it saves little.
     */
    private static final int MIN_FIELD_CUT_BYTES = 64;

    private static final int PROPORTIONATE_FACTOR = 4;
    private static final int MIN_PROPORTIONATE_BYTES = 512;

    /** Quotes, colon and comma around a marker, and the shown/total object inside it. */
    private static final int TRUNCATION_NOTE_BYTES = 30;

    /** Portable hook budget: omit complete facts explicitly instead of letting clients cut JSON. */
    /** Fields the current question asks about; read by {@link #lastResort} during one bound. */
    private static final ThreadLocal<Set<String>> ASKED = ThreadLocal.withInitial(Set::of);

    /** Budget plan item 13: the fields the question asks about are cut last. */
    public static void boundContext(ObjectNode data, String prompt) {
        boundContext(data, prompt, CONTEXT_LIMIT_BYTES);
    }

    /** With an explicit budget: tests of the cutting order state the budget they are sized for. */
    static void boundContext(ObjectNode data, String prompt, int limit) {
        ASKED.set(QuestionFocus.fields(prompt));
        try {
            bound(data, limit);
        } finally {
            ASKED.remove();
        }
    }

    public static void boundContext(ObjectNode data) {
        bound(data, CONTEXT_LIMIT_BYTES);
    }

    private static void bound(ObjectNode data, final int limit) {
        if (!(data.path("facts") instanceof ArrayNode facts)) return;
        // Direct evidence takes precedence over navigation and index diagnostics.
        for (String field : OPTIONAL_FIELDS) {
            if (size(data) <= limit) break;
            if (ASKED.get().contains(field)) continue;
            if (!removeField(facts, field)) continue;
            // A general Spring rule, not index evidence: naming its removal cost Apollo AQ-045
            // two facts.
            if (!UNLISTED_OMISSIONS.contains(field))
                data.withArray("context_omitted_fields").add(field);
            // V68 CQ-039: these hold navigation and diagnostics, not evidence; "partial" for them
            // made Claude
            // repeat the lookup the prefetch had done. The omission stays stated in
            // context_omitted_fields.
            data.put("context_limit_bytes", limit).put("context_truncated", true);
        }
        // Lists lose half and other fields go whole, each cut stated, before whole facts go.
        if (size(data) > limit)
            data.put("context_limit_bytes", limit)
                    .put("context_truncated", true)
                    .put("status", "partial");
        while (size(data) > limit && shrink(data, facts, limit)) {}
        while (size(data) > limit && !facts.isEmpty()) {
            JsonNode omitted = facts.remove(facts.size() - 1);
            data.put("context_limit_bytes", limit)
                    .put("context_truncated", true)
                    .put("status", "partial");
            var missing =
                    data.withArray("unavailable")
                            .addObject()
                            .put("status", "prefetch_context_limit");
            for (String key : List.of("kind", "tool", "target", "arguments"))
                if (omitted.has(key)) missing.set(key, omitted.get(key));
        }
        // A cut packet says where the rest is; the sentence may itself need room (Cryostat CQ-028).
        if (data.path("context_truncated").asBoolean()
                && data.path("instructions").isTextual()
                && !data.path("instructions").asText().endsWith(PrefetchRestatements.CUT_POINTER)) {
            data.put(
                    "instructions",
                    data.path("instructions").asText() + PrefetchRestatements.CUT_POINTER);
            if (size(data) > limit) bound(data, limit);
        }
    }

    /** After {@link #boundContext}: a pointer to a field the budget removed would dangle. */
    public static void stateRepeatsOnce(ObjectNode data) {
        ResponseCompaction.stateOnce(data);
    }

    private static boolean removeField(JsonNode node, String field) {
        boolean removed = false;
        // An endpoint's methods hold the handler body (V41-V62 CQ-032: its @PermissionsAllowed);
        // the list is halved instead.
        if ("methods".equals(field) && "operation_methods".equals(node.path("kind").asText()))
            return false;
        if (node instanceof ObjectNode object && object.remove(field) != null) {
            removed = true;
            removeCompanions(object, field);
        }
        for (JsonNode child : node) removed |= removeField(child, field);
        return removed;
    }

    private static int size(JsonNode data) {
        return data.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
    }

    private static void removeCompanions(ObjectNode object, String field) {
        object.remove(
                List.of(
                        field + "_truncated",
                        field + "_basis",
                        field + "_scope",
                        field + "_common"));
        // The selection rule explains the candidates; without them it says nothing.
        if (field.equals("ambiguous_candidates")) object.remove("spring_candidate_selection");
    }

    /** Removed without a note in context_omitted_fields: rules, not evidence. */
    private static final Set<String> UNLISTED_OMISSIONS =
            Set.of("spring_candidate_selection", "spring_selection");

    private static boolean statesReach(String field) {
        return REACH.contains(field) || REACH_SUFFIXES.stream().anyMatch(field::endsWith);
    }

    /** A cut and the bytes it frees after paying for the note that states it. */
    private record Cut(
            ObjectNode owner,
            String field,
            int frees,
            boolean list,
            boolean lastResort,
            boolean asked) {}

    /**
     * Applies the smallest cut that fits the budget, or else the largest, so a small overrun never
     * costs a large field.
     */
    private static boolean shrink(ObjectNode data, ArrayNode facts, int limit) {
        List<Cut> cuts = new ArrayList<>();
        collectLists(facts, cuts);
        for (JsonNode fact : facts)
            if (fact instanceof ObjectNode object) {
                collectFields(object, cuts);
                // V68 CQ-039: a configuration fact keeps everything in evidence, whose only cut was
                // its references.
                if (object.path("evidence") instanceof ObjectNode evidence)
                    collectFields(evidence, cuts);
            }
        cuts.removeIf(cut -> cut.frees() <= 0);
        if (cuts.isEmpty()) return false;
        // Three tiers: ordinary fields, then the static last resorts, then what the question asks
        // about.
        List<Cut> others = cuts.stream().filter(cut -> !cut.lastResort() && !cut.asked()).toList();
        if (others.isEmpty()) others = cuts.stream().filter(cut -> !cut.asked()).toList();
        // Among the fields the question asks about, halve lists before any goes whole (Apollo
        // AQ-041 lost its
        // one SpEL reference and the interface contracts while three test lists stayed).
        if (others.isEmpty()) others = cuts.stream().filter(Cut::list).toList();
        if (!others.isEmpty()) cuts = others;
        int over = size(data) - limit;
        // Several small cuts are better than one far larger than the overrun.
        int proportionate = Math.max(over * PROPORTIONATE_FACTOR, MIN_PROPORTIONATE_BYTES);
        List<Cut> small = cuts.stream().filter(cut -> cut.frees() <= proportionate).toList();
        List<Cut> pool = small.isEmpty() ? cuts : small;
        Cut cut =
                pool.stream()
                        .filter(c -> c.frees() >= over)
                        .min(Comparator.comparingInt(Cut::frees))
                        .orElseGet(
                                () ->
                                        pool.stream()
                                                .max(Comparator.comparingInt(Cut::frees))
                                                .orElseThrow());
        if (cut.list()) trim(data, cut.owner(), cut.field(), limit);
        else {
            cut.owner().remove(cut.field());
            removeCompanions(cut.owner(), cut.field());
            data.withArray("context_omitted_fields").add(cut.field());
        }
        return true;
    }

    private static void collectFields(ObjectNode fact, List<Cut> cuts) {
        boolean otherContent =
                fact.properties().stream()
                                .filter(
                                        entry ->
                                                !FACT_IDENTITY.contains(entry.getKey())
                                                        && !statesReach(entry.getKey()))
                                .count()
                        > 1;
        if (!otherContent) return;
        fact.properties()
                .forEach(
                        entry -> {
                            String field = entry.getKey();
                            JsonNode value = entry.getValue();
                            boolean longList = value instanceof ArrayNode list && list.size() >= 2;
                            boolean verdict =
                                    value.isNumber() || value.isBoolean() || value.isNull();
                            int bytes = size(value);
                            if (FACT_IDENTITY.contains(field)
                                    || statesReach(field)
                                    || longList
                                    || verdict
                                    || bytes < MIN_FIELD_CUT_BYTES
                                    || mostlyList(value)) return;
                            cuts.add(
                                    new Cut(
                                            fact,
                                            field,
                                            bytes + 1,
                                            false,
                                            lastResort(field, value, fact),
                                            ASKED.get().contains(field)));
                        });
    }

    /** Halving such a value keeps most of what removing it would lose. */
    private static boolean mostlyList(JsonNode value) {
        List<Cut> lists = new ArrayList<>();
        collectLists(value, lists);
        return lists.stream().anyMatch(list -> list.frees() * 4 >= size(value));
    }

    private static void collectLists(JsonNode node, List<Cut> cuts) {
        collectLists(node, cuts, false);
    }

    /**
     * A list inside a last-resort field (framework_contract.rules) is cut as late as the field
     * itself.
     */
    private static void collectLists(JsonNode node, List<Cut> cuts, boolean insideLastResort) {
        if (node instanceof ObjectNode object) {
            object.properties()
                    .forEach(
                            entry -> {
                                boolean lastResort =
                                        insideLastResort
                                                || lastResort(
                                                        entry.getKey(), entry.getValue(), object);
                                if (entry.getValue() instanceof ArrayNode list
                                        && list.size() >= 2) {
                                    int removed = 0;
                                    for (int i = list.size() / 2; i < list.size(); i++)
                                        removed += size(list.get(i)) + 1;
                                    String marker = entry.getKey() + "_truncated";
                                    int note =
                                            object.has(marker)
                                                    ? 0
                                                    : marker.length() + TRUNCATION_NOTE_BYTES;
                                    cuts.add(
                                            new Cut(
                                                    object,
                                                    entry.getKey(),
                                                    removed - note,
                                                    true,
                                                    lastResort,
                                                    // A long list the question asks about may still
                                                    // be halved (Apollo AQ-046).
                                                    ASKED.get().contains(entry.getKey())
                                                            && list.size() <= LAST_RESORT_CALLS));
                                }
                                // Kept whole, but its own list may be halved (Apollo AQ-041).
                                boolean inherited =
                                        lastResort && !WHOLE_ONLY.contains(entry.getKey());
                                collectLists(entry.getValue(), cuts, inherited);
                            });
        } else if (node instanceof ArrayNode list)
            for (JsonNode child : list) collectLists(child, cuts, insideLastResort);
    }

    /**
     * Drops a list's last items until the packet fits, at most half of them, and records
     * shown/total next to it. Halving outright for a small overrun left Apollo AQ-043 with 13 of 26
     * consumers and a thousand bytes unused.
     */
    private static void trim(ObjectNode data, ObjectNode owner, String field, int limit) {
        ArrayNode list = (ArrayNode) owner.get(field);
        String marker = field + "_truncated";
        int total = owner.path(marker).path("total").asInt(list.size());
        int keep = list.size() / 2;
        do {
            list.remove(list.size() - 1);
            owner.putObject(marker).put("shown", list.size()).put("total", total);
        } while (list.size() > keep && size(data) > limit);
    }

    private PrefetchContext() {}
}

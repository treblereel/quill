package org.treblereel.mcp.mcp.support;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.List;
import org.treblereel.mcp.db.ReadQueryContext;
import org.treblereel.mcp.model.ClassRecord;
import org.treblereel.mcp.model.FileRecord;
import org.treblereel.mcp.mcp.semantic.SymbolContract;

/** Resolves the class identifiers accepted by MCP tools into one current index entity. */
public final class ClassTargetResolver {

    public record Lookup(ClassRecord cls, String errorCode, String error, List<ClassRecord> candidates,
            List<FileRecord> fileCandidates) {
        public static Lookup found(ClassRecord cls) {
            return new Lookup(cls, null, null, List.of(), List.of());
        }

        static Lookup error(String code, String message, List<ClassRecord> candidates,
                List<FileRecord> fileCandidates) {
            return new Lookup(null, code, message, candidates, fileCandidates);
        }

        public boolean found() {
            return cls != null;
        }
    }

    private ClassTargetResolver() {}

    /** An absolute path inside the indexed project, as the path the index records; else null. */
    private static String projectRelative(ReadQueryContext reader, String target) {
        try {
            if (target.indexOf('#') >= 0 || target.length() > 4096) return null;
            java.nio.file.Path path = java.nio.file.Path.of(target);
            if (!path.isAbsolute()) return null;
            String root = reader.index.getMetadata().get("project_root");
            if (root == null) return null;
            java.nio.file.Path project = java.nio.file.Path.of(root).toAbsolutePath().normalize();
            path = path.normalize();
            if (!path.startsWith(project) || path.equals(project)) return null;
            return project.relativize(path).toString().replace('\\', '/');
        } catch (RuntimeException notAPath) {
            return null;
        }
    }

    public static Lookup resolve(ReadQueryContext reader, String target) {
        if (target == null || target.isBlank()) {
            return Lookup.error("MISSING_TARGET", "Class target or symbol_id is required",
                    List.of(), List.of());
        }
        String relative = projectRelative(reader, target);
        if (relative != null) return resolve(reader, relative);
        try {
            var reference = SymbolContract.parse(target);
            if (reference.isPresent()) {
                var identity = reference.get();
                var matches = reader.symbols.findClassesByName(identity.className()).stream()
                        .filter(cls -> identity.matchesSource(cls.sourceFile())).toList();
                if (matches.size() == 1) return Lookup.found(matches.getFirst());
                if (matches.size() > 1) return Lookup.error("AMBIGUOUS_CLASS", "Ambiguous class context",
                        matches, List.of());
                return Lookup.error("CLASS_NOT_FOUND", "Symbol owner is not present in the current index",
                        List.of(), List.of());
            }
        } catch (SymbolContract.ParseException error) {
            return Lookup.error(error.errorCode(), error.getMessage(),
                    List.of(), List.of());
        }
        // Class#member names a member; a class tool answers for its owner, members included.
        int hash = target.indexOf('#');
        if (hash > 0 && !target.contains("/")) return resolve(reader, target.substring(0, hash));
        var exactNames = reader.symbols.findClassesByName(target);
        if (exactNames.size() == 1) return Lookup.found(exactNames.getFirst());
        if (exactNames.size() > 1) {
            return Lookup.error("AMBIGUOUS_CLASS", "Ambiguous class context",
                    exactNames, List.of());
        }

        var exactPath = reader.symbols.findClassByPath(target);
        if (exactPath.isPresent()) return Lookup.found(exactPath.get());

        // Source spells a nested class Outer.Inner; the index holds its binary name Outer$Inner.
        if (!target.contains("/") && !target.contains("$")) {
            String binary = target;
            for (int dot = binary.lastIndexOf('.'); dot > 0; dot = binary.lastIndexOf('.', dot - 1)) {
                binary = binary.substring(0, dot) + '$' + binary.substring(dot + 1);
                var nested = reader.symbols.findClassesByName(binary);
                if (nested.size() == 1) return Lookup.found(nested.getFirst());
                if (nested.size() > 1) return Lookup.error("AMBIGUOUS_CLASS", "Ambiguous class context",
                        nested, List.of());
            }
        }

        if (!target.contains(".")) {
            List<ClassRecord> shortNameCandidates =
                    reader.symbols.findClassesByShortName(target);
            if (shortNameCandidates.size() == 1) {
                return Lookup.found(shortNameCandidates.getFirst());
            }
            if (shortNameCandidates.size() > 1) {
                return Lookup.error("AMBIGUOUS_CLASS", "Ambiguous class name",
                        shortNameCandidates, List.of());
            }
        }

        String basename = target.replace('\\', '/');
        basename = basename.substring(basename.lastIndexOf('/') + 1);
        if (basename.endsWith(".java") || basename.endsWith(".kt")) {
            basename = basename.substring(0, basename.lastIndexOf('.'));
        }
        return Lookup.error(
                "CLASS_NOT_FOUND", "Class not found",
                reader.symbols.searchClasses(basename, 5),
                reader.index.findFileCandidates(target, 5));
    }

    public static ObjectNode errorResponse(ObjectMapper json, Lookup lookup, String target) {
        ObjectNode root = json.createObjectNode();
        ToolResponseSupport.appendError(root, lookup.errorCode(), lookup.error());
        root.put("target", target);
        if ("Ambiguous class context".equals(lookup.error())) {
            root.put("reason", "The same FQCN exists in more than one module/source set; "
                    + "use its project path to select a concrete class");
        }
        root.set("accepted_target_types", json.valueToTree(
                List.of("symbol_id", "fqcn", "short_class_name", "project_path",
                        "repository_path")));
        ArrayNode candidates = root.putArray("candidates");
        for (ClassRecord candidate : lookup.candidates()) {
            ObjectNode node = candidates.addObject();
            node.put("class", candidate.className());
            node.put("file", candidate.sourceFile());
            node.put("origin", candidate.origin());
            node.put("lifecycle", candidate.lifecycle());
            if (candidate.module() != null) node.put("module", candidate.module());
            if (candidate.sourceSet() != null) node.put("source_set", candidate.sourceSet());
        }
        for (FileRecord candidate : lookup.fileCandidates()) {
            ObjectNode node = candidates.addObject();
            node.put("file", candidate.repositoryPath());
            node.put("origin", candidate.origin());
            node.put("lifecycle", candidate.lifecycle());
            if (candidate.module() != null) node.put("module", candidate.module());
            if (candidate.sourceSet() != null) node.put("source_set", candidate.sourceSet());
            node.put("reason", "matching Java source basename");
        }
        if ("AMBIGUOUS_CLASS".equals(lookup.errorCode())) {
            ToolResponseSupport.appendRetryWith(root, "target",
                    "Use one candidate's project path or symbol_id");
        }
        appendUncompiledSource(root, lookup, target);
        return root;
    }

    /**
     * A class whose own source file is indexed but which has no compiled class: the build Quill
     * indexed skipped that source set, for example one only a Maven profile adds. Saying so spares
     * a search for a misspelled name.
     */
    private static void appendUncompiledSource(ObjectNode root, Lookup lookup, String target) {
        if (!"CLASS_NOT_FOUND".equals(lookup.errorCode()) || target == null
                || target.contains("/") || target.contains("#")) return;
        String path = target.replace('.', '/');
        for (FileRecord file : lookup.fileCandidates()) {
            String repositoryPath = file.repositoryPath();
            if (repositoryPath == null
                    || !(repositoryPath.endsWith("/" + path + ".java")
                            || repositoryPath.endsWith("/" + path + ".kt"))) continue;
            ObjectNode source = root.putObject("uncompiled_source");
            source.put("file", repositoryPath);
            if (file.module() != null) source.put("module", file.module());
            if (file.sourceSet() != null) source.put("source_set", file.sourceSet());
            root.put("reason", "Its source is indexed, but the build Quill indexed did not compile "
                    + (file.sourceSet() == null ? "it" : "source set " + file.sourceSet())
                    + (file.module() == null ? "" : " of module " + file.module())
                    + "; build that source set (for example with the Maven profile that adds it) "
                    + "to index the class");
            return;
        }
    }
}

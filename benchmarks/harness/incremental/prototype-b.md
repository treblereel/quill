# Prototype B: the previous index database as state

Branch `claude/proto-b-db-state-a6c514`, on top of `release/0.6.0` (633ba37d, stable class and file
ids). Code: `quill-app/.../index/DatabaseDelta.java` (planner and base reader),
`ProjectInitializer.indexLocked` (wiring, `refreshUnchanged`, `writeAndPublish`),
`IndexWriter.writeDelta` (table scopes), `ClassFileSnapshot.classHashes/restrictTo/referrers`.
Test: `quill-app/.../index/DatabaseDeltaTest.java` (each update checked against a fresh index with
`compare_index.py`).

## How an update runs

An update with a base generation takes one of three paths, chosen after the class files are read
(before the Jandex scan):

1. **unchanged_inputs** (`database_write_mode`): per-class class-file hashes, source input hashes,
   build files, dependency jars, module classpath, source roots, compiled outputs and indexer
   version all equal the base's. No analysis runs: Git is analysed, the file inventory rebuilt from
   the base's classes and occurrences, and only `files`, `classes`, `metadata` and the three `git_*`
   tables are diffed; every other table is kept byte for byte. If the inventory would reclassify a
   class (lifecycle, origin, file id), this path gives up and the class delta runs.
2. **class_delta**: the global inputs match but classes changed. The planner computes the affected
   classes (below); per-class extraction (annotations, members, occurrences, bytecode calls/fields/
   edges, JVM API, Kotlin source debug) runs only for them, and their rows replace the base's
   (`TableScope.OWNED`). Global steps run in full; the bytecode dependency edges of unaffected
   classes are read back from the base database instead of re-extracted.
3. **incremental / fresh** (unchanged code path): no base, base of another schema version or
   without the delta metadata, any global input changed, or more than half the classes affected
   (projects above 50 classes).

## Row ownership per table

| table | owner | on a class delta |
|---|---|---|
| class_occurrences, class_annotations, class_members, jvm_api, kotlin_source_debug | class (`class_id`) | OWNED: rows of affected and removed classes replaced, others kept |
| method_calls, method_evidence, field_accesses | class (`from_class_id`) | OWNED, same |
| dependencies | mixed | FULL; bytecode edges (CALLS, CONSTRUCTS, FIELD_ACCESS, TYPE_USE, *_REFERENCE) of unaffected classes read from the base, DI and service edges recomputed |
| classes, files | project | FULL (inventory, bean flags, file ids) |
| beans, injection_points, cdi_problems | project | FULL (resolution is global) |
| configuration_definitions/usages, resource_usages | project | FULL |
| class_external_deps, kotlin_declarations, module_classpath, external_beans | project | FULL (cheap, from the Jandex index / build) |
| git_file_stats, git_commits, git_commit_files | Git | FULL |
| metadata | project | FULL; `method_calls`/`field_accesses` counts recounted from the patched tables |

Why per-class rows can be kept: each of those extractors reads one class's bytes (or its Jandex
`ClassInfo`) plus lookups of other classes by name: whether a name is an application class
(bytecode edges are dropped otherwise), annotation types for meta-annotations and annotation
values, source files for occurrences. So a class's rows change only when its own bytes or source
change or when a name it mentions changes meaning.

**Affected classes** = seeds (class-file hash changed or added; source file changed, matched by
`source_file` or by the conventional path of the top-level class) + every class whose class file
mentions a seed or a removed class (byte search of the internal and dotted name over the whole
class file, a superset) + known subclasses/implementors of seeds + transitively the referrers of
any affected annotation type (meta-annotation chains) + every class with a `SERVICE_*` row in the
base (those rows come from bytecode and from service files alike and cannot be attributed).
After the inventory, a class whose dependency eligibility (current, not orphan) changed without
being affected has its own and its referrers' bytecode edges rebuilt, since the base dropped
edges touching non-current classes.

## Global facts recomputed and why

- Jandex scan (shard-cached) and class records: needed by bean resolution and the inventory.
- Bean resolution (CDI/Spring), external beans, ApplicationContextResolver.refine, injection
  edges: a bean added anywhere can change resolution anywhere (non-goal of the design).
- FileInventory, ConfigurationScanner (reads all class files for programmatic usages and test
  profiles), ServiceProviderScanner, endpoints detail in metadata, GeneratedBytecodeScanner.
- Git analysis when HEAD or the worktree moved (both paths).

## Fallbacks to the full path

Base unreadable, `PRAGMA user_version` differs, base lacks the new metadata
(`class_file_hashes`, `git_source_classes`, `dependency_jars_fingerprint`,
`build_files_fingerprint`, `indexer_version`); indexer version, build files (pom.xml, Gradle
build/settings/properties, version catalog, .mvn config of root and modules), dependency jar
fingerprint (path, size, mtime) or index status/detail, source or input roots, module discovery,
compiled-output metadata, or module classpath differ; affected share above 50%.

New metadata written by every generation (fresh too, so `compare_index` stays equal):
`class_file_hashes` (class name -> 16-hex hash over output path and bytes), `git_source_classes`
(source path -> class name, the exact map GitAnalyzer used, so the unchanged path maps commit files
to classes as a fresh run would), and the three fingerprints above.

## Fixture results (tests/multimodule-maven, 8 classes, native build of this branch)

Every scenario `equal` to a fresh `init --index-only`:

| scenario | path | wall | rows ins/del | stage_timings_ms (non-zero) |
|---|---|---|---|---|
| no_change (`--force`) | unchanged_inputs | 0.4 s | 4 / 4 | worktree_snapshot 11, index_setup 7, dependency 4, git 6, file_inventory 4; total 52 |
| commit_only | unchanged_inputs | 0.4 s | 8 / 8 | worktree_snapshot 11, index_setup 9, dependency 3, git 5, file_inventory 8; total 53 |
| class_added | class_delta (1 of 9) | 0.7 s | 25 / 18 | application_scan 154, analysis_setup 12, bean_resolution 5, bytecode 2, file_inventory 4; total 206 |
| class_body | class_delta (1 of 9) | 0.9 s | 14 / 14 | application_scan 186, analysis_setup 16, bean_resolution 9, bytecode 2, file_inventory 136; total 386 |
| class_removed | class_delta | 0.6 s | 18 / 25 | application_scan 12, analysis_setup 10, bean_resolution 5, bytecode 3, git 11; total 89 |
| module_rebuilt | up to date | 0.3 s | - | (fingerprint check, unchanged) |

The fixture is too small for timings to mean anything; the point is equivalence and which stages
run. On the unchanged path `application_scan`, `analysis_setup`, `bean_resolution`,
`bytecode_analysis`, `service_analysis`, `index_metadata` analysis and the full table diff are gone.

## What should remain on caseflows (to be measured by the parent session)

- no_change / commit_only: worktree snapshot, source/input hashing (index_setup), class-file read
  and hash (~all class bytes once), dependency index (cache read), Git (~4 s), FileInventory
  (tree walk), diff of files/classes/metadata/git tables, validation. Expected well under 15 s.
- class_*: application_scan (7-11 s, cached shards), bean_resolution (7-12 s),
  file_inventory stage (FileInventory + ConfigurationScanner over all class files + refine, 14-18 s),
  git (~4 s, in parallel), plus one referrer byte-scan over all class files and the base reads
  (occurrences, bytecode edges). bytecode_analysis (16-22 s) and most of analysis_setup (6-9 s)
  shrink to the affected classes. Expected roughly 30-45 s instead of ~75 s; peak RSS still holds
  the global facts.

## Known limits and risks

- Correctness rests on the dependency analysis of per-class extractors being complete. Verified
  by the four unit scenarios and the six fixture scenarios only; untested on Kotlin, Spring,
  generated sources, duplicate class names across modules and class moves between modules
  (hashes include the output path, so a move is a change).
- `indexer_version` is the version plus the Maven build time (fixed 2026-11-24; it was `dev` or
  the bare snapshot version, so a Quill code change between two snapshot builds went unseen).
  Without filtered resources it is unique per process and no base matches.
- Dependency jar fingerprint uses size and mtime, not content.
- A source-only edit (no recompilation) seeds classes by `source_file` and conventional path; a
  Kotlin file whose classes are named otherwise is found only through `source_file`.
- Classes with service rows are always recomputed; harmless unless a project has many.
- ConfigurationScanner and FileInventory are still global over all class files and source trees;
  they are the largest remaining stage on big projects and are candidates for the same treatment.
- The class delta reads the base twice more (occurrences, bytecode edges); on caseflows the edges
  of 13.8k classes are hundreds of thousands of rows (still cheaper than the bytecode scan, not
  measured).
- Jdbi's statement parser removed a backslash in a `LIKE ... ESCAPE '\'` query only in the native
  image (the JVM tests passed); the query now uses `substr`. A base read failure is logged at info
  level and falls back to the full path.

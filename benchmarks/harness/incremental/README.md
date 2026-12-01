# Incremental preparation measurements

Tools for comparing ways to make index preparation incremental
(docs/superpowers/specs/2026-11-23-incremental-preparation-design.md, section "Evaluation").

- `compare_index.py A.db B.db`: equal when both indexes hold the same rows, whatever ids they give
  classes, beans and injection points. Exit 0 `equal`, 1 with differing rows, 2 on another schema.
- `scenarios.py --binary QUILL --project CLONE --out RESULTS.json`: runs, on a clone that already
  holds an index, `no_change`, `commit_only`, `class_added`, `class_body`, `class_removed` and
  `module_rebuilt`, each followed by `quill update --timings`, and checks each result against a
  fresh `quill init --index-only` (skip with `--no-verify`). It changes only one module's compiled
  output and a probe class it owns; the clone's own uncommitted work stays as it is.

Make a clone with `cp -cR` (an APFS clone costs no space until files change), run
`quill init --index-only --project CLONE` once, then the scenarios. Never run two measurements on
one machine at once: the 2026-11-23 Apollo run showed how CPU contention distorts timings.

## Baseline

tests/multimodule-maven (8 classes), native 813bfccb: every scenario equal; `class_added` rewrites
123 of ~470 rows and `class_removed` 96, because class ids are renumbered on every run;
`module_rebuilt` (same bytes, new mtimes) is already detected as unchanged.

caseflows clone (637 modules, 13.8k classes, 1.14M rows), native 813bfccb, probe in module `api`;
wall / user CPU / peak RSS of `quill update`, every scenario equal to a fresh index:

| scenario | wall | user | RSS | rows inserted / deleted |
|---|---|---|---|---|
| no_change (`--force`) | 91.5 s | 64.4 s | 3.0 GB | 3 / 2 |
| commit_only | 81.6 s | 61.6 s | 3.3 GB | 8 / 8 |
| class_added | 79.0 s | 61.1 s | 4.1 GB | 642,660 / 642,654 |
| class_body | 94.9 s | 74.2 s | 3.1 GB | 10 / 10 |
| class_removed | 82.9 s | 64.4 s | 3.4 GB | 642,654 / 642,660 |
| module_rebuilt | 3.1 s | 1.8 s | 0.1 GB | up to date |

Every change pays the full analysis (stage totals 58-77 s: bytecode_analysis 16-22 s,
file_inventory 14-18 s, bean_resolution 7-12 s, application_scan 7-11 s, analysis_setup 6-9 s).
Adding or removing one class rewrites 56% of the rows, all through renumbered class ids.
A fresh `init --index-only` of the same tree took 70-98 s.

With stable class, bean and injection-point ids (08d9c300), same clone, every scenario equal:

| scenario | wall | user | RSS | rows inserted / deleted |
|---|---|---|---|---|
| no_change (`--force`) | 84.2 s | 64.3 s | 3.3 GB | 4 / 4 |
| commit_only | 75.3 s | 60.3 s | 3.3 GB | 8 / 8 |
| class_added | 77.8 s | 62.2 s | 3.2 GB | 25,025 / 25,019 |
| class_body | 75.9 s | 61.1 s | 3.4 GB | 10 / 10 |
| class_removed | 75.8 s | 61.9 s | 3.7 GB | 25,019 / 25,025 |
| module_rebuilt | 2.9 s | 1.8 s | 0.1 GB | up to date |

One added class now rewrites 25k rows instead of 642k. The rest is file ids: FileInventory numbers
files 1..N in path order, so a new file shifts every later id and every class's file_id. Time is
unchanged, as expected: the analysis still runs in full; stable ids only make the row delta follow
the change, which the prototypes build on.

With stable file ids as well, same clone, every scenario equal:

| scenario | wall | user | RSS | rows inserted / deleted |
|---|---|---|---|---|
| no_change (`--force`) | 78.5 s | 61.3 s | 3.5 GB | 4 / 4 |
| commit_only | 77.1 s | 62.2 s | 3.4 GB | 8 / 8 |
| class_added | 71.4 s | 57.9 s | 3.5 GB | 19 / 13 |
| class_body | 78.9 s | 63.5 s | 3.6 GB | 10 / 10 |
| class_removed | 80.4 s | 63.1 s | 3.2 GB | 13 / 19 |
| module_rebuilt | 3.2 s | 2.0 s | 0.1 GB | up to date |

The row delta now follows the change (one class: its own rows plus metadata). Time is the full
analysis in every case; that is what prototypes A, B and C compete on.

## Prototypes A, B, C (2026-11-23)

Branches: A `claude/proto-a-class-cache-7dab97` (d74192cb, per-class bytecode fact cache),
B `claude/proto-b-db-state-a6c514` (0c6d7ed7, previous database as state), C
`claude/proto-c-module-reuse-0c7d23` (00671628, reuse by build module); each has its own
`prototype-*.md`. Measured on clones of the Apollo fixture (12 modules, 676 main classes) and the
cryostat fixture (1 module, 460 classes), native binaries, two passes in opposite arm order (another
build was running on the machine, so expect +-1 s noise); every one of the 96 runs equal to a fresh
index. Mean wall seconds of `quill update`:

| scenario | Apollo base | A | B | C | cryostat base | A | B | C |
|---|---|---|---|---|---|---|---|---|
| no_change | 8.0 | 7.5 | **3.5** | 6.5 | 4.4 | 3.8 | **2.4** | 4.8 |
| commit_only | 9.0 | 7.8 | **3.9** | 6.8 | 4.7 | 4.7 | **2.2** | 4.0 |
| class_added | 8.1 | 9.2 | 8.4 | 7.6 | 5.5 | 4.5 | 4.2 | 4.6 |
| class_body | 9.0 | 8.2 | 7.0 | 7.1 | 4.8 | 4.4 | 4.3 | 4.8 |
| class_removed | 8.0 | 7.5 | 6.8 | 7.1 | 4.6 | 4.4 | 4.4 | 4.9 |

Stage totals for class_body on Apollo: base 7.5 s, A 6.8, B 5.6, C 5.8; what remains in every arm
is global: bean_resolution 2.0-2.7 s, application_scan 1.1-1.3, dependency_cache_read ~1.0,
git_analysis 0.8-1.3. Only B skips the analysis when inputs are unchanged (no_change and
commit_only take half the time). On a class change the global stages bound all three: per-class
extraction is small on projects of this size, so A's bytecode cache barely shows here (on caseflows
bytecode_analysis is 16-22 s), and C helps only multi-module projects.

## Bean resolution after B (2026-11-24)

A JFR profile of `init` on Apollo put 35% of bean_resolution in the external bean scan, 21% in
sorting classes by name (the name rendered on every comparison) and 15% in the CLASS_REFERENCE
graph, which mixed Spring and CDI projects and dependency scans throw away. The change: sort keys
computed once, the graph built only when it is kept, and external beans read back from the base
database while the dependency jar fingerprint and the indexer version are unchanged (they depend on
the jars only). Same clones, native binaries, two passes in opposite order, every run equal to a
fresh index. Mean wall seconds (user CPU) of `quill update`:

| scenario | Apollo B | after | cryostat B | after |
|---|---|---|---|---|
| no_change | 3.7 (2.8) | 2.8 (2.8) | 1.8 (2.0) | 1.9 (1.9) |
| class_added | 6.7 (5.9) | **4.2** (4.1) | 4.2 (3.5) | **3.1** (2.7) |
| class_body | 7.1 (5.9) | **5.1** (4.2) | 3.7 (3.6) | **2.5** (2.6) |
| class_removed | 6.2 (5.8) | **4.0** (4.1) | 3.3 (3.5) | **2.2** (2.4) |

On a class change Apollo saves ~2 s and cryostat ~1 s of wall and CPU; no_change was already the
path without analysis.

## Global stages: git and the dependency index (2026-11-24)

Native stage timings (now split into class_snapshot, delta_base_read, stable_ids, delta_inputs,
delta_plan and class_facts) showed git analysis walking the whole history on every update
(Apollo 0.7-0.9 s for 3068 commits) and the unchanged path waiting for the dependency index although
its fingerprint needs only the jar list. Changes:

- git history is rebuilt from the base generation's commit rows when HEAD is the base's HEAD or a
  single-parent chain on top of it and the history fits the 5000-commit window; only the new commits
  are diffed, the class of each file is looked up again, and the result equals a full walk.
- the dependency task publishes the classpath first; an unchanged update takes its fingerprint
  from it and cancels the index read.
- the complete-classpath detail ("loaded from cache" / "indexed") is no longer a delta input, so the
  update after a cold dependency cache no longer falls back to the full path.

Same clones, native binaries, two passes, every one of the 48 runs equal to a fresh index. Mean wall
seconds (git_analysis ms), before / after:

| scenario | Apollo | cryostat |
|---|---|---|
| no_change | 2.9 / **2.4** | 2.2 / **1.8** (249 / 12) |
| commit_only | 3.7 (894) / **2.3** (156) | 2.5 (602) / **1.7** (58) |
| class_body | 4.1 / 4.4 | 2.8 / 3.0 |

Class changes are within noise; their critical path is now the application scan, class facts,
configuration and the database write.

## Class change path (2026-11-24)

Native probes on a class change found work repeated on every update:

- CLI `quill init` / `update` never loaded `.quill/content-hashes.cache` (only server preparations
  did), so verifying the test compile receipts rehashed `src/test` and `target/test-classes` each
  time: 0.13-0.26 s on a class change, 0.4-0.85 s on an unchanged update. The indexer now loads and
  saves the cache itself.
- each class file was hashed three times (snapshot fingerprint, delta class hashes, application
  index shard fingerprints); it is now hashed once, in parallel, at capture.
- framework endpoints were extracted for every class; a delta extracts them for the affected
  classes and keeps the base's for the rest.
- the recorded `dependency_index_detail` of a complete classpath is now "N JARs": "loaded from
  cache" versus "indexed" made an unchanged update after a cold cache differ from a fresh index.

Same clones, native binaries, two passes, all 24 runs of the new build equal to a fresh index.
Mean wall seconds, before / after:

| scenario | Apollo | cryostat |
|---|---|---|
| no_change | 2.5 / **2.2** | 1.9 / **1.4** |
| class_added | 3.8 / 3.7 | 2.4 / 2.2 |
| class_body | 3.8 / **3.5** | 2.4 / 2.2 |
| class_removed | 4.3 / **3.3** | 2.2 / 3.2 (one slow run) |

Stage timings on an Apollo class change: class_snapshot 120 -> 32 ms, delta_base_read 300 -> 26 ms,
class_facts 360 -> 30 ms. What remains on the critical path: the application scan (0.8-0.9 s, the
jandex shard cache load), file inventory with configuration (~0.8 s on Apollo), delta inputs
(~0.2 s) and the database write and validation (~0.5 s).

## Application scan (2026-11-24)

The source-to-class mapping read every JVM source in full on each run to find its package, and
the application Jandex cache serialized all eight shards again whenever one changed. The package
of each source is now kept in the content-hash cache by file identity (a `packages` section of
`.quill/content-hashes.cache`), unchanged shards are written back as the bytes read, shards load in
parallel, and shard keys are rendered once per class. Same clones, native binaries, two passes, all
48 runs equal to a fresh index. Mean wall seconds (application_scan ms), before / after; the machine
was noisy, so single cells move by +-0.4 s:

| scenario | Apollo | cryostat |
|---|---|---|
| class_added | 4.0 (1344) / **3.4** (900) | 2.4 (860) / 2.4 (620) |
| class_body | 3.9 (1123) / **3.3** (914) | 2.5 (1041) / **2.2** (568) |
| class_removed | 3.2 (908) / 3.6 (806) | 2.5 (669) / **2.2** (244) |

The dependency index read (about 1 s of parallel deserialization) runs beside the scan and competes
with it for cores.

## Configuration and context refinement (2026-11-24)

Native probes put 0.30-0.35 s of an Apollo class change in the programmatic configuration scan
(up to four passes over every class's bytecode, so wrappers found on one pass reach the callers on
the next) and ~0.15 s in the per-module refinement of injection points (every point and context
scanned every bean for a type match). Now a later pass rescans only the classes whose calls reach
the class, or a subclass, of a wrapper found since their previous scan; every other class would
scan the same, so the result is the full pass's. The refinement looks candidates up in a
type-to-beans index built once, in bean order. Same clones, two passes, all 48 runs equal to a
fresh index. macOS mediaanalysisd held a core throughout, so wall times are inflated; the stage
itself, file_inventory (inventory, configuration and refinement), on a class change, before /
after:

| scenario | Apollo | cryostat |
|---|---|---|
| class_added | 630 / **352** ms | 113 / 116 ms |
| class_body | 648 / **418** ms | 118 / 118 ms |
| class_removed | 582 / **328** ms | 118 / 120 ms |

## Dependency index on demand (2026-11-24)

Measurement note: the clones' compile receipts named the fixture directories, so test-output
staleness checks never matched and rehashed fixture trees the content-hash cache does not keep
(files outside the project). The receipts in the scratch clones now name the clones; on them the
check costs ~90 ms on Apollo and ~15 ms on cryostat, and earlier rows overstate it.

The dependency task resolves the classpath at once but reads the jars only when the run asks for
them: right after the class and input hashes differ from the base (so the read still overlaps the
application scan), never on an update with unchanged inputs, where the read only took cores from
the checks before it was cancelled. Two passes, all 48 runs equal to a fresh index. Mean wall
seconds / user CPU seconds, before / after:

| scenario | Apollo | cryostat |
|---|---|---|
| no_change | 1.8 / 2.0 -> **1.2 / 0.6** | 1.1 / 1.5 -> **0.6 / 0.3** |
| commit_only | 1.6 / 1.9 -> **1.2 / 0.6** | 1.1 / 1.5 -> **0.6 / 0.3** |
| class_body | 2.4 / 2.5 -> 2.5 / 2.6 | 1.8 / 2.1 -> 1.8 / 2.0 |

## Stale test outputs are recorded, not compared (2026-11-24)

`stale_test_output_modules` was a delta input. A main-class change makes a module's test compile
receipt stale (the tests were compiled against the previous main classes), so the first class
change after a test compile, and the change that restored the receipt, took the full path; on
Apollo class_added and class_removed ran 1.2 s slower than class_body. Only test impact and doctor
read the value, no index row depends on it, so every generation now records it without comparing
it. Two passes, all 48 runs equal to a fresh index (load average up to 9). Apollo class_removed
4.0 -> **2.9** s; the other scenarios are within noise.

## caseflows after B and the 2026-11-24 work (2026-11-26)

Fresh clone of caseflows (637 modules, 13.9k classes, 503 MB index), native ddfaf172, one pass,
load average 4-6 from other work; every scenario equal to a fresh index. Wall / user CPU / peak
RSS of `quill update`, against the stable-file-id row of the baseline above:

| scenario | before | after | user | RSS | rows ins/del |
|---|---|---|---|---|---|
| no_change (`--force`) | 78.5 s | **15.8-17.2 s** | 8.9 s | 0.5 GB | 3 / 3 |
| commit_only | 77.1 s | **15.8 s** | 8.8 s | 0.5 GB | 8 / 8 |
| class_added | 71.4 s | **29.6 s** | 23.3 s | 1.6 GB | 54 / 48 |
| class_body | 78.9 s | **29.5 s** | 23.1 s | 1.6 GB | 44 / 44 |
| class_removed | 80.4 s | **28.3 s** | 21.9 s | 1.6 GB | 48 / 54 |
| module_rebuilt | 3.2 s | 6.0 s | 2.5 s | 0.1 GB | up to date |

The first pass of the day gave 18-35 s: the clone's 1,505 compile receipts named the original
checkout, so every run hashed that checkout's sources and outputs, which the content-hash cache
keeps only for files under the project, and `stale_test_output_modules` alone took 3.5 s per run
(0.7 s with the receipts naming the clone). `scenarios.py` now rewrites such receipts to name the
clone before the first scenario.

The one-class target (under 30 s) is met; no change and commit only (targets 15 s and 10 s) are
not. Of a no_change run, 10.1 s are stages before metadata (file_inventory 3.9 s, index_setup
1.8 s, worktree_snapshot 1.0 s, class_snapshot 0.7 s, dependency_classpath 0.7 s); after them,
index_metadata about 1.4 s and the publication checks about 2.5 s (worktree 0.5 s, compiled
state 0.7 s, JVM source hashes 0.9 s, quick_check 0.4 s), which repeat the run's input reads to
catch a build that ran during the preparation. On a class change file_inventory (8.6-8.9 s),
application_scan (4.2-6.3 s) and the dependency cache read (3.5-5.7 s) lead.

## FileInventory lookups (2026-11-26)

FileInventory matched each class without a recorded source against all 12.6k project paths and
found a path's module by testing all 637 module directories, even when the bytecode had already
given it; natively that was 3.7 of the 4.0 s of file_inventory on an unchanged update (the JVM
spent 1.3 s). Now sources are looked up by file name and modules by walking up the path. Same
clone, native e0a5d7a3, load average about 6, every scenario equal to a fresh index (and the
first index of the new binary equal to the old binary's):

| scenario | wall before / after | file_inventory before / after |
|---|---|---|
| no_change | 15.8-17.2 / 16.1 s | 3.9 / **0.6** s |
| commit_only | 15.8 / **14.3** s | 3.9 / **0.6** s |
| class_added | 29.6 / **26.0** s | 8.6 / **4.5** s |
| class_body | 29.5 / **27.8** s | 8.7 / **5.4** s |
| class_removed | 28.3 / **24.9** s | 8.9 / **3.4** s |

On no_change the recorded stages now sum to 8.1 s of a 16 s wall: the rest is index_metadata,
the database write, the publication checks and the end of the process, which stage_timings_ms
(taken when the metadata is written) does not show. On a class change application_scan
(4.1-5.1 s), the dependency cache read (3.5-4.0 s) and the rest of file_inventory
(ConfigurationScanner and context refinement) lead.

## After the recorded stages (2026-11-26)

stage_timings_ms is written with the metadata, so it misses what follows. Timestamps through a
native no_change run on the caseflows clone (13.3 s wall, before this change):
command start to the index lock 0.6 s, stages 4.7 s, Generation (state fingerprint) 0.6 s, run
metadata 0.6 s, stale test outputs and the rest of the metadata 0.8 s, database write 1.5 s,
quick_check 0.5 s, the repeated input reads before publication 2.9 s, refs, content-hash save and
exit under 0.2 s together. The quick_check and the three input reads (worktree, compiled state,
JVM sources) now run side by side (4968fde0): publication_validation 3.0-3.4 s -> **1.4 s**;
`--timings` total 9.3-9.8 s over three runs (wall 10.5-15 s under a load average of about 6).
What remains after the stages is about 2 s of metadata and 1.5 s of database write.

## Metadata and database write (2026-11-26)

Same clone, native, `--timings` total of an unchanged update (second run of each binary, load
average 4-19, so read the trend rather than single numbers):

| change | what moved | total |
|---|---|---|
| 4968fde0 publication checks side by side | publication_validation 3.0-3.4 -> 1.4 s | 9.3-9.8 s |
| ba6c9c1c foreign keys checked only where a delta can break them | transaction overhead 0.93 -> 0.22 s | 7.7-8.4 s |
| stale test outputs read beside the run | index_metadata 1.55-1.7 -> 0.8-0.9 s | 7.3-7.8 s |

Every index equal to the previous binary's; the scenario set with ba6c9c1c (no change 13.1 s,
commit only 12.6 s, one class 23.5-24.8 s wall) all equal to a fresh index. Wrapping the CLI
update in one ContentHashes preparation, as the server does, measured no difference and was not
kept.

## Class change path (2026-11-26)

Native, one class changed on the caseflows clone, load average 8-19 (wall 23-28 s, stages
17-19 s). application_scan (3.9-4.9 s) runs beside the dependency index read (3.4-4.4 s, a 36 MB
Jandex index deserialized on every run, server preparations included), so neither shortens the run
alone. Inside application_scan: shard keys and fingerprints 0.85-1.0 s and class headers
0.7-1.1 s now take 0.1 s and 0.05 s (f3a485dd; cache shards of the previous binary still reused);
left are the changed shard's rebuild (~1 s for 1.7k classes), the cache rewrite (~0.5 s), the walk
of 2,429 source roots for package mappings (1.0-1.2 s) and class extraction (0.6-1.2 s).
file_inventory (3.5-4.6 s): ProgrammaticConfigurationScanner 1.7-1.8 s (a wrapper fixed point over
all class files; order-dependent within a pass, so not parallelised), FileInventory 0.5-1.0 s,
the generation's state fingerprint 0.6 s, context refinement 0.5-1.2 s.

## Build file changes (2026-11-27)

On caseflows a commit that added a module and listed it in the BOM cost 120 s, 69 s of it the
dependency classpath: any build file change resolved all 637 module classpaths again. That step is
`help:effective-pom` (27 s for 823 projects, 374 MB of XML), reading it, then
`dependency:build-classpath` over a synthetic reactor. Each module's classpath now keeps the
SHA-256 of its synthetic POM (external dependencies, managed versions, repositories) in
`target/quill-classpath.key`, and only modules whose key changed are resolved again; versions the
BOM manages for the reactor's own artifacts are left out of the synthetic POMs. Kotlin settings,
which build the whole effective POM in memory (about 1.5 GB of heap on caseflows), are read only
when a project builds with the Kotlin plugin.

Native, caseflows clone, dependency_classpath per update:

| change | before | after | modules resolved |
|---|---|---|---|
| comment in the BOM | 51.0 s | 31.8-34.0 s | 0 |
| BOM manages a reactor artifact | - | 32.5 s | 0 |
| one module gains an external dependency | - | 34.0 s | 1 |

What is left is the effective POM itself.

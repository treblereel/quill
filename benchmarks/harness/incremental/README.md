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

# TODO

- [x] Поддержка Git submodules в Quill: независимые индексы и границы репозиториев.
  - Обнаружение gitlinks через локальный Git, включая вложенные и неинициализированные submodules; глубина обхода ограничена 8, превышение помечается явно.
  - Отдельные ревизии и индексы; классы child не попадают в индекс parent. Dirty JVM-файлы child инвалидируют структурный контекст parent.
  - JVM и native: `init`, incremental `update`, workspace init/refresh и Git status проверены локальной составной фикстурой.
  - Quill не делает fetch/clone/checkout/update submodule: пользователь сначала инициализирует и собирает child.

- [ ] После завершения интеграции измерить эффективность всего набора на независимых эталонах; платные прогоны ожидают отдельной команды пользователя.
- [ ] Проверить доставку hook-контекста установленными CLI в сырых модельных запросах; сейчас проверены локальные stdin/stdout, конфигурация и жизненный цикл cache.

## Shared daemon (2026-11-22)

Design and plan: docs/superpowers/specs|plans/2026-11-22-shared-daemon* (written for a separate
daemon process; changed the same day at the user's request). The first `quill --mcp` of a root and
build is the master, in its own process: it listens on loopback TCP and announces the port in
`<root>/.quill/daemon-<key>.json`; later ones are thin clients. No separate process, no setsid.
A lost master is replaced by a remaining session.

Measured on casehub (33 projects, native 6a78b767): four `--workspace` sessions run one daemon;
each proxy holds 25 MB and 0.0% CPU (before: four servers of 200-300 MB each, 115-160% CPU each).
Measured again with the in-process master (native bf8d756f, v36 indexes ready): four sessions are
four processes, the master at 52 MB and 3.4% CPU, each client at 25 MB and 0.0%; the master kept
serving after its own session left and all exited once the last session closed.

- [x] The daemon measured 2.7 GB and 262% CPU in its first minute on casehub. Cause found
  2026-11-22: not a loop. After the schema bump to v36 the one leader re-indexed all 33 projects;
  a standalone server took 4.5 minutes (33 projects at v36, 7 without compiled classes left) and
  then idled at 4% CPU and 45 MB. The "Input preparation interrupted" lines were the server's own
  shutdown in the earlier capture, misread as a loop.
- [x] Every workspace project's first preparation failed with a NullPointerException
  (`ProjectPreparation.projects` is published after the first discovery pass) and ran again a
  second later. Fixed: preparations read the snapshot being reconciled.
  WorkspaceFirstPreparationTest.
- [x] Each project preparation in a workspace calls WorkspaceCoordinateCatalog.discover, which
  walks the workspace and its submodules before its cache check: 70-200 ms warm on casehub, per
  preparation. Fixed: a preparation passes the scope's last discovery instead of walking again.
- [ ] After a schema bump every index of a workspace is rebuilt at once, on up to all cores
  (2.7 GB peak on casehub). Consider bounding concurrency or rebuilding on first use.
  Checked 2026-11-24, no code change: ProjectPreparation already runs at most 2 preparations at a
  time (`slots`), and one fresh index now takes 9.8 s, 1.4 cores and 637 MB peak RSS on Apollo
  (11.8 s, 539 MB on cryostat; native, 10 cores). One slot would halve the peak but about double
  the rebuild; rebuilding on first use moves ~10 s onto the first query. Re-measure on casehub
  after the next schema or indexer-version bump before choosing; since the indexer version names
  the build, every new Quill build now triggers this rebuild.
- [x] An index waited up to 3 hours (RunningBuilds.MAX_AGE) for a live marked build, and agents
  were told to wait for it. The extension now touches its marker at every module and mojo start
  (`progress=mtime`); a live build with no step for 15 minutes stops holding preparation and its
  marker stays. Markers of older extensions keep the 3-hour limit. Needs extension 0.1.6.
- [x] McpStdioIT.nativeMcpReadsSurviveRepeatedConcurrentIndexPublications failed once in three
  full-class runs on 2026-11-23 (WORKTREE_CHANGED, "compiled outputs or ignored sources may have
  changed") and passed twice alone and twice in the class. Not root-caused; check whether a
  master of the previous test, still within its idle period, touches `.quill` during the next.
  Cause found 2026-11-24 in the failing run's log: "Publication input checks: worktree=true,
  compiled state=false". The compiled-state fingerprint took the size and mtime of
  `target/quill-classpath.txt` and `quill-test-classpath.txt`, which Quill processes regenerate
  with the same content, so a rewrite by another process (here likely the running server or a
  lingering master) during the forced update discarded its staged index. The classpath files now
  count by content; the jars they list keep size and mtime. Which process rewrote the file was not
  captured.
- [ ] `--telemetry` is still one per process: daemon sessions share a telemetry session id.
- [ ] Windows stays standalone until detaching the daemon and the file modes are tested there.

## Spring lag (Apollo against Cryostat, Claude 20261123; analysed 2026-11-23)

Apollo with Quill uses 0.57 of the baseline input against Cryostat's 0.46; 51 of 132 Apollo
sessions answer from the packet alone (Cryostat 90), and 66 of 132 Apollo packets hit the 7,500-byte
limit (Cryostat 15). Spring resolves its bean graph at run time and often by name (bean names,
@Qualifier strings, SpEL @bean), so its facts are conditional and longer; Apollo also has 11 modules
and 37 simple names shared by several classes (Cryostat: 1 and 2).

- [x] Prompt parsing: Class#name without parentheses was read as an injected field only.
  15defc64 resolves it to the constructor parameter that sets the field (AQ-015) or to the method
  (AQ-028); 249e50a2 adds Spring event listeners (event_deliveries) to the method packet, as CDI
  Event#fire observers already were. A/B springfix-claude-20261123 ($0.46): AQ-028 376k -> 166k
  input per 3 sessions (baseline 286k), AQ-015 159k -> 44k (baseline 220k), strict 3/3 each.
- [x] A halved navigational list (calls 71 -> 14 on AQ-028) marks the whole packet partial and
  agents re-query (3.6 Quill calls per truncated Apollo session against 0.7); calls are mostly
  DTO accessors. a45ba84e lists at most 15 calls, counts data accessors and points to
  get_call_hierarchy (calls_more); 3d5cd783 drops name_in_source and declaring_class_tests before
  marking a packet partial.
- Full Apollo A/B full-claude-20261123b (native 3d5cd783, $23.03): input 13.41M against 14.02M
  (-4%), 0.54 of the baseline (was 0.57); cases costlier than the baseline 12 -> 8; AQ-028 376k ->
  71k, AQ-031 258k -> 92k, AQ-015 158k -> 32k; packets partial in 41 of 131 sessions. Strict
  127/131 (was 132/132): AQ-009 and AQ-029 got the same packets as before (model variance),
  AQ-018 is chronic (baseline 2/3), AQ-035's packet holds the missed key.
- [ ] AQ-043 rose 212k -> 462k and AQ-013 90k -> 195k per 3 sessions; check whether variance.
- [ ] AQ-014 r1 never started (rc=1 after 620 s): mcp_tap held the client's tools/list answer for
  its readiness probe, the probe's get_overview hit the 30 s tool timeout (retryable) and the tap
  asserted instead of retrying. Fix the tap: a retryable timeout means wait and probe again.
  The probe was slow because the caseflows master (real use) ran at 100% CPU: 52 CPU-minutes from
  15:08 to 17:50 on 2026-11-23, publishing a new 536 MB generation after each commit and build of
  that 637-module project (13.8k classes), then idle. Not a loop; measure what one preparation
  costs there before deciding anything.
- [ ] Bean-name facts: candidates' bean names and why a @Qualifier matches (AQ-012), string
  references to a bean name for a rename (AQ-042), the component scan that admits a class
  (AQ-003), find_cycles for cycle questions (AQ-030: 30 list_injection_points calls).
- [ ] Spring facts as a conclusion under the prompt's profiles instead of every conditional
  candidate.

## Claude runs 2026-11-23 (native bf8d756f / 3610239b, parameter_names, 3 repeats)

Chain: benchmarks/results/chain-claude-20261123.{sh,log}; about $85 for four runs.

| Suite | Run | Strict | Input | Output | Cost | Quill calls |
|---|---|---|---|---|---|---|
| Cryostat | full-claude-20261123 | 101/105 | 5,759,924 | 159,328 | 12.05 | 146 |
| Cryostat | base-claude-20261123 | 77/104 | 12,385,744 | 246,957 | 19.87 | 0 |
| Cryostat | full-claude-20261122b | 99/105 | 5,882,330 | 165,314 | 12.14 | 139 |
| Cryostat | base-claude-20261122b | 84/105 | 13,488,356 | 262,886 | 21.67 | 0 |
| Apollo | full-claude-20261123 | 132/132 | 14,021,361 | 250,017 | 23.31 | 297 |
| Apollo | base-claude-20261123 | 120/132 | 24,767,346 | 316,699 | 29.84 | 0 |
| Apollo | full-claude-20261122 | 132/132 | 14,038,905 | 253,209 | 22.97 | 314 |
| Apollo | base-claude-20261122 | 118/132 | 26,309,432 | 326,071 | 31.65 | 0 |

- With against without Quill: input -53% and cost -39% on Cryostat, input -43% and cost -22% on
  Apollo; strict 101 vs 77 and 132 vs 120.
- Against 20261122 the Quill arm is within noise (Cryostat input -2%, +2 strict; Apollo input
  flat, cost +1.5%, calls -5%). parameter_names neither helped nor hurt measurably.
- The Cryostat base arm fell from 84 to 77 strict with no Quill code involved: model variance.
  Pooled over both runs: about 95% strict with Quill, about 77% without.
- cq-012-claude-without_quill-r3 was excluded: the model's `rm -rf` of its own temp directory was
  denied by the run policy (no retry); its answer was correct.
- [x] CQ-025 fails with Quill in both runs (r2, r3 now; r1, r2 before). Cause: thread_bound_state
  listed every static ThreadLocal of the application; all 6 Quill answers discussed
  SecurityContextHolder (never read on the path) and 4 of 6 dropped the captured permissionName,
  while all 6 baseline answers named both captured values. c382cb84 lists only holders the walked
  lambdas read or call into (an object handed to an executor keeps all; the Apollo AQ-025 packet is
  byte-identical). A/B cq025-claude-20261123 (6 Quill sessions, $0.78) against the 6 earlier Quill
  sessions: SecurityContextHolder 0/6 vs 6/6, input 45.8k vs 88.8k per session (-48%), output
  1,970 vs 2,660 (-26%), cost $0.130 vs $0.187 (-30%), Quill calls 2.2 vs 4.0; strict 3/6 vs 2/6
  (noise). Answers still omit permissionName half the time; not chased further.
- Quill-arm misses this run: CQ-005 r1, CQ-025 r2/r3, CQ-027 r3.
- CQ-005 and CQ-027 checked 2026-11-23, no Quill change: CQ-005 is 5/6 with Quill and 0/6
  without (baseline never names the client proxy or _Bean); the one miss lists real limits (stale
  build, extension vetoes) in words the LIMIT pattern lacks. CQ-027 is 4/6 with Quill and 5/6
  without; the packet names readValue in all six Quill sessions, the two misses answered from the
  packet alone and listed only the calls that can change propagation.

## Real-use findings from the --debug captures (caseflows, casehub workspace; 2026-11-21)

Source: `caseflows/.quill/debug` (project server, 27 sessions) and `casehub/.quill/debug`
(workspace server over 33 projects, 47 sessions), Claude Code 2.1.319-2.1.330. Tools were called in
one session of each; every other session only did the handshake and tools/list.

### Low use since 2026-11-22 (checked 2026-11-23)

- caseflows: 0 Quill calls in 16 sessions against 465 shell searches of the sources (about 40% for
  identifiers Quill answers: implementations, usages); packets in 24% of prompts. casehub: no
  prefetch hook at all, at the root or in its repositories. d962e6f3 installs the project hook in
  each workspace repository and `prefetch --workspace` at the root (2.2 s over 41 repositories on
  casehub); c1dff45f skips a repository refresh cannot write safely. Installed in casehub
  2026-11-23 (39 repositories; quarkus-langchain4j skipped, its CLAUDE.md is a link).
- [ ] Read `casehub/.quill/debug/prefetch.jsonl` and the repositories' after a day of use.
- [x] caseflows CLAUDE.md still carries instructions v5: the server never refreshes the managed
  block; consider refreshing it on start, or run `quill client refresh` there. Done by hand
  2026-11-23 after removing a stale `.quill-workspace` (one repository, itself) that made refresh
  demand --workspace. Refreshing on start: done 2026-11-24, a server start rewrites a managed
  block an older Quill wrote (by its `quill:instructions:vN`) in each project and the workspace
  root; missing files, unversioned blocks and newer versions stay as they are.
- [x] `client refresh` rebuilt the `.mcp.json` entry and dropped the user's --debug (caseflows and
  the casehub root, restored by hand). McpJsonInstaller now keeps --debug, --debug-directory,
  --telemetry and --standalone.
- [x] CodexConfigInstaller writes fixed args too and would drop the same flags from
  `.codex/config.toml`. Fixed: a workspace rewrite and a launcher repair keep them.

### Workspace answers lose the result

- [x] The response budget must cut diagnostics before data. A workspace `search_classes` for
  `*StepKeywords*` came back at the 64 KB cap (248 KB before), and `_response_budget.omitted_items`
  shows the matches themselves were dropped (`projects[].data.classes: 4`) while notices stayed. Rule:
  results first, then counts, then notices; never omit a match while any notice remains. Test: a
  workspace fixture whose notices alone exceed the budget still returns every match.
  Done: ResponseBudget trims arrays named as diagnostics (uninitialized, project_warnings,
  unavailable_projects, limitations, warnings, notices, notes, skipped, *_rules) before any other;
  ResponseBudgetTest.diagnosticsAreTrimmedBeforeAnyResult.
- [x] Collapse projects without matches: 32 of 33 project entries were empty (`classes: []`, ~890
  chars each). Report `projects_without_matches: N` with up to 5 names; full entries only for
  projects with results or errors.
  Done: QuillTools.appendProjectResults collapses answers with `total: 0` into
  `projects_without_matches` {count, examples (5), has_more}; with no result anywhere one empty
  answer stays whole. ProjectFanOutTest.
- [x] Collapse `uninitialized` notices by reason: 314 lines (1324 more omitted) of "Worktree ...:
  linked checkout of ...; skipped". Give a count per reason, the repositories affected and up to 3
  examples; the full list belongs in get_overview/doctor, not in every query. Linked worktrees grow
  with agent use, so this noise grows on its own.
  Done: past 5 notices, fan-out answers carry `uninitialized_summary` (reason, count, up to 10
  repositories, 3 examples) and point to `quill workspace status` for the full list.
- [x] Apply the same three rules to every tool that fans out over workspace projects
  (find_workspace_usages, get_workspace_dependencies, resolve_workspace_entity, ...), with one shared
  composer rather than per-tool fixes.
  Done: WorkspaceNotices is the shared composer. Workspace tools (WorkspaceResponses.appendDiagnostics)
  used to keep the first 10 diagnostics, which skipped worktrees filled; now known bulk reasons go to
  `diagnostics_summary` and any other notice (a real failure) stays listed. Fan-out answers list
  unclassified `uninitialized` notices the same way. Workspace consumer lists already held only
  repositories with usages, so the empty-answer rule needed no change there.

### Protocol and lifecycle

- [x] Answer `server/discover` (MCP draft 2026-07-28). Every session opens with it, gets -32601 and
  falls back to initialize: an error per session in the capture and an extra round trip.
  Checked 2026-11-21, not done: -32601 is the answer the draft expects from a legacy (2025-11-25 or
  earlier) server; the client then falls back to initialize. The round trip costs 1-2 ms. A real
  answer must list `supportedVersions`, and listing 2026-07-28 obliges Quill to serve stateless
  requests with per-request `_meta` (no initialize); listing only legacy versions is a case the draft
  leaves undefined. mcp-core 2.0.1 knows versions up to 2025-11-25 and has no discover. Revisit when
  the SDK supports 2026-07-28; until then, analysis scripts should treat the probe error as expected.
  Done 2026-11-21 after mcp-core 2.2.0: the stdio server speaks both eras. StdioProtocolRouter sends
  requests whose `_meta` names a protocol version to the SDK's modern McpServer (server/discover,
  tools/list, tools/call; ModernMcpServer adapts the same tool handlers), the rest to the legacy
  server; both write whole lines to stdout. Codex and other 2025-11-25 clients are unchanged.
  Not done: tools/list and discover are sent with ttlMs 0; the catalog is fixed per process, so a
  longer TTL could spare clients the re-list. Watch the first real Claude Code sessions in the
  `--debug` capture before relying on it.
- [x] Measure what a workspace server costs per launch: time to ready, memory, and index loading for
  33 projects. Claude Code launched it 47 times in a day, often 3-4 within seconds (parallel sessions
  or subagents), for 2 tool calls in total. If the cost is real, load project indexes on first use.
  Measured 2026-11-21 (native from 90e91956, stdio probe: initialize, tools/list, search_classes x2):
  - Launch is cheap: initialize answers in 0.1-0.4 s, tools/list right after; 90 MB at that point.
  - A workspace server (casehub, 33 projects) grows to 250 MB within 3 s idle, peaks at 1.1 GB on
    the first fan-out and settles near 650 MB.
  - The first call is the cost: with another server already leading the project, the new one is a
    follower and its first query waited on preparation until the 30 s request timeout (casehub
    workspace, and caseflows as a single project; caseflows builds were running at the time). A
    leader with no build running answered the first call in 2.6 s (joker), repeats in 0.1 s.
  - Each first call after a refresh_pending result runs the tool twice (two traces per rpc_id).
  Lazy index loading would not fix this: the wait is preparation, not loading. Follow-ups below.
- [x] Idle servers burn CPU. Eleven dev servers were running at once (old sessions never exit): the
  caseflows leader at 65-98% CPU for 3 h (2.7 GB, 5.7 GB peak) while builds ran, and six casehub
  workspace servers at 20-40% CPU each with no tool calls (about 650 MB each). Profile an idle
  workspace server (the native image has no symbols; use a JVM run) and find the polling cost per
  project; a follower polls controls every 100 ms per project.
  Done 2026-11-21 for workspace servers: native idle CPU on casehub (41 repositories) went from 30%
  to 10%; a single-project server idles at 0%. Thread dumps and two JVM variants (JFR crashes the
  GraalVM 25.0.1 JVM on macOS) split the cost: the workspace was rediscovered every second (about
  58 ms of CPU each, half the total), now backing off to 15 s while unchanged and back to 1 s after a
  change; a follower polled controls every 100 ms per project, now every second like a leader,
  since requests check controls and the leader's worktree announcement themselves. Not done: the
  remaining 10% (per-tick work across 41 projects at 10 Hz); a repository cloned into the workspace
  can take up to 15 s to appear.
  Follow-up 2026-11-21: the "remaining 10%" was measured 45 s after start, while the first
  preparations of 33 repositories were still running. Measured after a 3-minute settle it was 7.4%,
  with bursts: eight repositories without a build file (casehub-all, docs, garden, ...) were
  prepared again every 30 s forever. They now wait for a build file instead (the controls stat the
  project's own pom.xml/build.gradle[.kts]/settings.gradle[.kts]). Native, settled: 2.0%.
- [~] A follower's first query should not wait for the leader: serve the last published generation
  at once and mark it stale, or answer refresh_pending within a second, instead of hitting the 30 s
  request timeout.
  Traced 2026-11-21 (native, caseflows): the first search_classes waited 26 s for the server's own
  first preparation; leader or follower makes no difference, the published generation is on disk
  all along. Virtual-thread dumps of that preparation (JVM, about 16 s): about 45% in
  JavaCompilerSettings.treeHash, which SHA-256s every byte of every source root and compiled
  output of each module on every preparation; the rest in SourceFileHashes, the worktree walk and
  compiled-output stats. caseflows' index is stale, so every new server pays this to learn what
  changed. Options: (a) cache file content hashes by stat (size, mtime, inode) in .quill, shared
  by all servers, as git's index does, which speeds every preparation; (b) answer from the
  published generation marked unverified until the first preparation ends; (c) answer
  refresh_pending within a second (agents tend not to retry, see wait_for_refresh).
  Done (a): treeHash goes through the content cache (its own store; the sources store grew from
  4,096 to 65,536 entries), and the cache is saved to `.quill/content-hashes.cache` after a
  preparation that learnt new hashes, at most every 30 s, and loaded by the next process. An entry is
  reused only while inode, device, size, mtime and ctime (ns) match. caseflows: 36,582 entries,
  11 MB. Warm preparation no longer spends its time in treeHash (4 of 23 samples, was 12 of 28).
  Native first query on caseflows under load average 7-13: without the file 18.9 s and one 30 s
  timeout; with it 11.0, 11.7 and 20.6 s. Still open: the rest of the first preparation (worktree
  walk, resolveHead, source hashes) and (b) for projects whose first preparation stays long.
  Stage timing of a warm first preparation on caseflows (JVM, load 5): State setup 0.5-1.2 s, slot
  plus index resolution 3.8-7.9 s, type graph 0.1 s, worktree walk 0.8-1.8 s, source hashes 1.0 s,
  build inputs 2.8-3.0 s, verification plan 0.3 s. Index resolution ran PRAGMA quick_check over the
  593 MB published index in every new process; a `<db>.validated` sidecar (inode, size, mtime,
  ctime ns, index id) now carries a passed check to the next process, never for a staged database;
  resolution 2.7-5.2 s after. Next candidate: the same compiler-settings trees are walked twice
  per preparation (index resolution via buildRequiredIssue, then build inputs via
  BuildStatusInspector), each walk a stat per file even with hashes cached.
  Done: a preparation runs inside ContentHashes.withinPreparation, so each tree is walked once per
  preparation (build inputs 2.8-3.0 s -> 2.3-2.4 s), and compiled-class hashes (ClassFileSnapshot)
  are saved with the others. Native first query on caseflows, load 7-31: 14.7 s (run that filled
  the class hashes), then 12.6, 9.9 and 9.6 s; 26 s and timeouts in the morning.
- [x] Orphaned `.db.<uuid>.tmp` files and journals from interrupted refreshes are never removed:
  3.9 GB in caseflows/.quill, dating from October. Clean them up at startup when no other server
  holds the leader lock.

### change_session in use

  Done: indexing stages its database only under `.quill/index.lock`, so the start of every indexing
  run (lock held) removes `.<index>.db.<uuid>.tmp` files and their -journal/-wal/-shm siblings and
  logs the space freed. caseflows is cleaned on its next index refresh by a server on this build.
- [x] change_session took 3.9 s and 5.1 s per call. Profile it and set a target for repeat calls.
  Profiled 2026-11-21. On joker it takes 50-90 ms; on caseflows 3.2-3.5 s per call in the native
  image (1.5 s on the JVM), repeats included. A wall-clock profile (thread dumps every 100 ms) put
  20 of 27 samples in WorktreeSnapshotCache.refresh -> WorktreeInspector.inspect, the JGit status
  walk, and 7 in the change_session queries. ProjectQueryExecutor.executeProject calls refresh(),
  which bypasses the 500 ms cache, before every query on every project (added in 53bffa9f so
  answers see uncommitted edits), after preparation may already have walked for the same request.
  One JGit walk of caseflows (9.5k files) costs 1.5-3 s; `git status -uall` takes 0.3 s.
  Target: a repeat change_session on caseflows under 0.5 s in the native image when nothing changed.
  Options: reuse the snapshot preparation took for this request instead of walking again; and/or
  take worktree status from `git status --porcelain -z` when git is on PATH.
  Done (snapshot reuse only): queries take the worktree snapshot through the cache instead of a
  forced walk. A leader whose watcher is up pins the snapshot its preparation took and unpins on
  every reported change; it announces each change in `.quill/leader-vN.worktree` once per tick,
  and a follower that finds a live, trusted announcement pins too and re-walks in the background
  when it moves. A leader of an older build writes no announcement, so its followers keep walking
  (once per 500 ms cache lifetime, no longer twice per request). Measured on caseflows as such a
  follower, native: repeat change_session 0.32-0.36 s and 1.3-1.5 s (was 3.2-3.5 s); the leader
  path is covered by ProjectPreparationTest but not yet timed on caseflows. Not done: the
  `git status` CLI for the walk itself.
- [x] After `wait_for_refresh` (INDEX_REFRESH_PENDING, stale module) the agent never called again.
  Give the directive what an agent can act on: an expected wait (`retry_after_ms`), or wait briefly
  server-side for the refresh before answering.
  Done (directive only): the capture shows the refresh was waiting for a running Maven build
  (project_warnings reason build_running, compacted to same_as). RefreshWait fills the
  wait_for_refresh action with waiting_for, stage, elapsed_ms and retry_after_ms (10 s for a running
  build, with its pid and age and "do not start another build"; the issue's own retry otherwise;
  5 s with no readiness issue). Single-project answers only; workspace fan-out answers do not get it
  yet. No server-side wait: a build can outlast the request timeout.

### Capture coverage

- [x] Record session end and duration in the capture (shutdown, exit, or EOF), and why a session
  ended with no request at all (7 empty session files across both projects).
  Done: each capture now opens with session_start (pid, parent process, version, mode, tools) and
  closes with one session_end: reason stdin_eof, shutdown_signal or failed, duration_ms, request
  and response counts and the requests left unanswered. The native image now installs exit
  handlers so SIGTERM/SIGINT run the shutdown hook; checked on the binary for EOF, SIGTERM and an
  empty session. A server killed with SIGKILL still leaves no end line.
- [x] Record prefetch hook deliveries in the same capture (status, packet size, facts), so real-use
  analysis can tell whether agents got packets; today `.quill/prefetch` keeps only
  `{"_index_id":""}`.
  Done: with the project's debug capture on (`.quill/debug/sessions` exists, or QUILL_DEBUG), each
  hook run appends to `.quill/debug/prefetch.jsonl`: event, client session id, outcome (delivered,
  nothing_new, session_reset, no_index, busy, outside_project, error, ...), status, index_id,
  fact count and kinds, unavailable/ambiguities, packet chars, prompt length (not its text),
  duration. First native check on joker: every prompt got a 73-character packet with status
  index_stale, no facts and an empty index_id, the same trace as the `{"_index_id":""}` state files
  in caseflows. Look there first for the low use.
- [ ] Explain the low use (1 of 22 and 1 of 45 sessions called a tool) once the captures above exist:
  packets delivered and answered from, or Quill skipped. Decide changes only on that evidence.
  First look (2026-11-21), before any capture with the new records:
  - PrefetchContext.collect returns a bare {"status":"index_stale"} with no facts whenever the index
    is structurally stale; MCP tools answer in that state with stale warnings instead.
  - caseflows is stale now: indexed 14:24 at be65e15f, HEAD e83298b3, 37 changed files (10
    structural); refresh waits for a successful build, and its builds were failing (16:26). Two of
    the six captured tool answers carried structure_stale.
  - 55 of 86 caseflows prefetch state files end with {"_index_id":""}: the last packet had no index
    id, which is index_stale or a prompt that named no indexed target; the old state cannot tell.
  - The joker check with the new record showed the same bare index_stale packet while its index
    lagged one commit.
  Next: run the rebuilt binary in real sessions for a day and read prefetch.jsonl and the
  session_start/session_end lines with `python3 benchmarks/harness/real-use/report.py <root>
  --since <time>`. First two real caseflows prompts on the new binary (2026-11-21 evening): both
  index_stale, no facts. Real Claude Code sessions already speak 2026-07-28 (discover, tools/list,
  no initialize, no errors). Candidate change, only if index_stale dominates: under a stale
  structure, deliver facts whose classes lie outside the changed files, with the stale note MCP
  answers carry, instead of refusing the whole packet.
  Done 2026-11-21 at the user's call, before the day of data: under a structurally stale index the
  hook still collects facts (each target's own source is checked by hash as before) and sends them
  with status "stale", stale_scope (reasons, up to 10 structural files changed since indexing,
  committed ones via GitAnalyzer.changedPaths plus uncommitted ones) and its own instruction to
  re-check relations involving those files; nothing at all when no target is named. The fresh-index
  instruction text is unchanged. Real caseflows prompt: 2 facts, 7.7k characters, where it got the
  73-character index_stale before. Whether agents use these packets is what prefetch.jsonl will show.

## Spring profile resolution (tried and reverted 2026-11-20)

- [ ] Revisit deciding which Spring bean candidate is active under given profiles. The attempt
  (d5fe350e..3d02b770, reverted) evaluated @Profile expressions, profile groups and includes,
  @ConditionalOnProperty from application*.properties/yml and @ConditionalOnMissingBean, and marked
  candidates active/inactive/"depends" in list_injection_points, list_beans, get_context and the
  prefetch packet. The A/B on 12 Apollo cases (profiles-base/var-20261120, Codex, 2 repeats)
  resolved no injection point: half the candidates became "depends", Codex read 42% more source,
  median input +26% (total -12%, driven by AQ-050), strict 22/24 in both arms. Quill serves many
  projects, so settle these generally, not for one codebase, and measure on more than one Spring
  project before shipping:
  - `@ConditionalOnMissingBean(SomeType.class)` naming the bean's own type is the implicit rule;
    the reverted code made every explicit target "depends".
  - Custom `@Conditional` annotations (a project's own `ConditionalOnMissingProfile`, for example)
    cannot be decided without running their Condition class. Recognizing names fits one project;
    "depends" sends agents to the source. Find a general answer (known Condition shapes, or pointing
    at the Condition's source) before trying again.
  - Whether a "depends" line costs more reads than leaving the candidates unmarked.
  - Review minors left open: quoted .properties values, line continuations, escaped separators,
    YAML block scalars, uncached member and file reads.

## Gaps from the English runs of 2026-11-18 (Apollo and Cryostat full/base-20261118)

Every miss below had the fact in the packet or in Quill results; the answer left it out.

- [x] Apollo AQ-009 (Claude: +++ without Quill, --- with it): `injects` lines carry no injection
  mechanism (`FIELD ConfigPublishEmailBuilder.appNamespaceService: ... [RESOLVED]`), so Claude answers
  from the packet without `@Autowired`. Add the mechanism (`@Autowired`, `@Inject`, `@Resource`,
  constructor parameter) to the line; check first that the index keeps the injection annotation.
  Done: field and method points now name @Autowired, @Value, @Inject, @Resource or
  @PersistenceContext, read from the declaring class (the superclass for "Base.field"). Not yet rerun.
- [x] Apollo AQ-049 costs more with Quill: Claude 631k vs 396k input, Codex 466k vs 318k. Patch case in
  a disposable checkout; find what the agent does with Quill there.
  Found 2026-11-23 (Claude 20261123, AQ-049 691k vs 501k, CQ-049 687k vs 526k per 3 sessions): every
  Quill session called change_session only at the end, after its own passing build (instructions
  v10 "Repeat change_session after edits ... Report completion only when the phase is complete"),
  one turn in Apollo and two in Cryostat (search_tools first), each re-reading ~85 KB of context.
  1c0f90de (instructions v11): a passing build or test run of the agent's own is enough. A/B
  aq049/cq049-claude-20261123 ($1.39): change_session 0 of 6 sessions; AQ-049 513k (-26%, baseline
  501k), CQ-049 632k (-8%, baseline 526k); strict 3/3 and 2/3 (the miss names the three call
  sites by line but not `resolve`, the chronic CQ-049 rubric point). Codex not measured.
- [x] What remains on patch cases is the fixed per-request cost of the Quill arm (packet, tool
  schemas, CLAUDE.md block: 3-4k tokens over ~13 requests) in sessions that make no Quill call.
  Measured 2026-11-23 (CQ-049): 8 Quill tool schemas 4.3 KB, server instructions 0.6 KB, packet
  3.1 KB (7.6 KB on AQ-049), CLAUDE.md block 1.3 KB per request. All of it is cache reads after the
  first request: +3% cost on AQ-049 and +8% on CQ-049 against the baseline. Left as is: in the
  20261123 full runs the sessions that make no Quill call and answer from the packet are the
  cheapest (Cryostat 90 of 132 at 0.20 of the baseline input, Apollo 51 of 132 at 0.48), so the
  packet is the main saving; deferring the tool schemas would add a ToolSearch turn to every
  session that does call Quill (42 and 81 sessions).
- [ ] Apollo: Codex with Quill costs more than without on 15 of 44 cases (AQ-040, AQ-026, AQ-028,
  AQ-036, AQ-043: +30-50k each); Codex saves 10% on Apollo against 43% on Cryostat.
- [x] Cryostat CQ-041 (Claude r2, r3, no Quill calls): the blast-radius answer omits that `resolve`
  returns `Optional`, which the packet states 7 times. 5060409b names the type in
  `caller_result_use`; cq041-20261118: Claude 3/3 (was 1/3), Codex 3/3, same 12k input.
- [ ] Cryostat CQ-027 (Claude r2, no Quill calls): the answer omits the `readValue` call the packet lists.
- [x] Cryostat CQ-044 (both clients): answers add a new producer class instead of the existing
  `Producers`, which the packet names. 5c7e5e74 adds `application_producer_hosts_basis`;
  cq044b-20261118: Claude 3/3 (was 2/3), Codex 2/3 (was 1/3, and 0/2 on agents10).
- [x] Chronic in every arm, question or rubric rather than Quill: CQ-045 (`SsarClientCacheTest`
  not named), CQ-049 (`resolve` not named although the changed lines are inside it). Rubric: CQ-045
  drops the test point the question never asks for; CQ-049 accepts "all three call sites".
- [x] Apollo AQ-018 Codex (`repositories`), chronic in every arm. Rubric: answers said "Spring Data
  JPA repository proxy"; it now accepts that. With Quill Codex 2/3 (r1 omits it); AQ-005 and AQ-024
  likewise accept the default holder described in words and the `discovery.enabled` condition.
  Rescored full-20261118: Claude 125/132, Codex 127/132; base: Claude 120/132, Codex 118/132.
- [ ] CQ-049: Claude applies the rename in the benchmark checkout in all 6 sessions although the
  question requires a disposable checkout; Codex always uses one. The rubric does not score it.
- [x] Re-queries of a prefetched target: 23% of Codex and 33% of Claude Quill calls. Measure any change
  to the instructions sentence alone (see 7f5071b6).
  Analysed 2026-11-22 (Claude 20261122 runs, Codex/Claude 20261118-20 runs; 792 sessions, 1769 calls):
  21% of calls re-target a packet class for both clients, but 62% of those return mostly new
  identifiers (members, injection points, callers the packet never held). Truly redundant calls,
  under 20% new, are about 3% (Claude) and 4% (Codex) of all calls, mostly list_injection_points
  and Codex trace_state_lifecycle. Truncated packet facts precede 35% of re-queries, yet targets with
  a truncated fact are re-queried 38% vs 25% (Claude) and 48% vs 45% (Codex), with too few cases
  holding both kinds to separate it from target size. No change made: neither a bigger packet nor
  new wording has evidence enough to justify a paid run on its own.
- [ ] Codex answers with Quill got shorter (median 2036 -> 1851 chars) and drop names they had.
- [x] CQ-012 (Codex 0/3 with and without Quill): answers wrote `@Identifier(...)` instead of
  `io.smallrye.common.annotation.Identifier`. 34d7e7f2 states the qualifier type match by FQCN;
  cq012-20261118: Codex 3/3 at 16k input (was 0/3 at 34-53k), Claude 3/3 (was 2/3).

### Cryostat full2-20261118 (with Quill, after 5c7e5e74, 34d7e7f2, 5060409b and AGENTS.md v10)

Rubric: CQ-038 accepts "Explicit in-memory override" and "Application fixture"; CQ-048 accepts
"regenerates" and "do not patch". Rescored: full2 Claude 101/105 (6.28M, $12.70), Codex 100/105
(12.13M, $6.54); full Claude 98, Codex 98; base Claude 79 (was 77), Codex 86.

- [x] Codex Quill calls rose to 535 from 306 at +4% input. Cause: AGENTS.md v10 (full ran v9).
  Codex batches Quill calls inside its `exec` steps, so steps stay 3.94 vs 3.86 per session; Quill
  replaces shell reads: shell read/search commands 366 vs 662, steps with shell 235 vs 317, first
  step goes to Quill in 101 vs 70 sessions; 3 Quill calls in one step 75 vs 18 times. Count calls
  per step, not calls, when comparing Codex runs.
- [ ] Codex input rose most on CQ-050 (527k vs 445k per 3 sessions), CQ-025 (207k vs 146k),
  CQ-032 (252k vs 204k), CQ-011 (90k vs 51k); see which Quill results there are large.
- [ ] CQ-027 Codex 1/3: answers say "JSON deserialization" and drop `readValue`.
- [ ] CQ-042 Claude r2: a 656-char answer names only the `Producers.BASE64_URL` constant, not the
  five injection sites.
- [ ] Measure parameter_names (commit 4acef3c4) in the next paired run: get_symbol_details and
  get_context now name method parameters, +5.2% on Cryostat's 30 largest classes (~108 tokens per
  call). Motivated by CQ-025 2026-11-22, where two Claude repeats never saw `permissionName`.
  Keep it only if accuracy rises on cases like CQ-025 without a broad token cost.
- [ ] Single misses: CQ-001 Claude (quinoa), CQ-025 Claude, CQ-035 Codex (StartupEvent), CQ-038
  Claude (fixture source unnamed), CQ-044 Codex (Producers), CQ-047 Codex (enabled key).

## Сравнимость прогонов Apollo и Cryostat (2026-11-15)

Оба набора запускаются через `benchmarks/bench.py` в одну раскладку, но протокол пока разный, поэтому
их цифры нельзя сравнивать напрямую.

- [ ] Одинаковое число повторов: Cryostat идёт с 3 повторами (264 сессии), Apollo — с 1 (88 сессий).
  При разбросе около ±30% по токенам один повтор не позволяет делать выводы по отдельным кейсам.
  Перейти на 3 повтора в Apollo (`bench.py new apollo NAME --repeats 3`).
- [ ] Одинаковый контроль без Quill: Cryostat сравнивается с объединённым контролем из paired-прогонов
  (v41, v62), Apollo — с одним прогоном `baseline-v1` (1 повтор). Снять контроль Apollo с теми же
  повторами на закреплённом fixture (vault) и сравнивать оба набора одним способом в `bench.py compare`.
- [ ] Одинаковая запись трафика: у Cryostat есть `wire/` для Codex (разбивка cached/uncached), у
  Apollo нет. Либо писать трафик и в Apollo, либо считать оба набора только по `session.json`.
- [ ] Одинаковая оценка точности: rubric Cryostat (v17) и Apollo (калиброван по слепым оценкам v1)
  проверяют разное число фактов на кейс. Проверить калибровку rubric Cryostat тем же способом.

## Новые инструменты для Quarkus/Spring (2026-11-12, по прогонам V41–V55)

Спрос взят из сессий с Quill: несуществующие инструменты, которые агенты искали через
`search_tools`/`ALL_TOOLS` (все прогоны), и собственные поиски агентов (`rg`, `Grep`, `Read`) в V41.
Вопросы cryostat смещены к DI и конфигурации, поэтому пункты 10–13 добавлены по опыту, а не по данным.

### Сильный спрос
1. [ ] `resolve_configuration(key, profile)`: итоговое значение и цепочка источников по приоритету —
   `%profile`-ключи, `application-<profile>.properties`, переопределения тестовых профилей, значения по
   умолчанию из `@ConfigProperty`/`@WithDefault` и модели расширения, имя переменной окружения; что
   неизвестно до запуска. Спрос: 134 собственных поиска в 35 сессиях, 8 поисков инструмента.
   Проверка: CQ-038, CQ-023, CQ-037, CQ-039.
2. [ ] `get_security_model(endpoint|class)`: действующие правила доступа — `@RolesAllowed`/
   `@PermissionsAllowed`/`@Authenticated` на классе и методе с наследованием, пути
   `quarkus.http.auth.permission.*`, свои `HttpAuthenticationMechanism` и `SecurityIdentityAugmentor`;
   для Spring — `SecurityFilterChain`, `@PreAuthorize`. Спрос: 52 поиска в 12 сессиях, 14 поисков
   инструмента. Проверка: CQ-032, CQ-005, CQ-025.
3. [ ] Модель сборки проекта: плагины и цели, Maven-профили, свойства, `quarkus.package`/native,
   модули, сборка фронтенда (Quinoa) — то, чего нет в `get_project_dependencies`. Спрос: 137 поисков
   в 31 сессии (`pom.xml`, `Dockerfile`, compose). Проверка: CQ-001.
4. [ ] `get_transaction_boundaries`: `@Transactional` с `TxType` на методе и классе, вызовы
   `QuarkusTransaction`, самовызов в обход прокси, наблюдатели с `TransactionPhase`. Сейчас это алиас на
   `get_context`. Спрос: 24 поиска инструмента. Проверка: CQ-027.
5. [ ] `trace_event_flow(type)`: места отправки `Event<T>.fire`/`fireAsync` с квалификаторами ↔
   наблюдатели (sync/async, `@Priority`, фаза транзакции). `find_entry_points` даёт только
   наблюдателей. Спрос: 18 поисков `list_observers`/`trace_injection_chain`. Проверка: CQ-010, CQ-027.

### Средний спрос
6. [ ] Цепочка перехватчиков и декораторов для метода: привязки со стереотипами и наследованием,
   порядок по `@Priority` (сейчас только на уровне бина в `list_injection_points`).
7. [ ] Динамический поиск бинов: `Instance<T>`, `select()`, `@All`, `@LookupIfProperty`/
   `@LookupUnlessProperty` — какие бины могут вернуться при какой конфигурации. Проверка: CQ-023.
8. [ ] Модель потоков для эндпоинта или метода: event loop / worker / virtual thread
   (`@Blocking`, `@NonBlocking`, `@RunOnVirtualThread`, `Uni`, `runSubscriptionOn`). Проверка: CQ-025.
9. [ ] Тестовые профили и подмены: какие `QuarkusTestProfile` что переопределяют, где
   `@InjectMock`/`@TestProfile`. Проверка: CQ-047.

### По опыту (в cryostat почти не встречается)
10. [ ] Модель персистентности: сущности и связи, Panache-репозитории, именованные запросы,
    слушатели сущностей, миграции Flyway/Liquibase против сущностей.
11. [ ] Топология сообщений: `@Incoming`/`@Outgoing`/`Emitter`, настройки коннекторов (топики Kafka).
12. [ ] Spring: почему бин есть или его нет — `@ConditionalOnProperty`/`OnClass`/`OnBean`, `@Profile`,
    переопределение определений, прокси и самовызов.
13. [ ] Готовность к native: что требует регистрации для рефлексии (`@RegisterForReflection`) и какие
    ресурсы включить.

## План 4x по ALL токенам (2026-11-01, по прогону v4)

**Бюджет.** 4x по ALL = 1/4 исторического `without_quill` на те же 49 ответов.

| | без Quill | цель 4x | на ответ | сейчас с Quill |
|---|---|---|---|---|
| Codex | 9.09M | 2.27M | 46k | 10.60M: 339 запросов (≈6.9 на ответ) × 27.5k + prewarm 538k |
| Claude | 5.19M | 1.30M | 26.5k | 4.56M: 205 запросов (≈4.2 на ответ) × 21.8k |

ALL почти целиком — входной контекст, повторяемый на каждом запросе модели (кэш 80–90%),
поэтому решает число запросов, а не размер ответов Quill. У Codex prewarm (≈12k на сессию)
съедает четверть бюджета; на сам ответ остаётся ≈34k — это **1–1.5 запроса**. У Claude —
**≈1.2 запроса**. Значит, 4x достижимо, только если большинство вопросов отвечается с первого
хода модели, по фактам, которые Quill положил в контекст до этого хода. По uncached+output 4x
недостижимо в принципе: одно создание кэша промпта (≈15–20k на сессию) больше всего бюджета.

Сейчас prefetch-хук срабатывает только на литеральные идентификаторы в вопросе
(≈4.9k символов на сессию), а с нулём вызовов инструментов прошла 1 сессия Claude из 49.

### Шаг 1. Офлайн-метрика «ответ с первого хода» (без платных прогонов)
1. [x] `scripts/quill_answerability.py`: для каждого вопроса из `oracles.json` запустить
   native prefetch на точном тексте вопроса и проверить, покрывают ли факты пакета каждый
   ожидаемый элемент оракула (модули, бины, ключи, вызовы, тесты). Результат по случаю:
   `covered`/`partial`/`missing` и размер пакета в токенах. Это главный показатель плана:
   пока покрытие низкое, платный прогон не нужен.
   Базовая линия (бинарник v4, `benchmarks/analysis/answerability-cryostat-v4/`): пакет есть в
   40 из 44 случаев, но полностью покрыт 4 из 39, среднее покрытие идентификаторов 18% при
   пакете ≈830 токенов. Покрытие — нижняя граница (упоминание, не связь), цель шага 2 —
   ≥80% случаев полностью.
2. [x] `scripts/quill_turn_budget.py`: по сессиям v4 — запросы на ответ, состав префикса
   (системный промпт, каталог, инструкции, prefetch, ответы инструментов) и что делал каждый
   лишний ход (Read/rg после Quill, повтор, поиск инструмента). Цель — список ходов, которые
   убирает каждый следующий шаг.
   Результат v4 (`benchmarks/analysis/turn-budget-cryostat-v4.json`), ALL по типу хода:

   | | Quill | поиск инструмента | rg/grep/find | чтение файлов | сборка | прочее | финальный ответ |
   |---|---|---|---|---|---|---|---|
   | Codex (339 запросов, 10.06M) | 28% | 15% | 20% | 8% | 3% | 6% | 19% |
   | Claude (205 запросов, 4.47M) | 36% | 0.5% | 19% | 15% | 2% | 0.4% | 27% |

   Финальный ход неизбежен: у Claude он один уже 1.23M (цель 4x — 1.30M), у Codex 1.89M +
   prewarm 0.54M (цель 2.27M). Значит, кроме отказа от промежуточных ходов, нужен и меньший
   финальный запрос: ответ с первого хода приходит без накопленного контекста.

### Шаг 2. Пакет фактов под вопрос вместо prefetch по идентификаторам
3. [ ] Классификатор вопроса (детерминированный, без модели) по классам оракулов: состав
   модулей и зависимостей, CDI (бины, точки внедрения, producers, alternatives/priorities,
   decorators/interceptors, события), конфигурация (ключи, профили, потребители), HTTP/GraphQL
   эндпоинты, вызовы и исполнение, тесты и влияние, план изменения.
4. [ ] Для каждого класса — фиксированный набор запросов Quill и сборка одного пакета
   ≤4–6k токенов: таблица ответа, точные `file:line` с короткими фрагментами исходника,
   `complete: true/false` с причиной неполноты, ограничения рантайма одной строкой.
5. [ ] Явная полнота: если индекс свежий и перечисление полное, пакет так и говорит
   (`enumeration_complete`, `index_fresh`, `source_sha256`), чтобы модель не проверяла через
   Read/rg. Где Quill не уверен — сказать, что именно проверить, одним путём и диапазоном строк.
6. [ ] Инструкции (`AGENTS.md`/`CLAUDE.md`, сейчас 3.8k/3.4k символов) сократить до правила:
   «если в контексте есть пакет Quill с `complete: true`, отвечай по нему; инструменты — только
   для `partial`». Остальное — в описания инструментов.

**Итог шага 2 на 2026-11-01** (`benchmarks/analysis/answerability-cryostat-v4/`, JVM-сборка,
копия фикстуры, переиндексированная текущей сборкой): пакет есть для 44 из 44 вопросов, полностью
покрыто 29 из 39 (74%, было 4), среднее покрытие идентификаторов 89.8% (было 19.7%), пакет
≈1.1k токенов (лимит хука 10 KB). Классификатора формулировок нет: пакет строится по виду цели в
вопросе (класс, `Class#field`, метод, пакет, тип из зависимостей, ключ конфигурации, endpoint).
Цель 80% (32 из 39) тогда не достигнута; оставшиеся 10 вопросов:
- нет в индексе: сгенерированные классы (CQ-048, CQ-024 — 15f), привязки внешних interceptors
  (CQ-026 — 15e), путь `pom.properties` внутри jar (CQ-004);
- оракул ссылается на локальную переменную или ожидает решение, а не факт (CQ-033
  `basicRemote.sendPing`, CQ-044 `Producers.java`);
- глубже двух уровней вызовов или через унаследованный метод (CQ-027 `persistAndFlush`),
  чтение полей на пути endpoint (CQ-031 `target.jvmId`), ключ кэша, выводимый из
  `@CacheResult` (CQ-050), один файл из 15 (CQ-043).

**Проверка точности на 2026-11-02:** все 29 уникальных пакетов сверены с эталонами
(`expected`, `forbidden_claims`) и исходниками фикстуры. Запретных утверждений нет. Исправлены одно
ложное утверждение (о предзагрузке тела обработчика endpoint) и пять вводящих в заблуждение
формулировок: «unresolved» при наличии провайдера в зависимостях, декораторы без пометки,
наблюдатели всех событий класса вместо отправляемого, счётчик классов пакета вместе с тестами,
`:0` вместо неизвестной строки. Покрытие то же: 29/39, 89.8%. Детали — в README отчётов.
**Итог доработки индекса на 2026-11-02:** полностью покрыто 35 из 39 оцениваемых вопросов (90%),
среднее покрытие 95.8%, пакет ≈1.2k токенов. Пять вопросов (CQ-013, 020, 032, 038, 039) эталон
описывает без идентификаторов, метрика их не оценивает; в прежних заметках знаменатель 42 был
ошибкой, отчёты всегда считали из 39. Сделано:
- 15e: interceptors из зависимостей хранят binding-аннотации (`external_beans.interceptor_bindings`,
  схема v34); факт метода называет interceptors, которые его привязывают, с `@Priority` и
  проверкой binding-членов (CQ-026).
- 15f: классы из `quarkus-app/quarkus/generated-bytecode.jar` связаны с исходным классом
  приложения (метаданные `quarkus_generated_classes`, с отметкой, старше ли jar скомпилированных
  классов); факт сгенерированного класса и список сгенерированных у класса (CQ-048, CQ-024).
- Унаследованный вызываемый метод ищется по цепочке суперклассов, включая байткод зависимостей
  (CQ-027); обработчик endpoint показывает чтения полей других классов (CQ-031); связанные
  файлы класса включают production-классы, которые его вызывают (CQ-043).
Не покрыты: CQ-004 (путь `pom.properties` и имя jar в сборке приложения), CQ-033 (локальная
переменная `basicRemote`), CQ-044 (решение, куда добавить producer), CQ-050 (`Bean.getScope` и
ключ кэша из `@CacheName`). Старые индексы схемы v33 нужно пересобрать (`quill init`), в том
числе общую фикстуру бенчмарка. Модельный прогон не делался.
Повторная проверка точности (2026-11-02): новые виды фактов сверены со всеми 44 пакетами,
исходниками, `javap` и `generated-bytecode.jar`; запретных утверждений нет. Исправлены: конструкторы,
ошибочно помеченные унаследованными; interceptor из narayana-jta, для которого сборка не создала
бин (теперь учитываются только зарегистрированные сборкой); номера строк поля названы строками
байткода.

Покрытие считает упоминания, а не правильность связей; точность пакетов против оракулов и
платный прогон ещё не проверены.

**Прогон v5 остановлен на 2026-11-02 (CQ-033, Codex с Quill):** prefetch-хук не уложился в 30 с
Codex. Причина в Quill: корни входных файлов включают весь `src`, а в cryostat там
`src/main/webui/node_modules` (186 тыс. файлов, 1.7 ГБ) и вложенный `.git`. Индекс хранил их хэши
(31 МБ в метаданных) и пересчитывал при каждом факте о методе и каждом ответе с покрытием
использований: 46–62 с на запрос. Исправлено: обход пропускает `node_modules`,
`bower_components` и скрытые каталоги; на копии v5 хук 2.3 с, метаданные 117 КБ. Бинарь v5
(коммит `1ceb0102`) содержит ошибку, поэтому продолжать v5 с ним нельзя. Также в каждом
разговоре v5 MCP переиндексирует проект при старте (≈153 с, вероятно из-за тех же файлов
`.build_cache`/`.git` веб-интерфейса), индекс зависимостей «degraded» (Maven в песочнице не
загружает JLine) и в stderr native-сервера бывает `ExceptionInInitializerError` без стека.

### Шаг 3. Меньше постоянного префикса
7. [ ] Claude: каталог с `alwaysLoad` (≈2.3k токенов в каждом запросе) — сделать отложенным,
   когда пакет покрывает вопрос; проверить, не добавляет ли это ход ToolSearch.
8. [ ] Codex: профиль `codex` (сделано) против меньшего списка — решить по метрике шага 1.2
   (сколько ходов поиска осталось) и размеру каталога.
9. [ ] Ответы инструментов в последующих ходах накапливаются в контексте: ограничить
   повторную выдачу уже переданного (ссылки на факты пакета вместо повтора).

### Шаг 3a. Слой доставки по клиентам (ядро общее)
Общие: индекс, запросы, сжатие ответов, содержание пакета фактов, проверки корректности.
По клиенту: каталог (профиль `--tools`), инструкции, формат и размер пакета, подсказки о
нескольких вызовах за ход. В v4 одно и то же действует противоположно: Codex платит ходами
(383 запроса против 357 без Quill; 75 `search_tools`), Claude — размером запроса
(21.8k против 17.6k при 205 запросах против 289).
- [x] Codex: профиль `codex`; `quill init`/`client refresh` пишут `--tools codex` в
  `.codex/config.toml`, старую запись `["--mcp"]` переводят.
- [x] Claude: явный профиль `--tools claude` в `.mcp.json` (сейчас `["--mcp"]` →
  `compact` по умолчанию), чтобы настраивать Claude, не меняя умолчание для прочих клиентов;
  перевод старых записей так же, как у Codex.
- [x] Codex `AGENTS.md`: нужные запросы Quill делать одним скриптом code mode (несколько
  `tools.mcp__quill__*` за ход) — самое дешёвое сокращение ходов. Плюс «перечисленные
  инструменты вызывать напрямую, искать только неперечисленные по точному имени» (в v4 20
  поисков нашли уже прямой инструмент, 16 тематических — ничего). Инструкции v5.
- [x] Claude `CLAUDE.md`: независимые запросы Quill — параллельными вызовами в одном
  сообщении.
- [ ] Claude: `alwaysLoad` (≈2.3k токенов в каждом запросе) против отложенной загрузки —
  решать по шагу 1 (покрывает ли пакет вопрос без инструментов).
- [ ] Отчёт: цель и вердикт по каждому клиенту отдельно, без усреднения.

### Шаг 4. Многоходовые задачи (patch, linked, CQ-049/CQ-050)
10. [ ] `change_session`: точные правки (файл, диапазон, замена) и одна команда проверки с
    готовым окружением — JDK из захваченных настроек компиляции (`JAVA_HOME`), профили,
    `-Dtest`. В v4 CQ-049 Codex потратил 11 лишних запросов на поиск JDK и Mockito.
11. [ ] Linked-сессии: пакет следующего вопроса не повторяет уже выданные факты.

### Шаг 5. Проверка
12. [ ] После шагов 1–3 — офлайн: покрытие оракулов пакетами ≥80% вопросов при размере
    ≤6k токенов, точность фактов пакетов против оракулов без ошибок.
13. [ ] Платный прогон — только по команде пользователя. Ожидание до прогона: каждый вопрос,
    отвеченный с первого хода, даёт ≈4–6x на этом вопросе; общий 4x требует ≥75–80% таких.

## Эффективность токенов — план по прогону cryostat v3 (2026-11-01)

Исходные данные: `benchmarks/results/cryostat-full-native-current-v3-quill-only/`, сборка `33f9120f3`,
сравнение с историческим `without_quill` из `cryostat-full-native-coverage-v1`.

| | Точность | ALL | uncached+output |
|---|---|---|---|
| Codex | 100% → 100% | 8.69M → 9.39M (0.93x) | 1.82M → 1.81M (1.00x) |
| Claude | 47% → 57% | 5.19M → 4.96M (1.05x) | 652k → 887k (0.74x) |

Ответы Quill: 416 вызовов, 2.62M символов (≈650k токенов) на 87 сессий.

**Про цель 4x.** У Codex фиксированный порог ≈20k uncached на сессию (системный промпт, каталог,
prewarm ≈12k) в обоих плечах при медиане 40k: на коротких вопросах предел ≈2x, что бы ни делал
Quill. Claude без Quill тратит медиану 9k на вопрос, с Quill 17k. 4x достижимо только на задачах,
где без Quill агент читает много кода (CQ-045, CQ-050, patch/linked). Предлагаемые цели для этого
набора: точность не ниже, Claude uncached+output ≥1.3x, Codex ≥1.2x, ALL ≥1.3x у обоих;
4x считать отдельно на подмножестве «тяжёлых» задач.

### Фаза 0. Измерение без платных прогонов
- [x] Офлайн-реплей: `scripts/quill_tool_replay.py`, базовая линия и команда —
  [benchmarks/analysis/tool-replay-cryostat-v3](benchmarks/analysis/tool-replay-cryostat-v3/README.md).
  Бинарник v3 воспроизводит записанные ответы точно (2,617,749 символов, 0 регрессий).
  Каждое изменение ниже проверять этим реплеем до платного прогона.
- [x] Порог в реплее: `symbol_details_larger_than_source` (сейчас 53 из 58 вызовов).

### Фаза 1. Размер ответов (оценка экономии по v3; токены ≈ символы/4)
1. [~] `get_symbol_details` (Claude: 52 вызова, 50% всех символов; в 53 из 58 вызовов ответ больше
   исходника — 170k токенов против 91k). `members` = 541k символов, ≈820 на член:
   убрать per-member `symbol_id` (выводится из класса + kind/name/descriptor), `location` с
   `line:null`, `jvm_descriptor`/`jvm_name`/`source_name`, равные `descriptor`/`name`,
   `language`, дубль `annotation_details`/`annotations`, пустые массивы. Члены — строками
   `members_columns`. Для класса меньше ~2k токенов со свежим хешем отдавать исходник вместо
   списка членов (агент всё равно читает файл: CQ-037 сделал Read параллельно). ≈ −90k токенов.
   - [x] Члены без повторов идентичности класса (реплей: 682k → 311k символов, x0.456;
     `get_context` x0.882; ответов больше исходника 53 → 32).
   - [x] ~~Исходник вместо членов для малых классов~~ — откатано по v4: после сжатия членов исходник
     больше списка (CQ-002 PermissionMapper 6.8k → 9.1k), а Claude эти файлы не читал.
2. [x] `_meta` (≈600 символов в каждом ответе, 175k = 6%; 15% у `list_beans`): при свежем индексе
   `{"index_id","fresh":true}`; подробности — только при stale/dirty-структуре. Сейчас полная форма
   выдаётся при `worktree_dirty` без структурных изменений. ≈ −40k.
   Сделано: при грязном дереве без структурных изменений — краткая форма + `worktree_changed_files`.
3. [ ] Пустые/null поля (121k, 4%) — общий проход сериализации, кроме полей-доказательств
   (`*_proven:false`, `has_more`). ≈ −28k.
4. [~] `find_configuration_references` (355k): `declared_source` 12%, `field_read_source` 11%,
   повтор `module`/`sourceSet`/`classId`/`resolution_strategy`/`definition_files` в каждой из
   43 строк wildcard-запроса → `row_defaults`; для wildcard-ключа меньший лимит по умолчанию и
   группировка по префиксу. ≈ −30k.
   Сделано: `row_defaults_by_kind` в MCP-ответе (оценка на записанных ответах 355k → 292k, x0.82).
   Осталось: лимит для wildcard, `field_read_source`.
5. [~] `list_injection_points` (359k): `provider_evidence` 20% (общий `scope` в defaults,
   повтор artifact/framework), `resolution_trace` 20% с пустыми `applied_rules`/`candidates`,
   пустые `limitations`. ≈ −22k.
   Сделано: `point_defaults` по самому частому значению (оценка 359k → 302k, x0.84).
   Осталось: `resolution_trace.candidates`, `provider_evidence.declarations`.
6. [~] `get_call_hierarchy` (297k): `caller`/`callee` 44% — таблица методов один раз, рёбра по
   индексу; `dispatch_targets` 16%. ≈ −22k.
   Найдено: `GraphMetadata` (общие caller/callee через `shared_metadata`) молча отключался из-за
   `dispatch_ref` в каждом ребре — в v3 не сработал ни разу. Исправлено (оценка 297k → 245k, x0.82).
7. [ ] `find_entry_points` (158k, в среднем 39k символов): `observer` 30%, `annotation_values` 16%.
   ≈ −15k.
8. [x] `list_beans` (208k): `arc_retention` 20% — повторяющийся `note` вынести в defaults,
   сигналы строкой; пустые `profiles`, суффикс `:0` в `source`. ≈ −10k.
   Сделано: `arc_retention_notes` один раз, без пустых `profiles` и `:0`.
9. [x] `get_project_dependencies` (90k): абсолютный путь `jar` 21% — только по запросу. ≈ −5k.
   Сделано: `maven_repository_root` + `jar_path_rule`; `jar` остаётся только для нестандартных путей.

Итого фаза 1: ≈ −1.1M символов из 2.62M (≈ −42%, ≈ −260k токенов на прогон).

### Фаза 2. Поведение агентов (главный резерв для ALL)
10. [x] Codex: 69 из 234 вызовов — `search_tools` (+37 `execute_tool`); каждый лишний ход
    пересылает весь контекст. Отдавать Codex основные инструменты напрямую (профиль `core`/
    `di`), `search_tools` — только для редких. В ответе `search_tools` не повторять `guidance`
    (31% ответа, есть в instructions) и сжать `input_schema` (45%).
    По v4: 75 `search_tools` → лишь 31 `execute_tool`; 16 поисков пусты, 20 нашли уже прямой
    инструмент. Сделано: профиль `codex` (+7 инструментов, ≈1.2k токенов на запрос), Codex-конфиг
    пишет `--tools codex`; `search_tools` без статичного `guidance` и `required_arguments`,
    лимит 5 (оценка на v4 125k → 87k символов).
11. [ ] Повторное чтение: Claude с Quill всё ещё делает 75 Read и 46 Grep (без Quill — 177/183).
    Добавлять в ответ точный диапазон строк и признак «исходник свежий», чтобы Read шёл
    по `offset/limit`, а не по файлу целиком; проверить на реплее CQ-037, CQ-012, CQ-029.
12. [ ] Prefetch-хук: 2.8k символов в каждый промпт Claude — проверить, сколько фактов
    используется, и не отдавать `get_symbol_details`-подобный факт, если тот же вызов
    вероятен следующим.

### Фаза 3. Точность
13. [ ] Разобрать 5 регрессий Claude (CQ-016, CQ-028, CQ-029, CQ-031, CQ-043) и 10 улучшений:
    что в ответе Quill привело к ошибке.
14. [ ] `@Inject Logger`: точка `unknown/NO_CONTEXT_CANDIDATE`, хотя `provider_evidence` нашёл
    `LoggerProducer.getSimpleLogger` с подходящим `@Default`. Единственный подходящий producer
    из зависимости — отдельный статус разрешения, не `unknown`.

15a. [x] `list_injection_points io.cryostat.Producers` → `NOT_A_BEAN` в 5 сессиях: класс с
    producer-методами без bean-defining аннотации ArC делает `@Dependent` бином
    (`quarkus.arc.auto-producer-methods`, по умолчанию true). Индексировать такой бин.
    Причина: поддержка была, но только при свежем захвате настроек компиляции; в фикстуре
    захват устарел (`.quill/fixture-build/*.xml`). Теперь без свежего захвата решает ArC на
    индексированном classpath (`io.quarkus.arc.Arc`). В v4 из-за этого неверен CQ-018 Claude.
15d. [x] Как 15a, но для REST-ресурсов: класс с `@Path` без свежего захвата настроек не был бином
    (Quarkus REST делает его `@Singleton`), и его точки внедрения не индексировались —
    `Reports#reportAggregator`, `ActiveRecordingsDownload#base64Url`. Теперь при отсутствии свежего
    захвата решает Quarkus REST на индексированном classpath. В фикстуре cryostat: 101 → 133 бина.
15e. [ ] Привязки внешних interceptors не индексируются: `external_beans` для
    `TransactionalInterceptorRequired` хранит только `@Default/@Any`, поэтому `@Transactional`
    метода нельзя связать с interceptor из зависимости (CQ-026). Индексировать interceptor bindings
    (и `@Priority`) бинов зависимостей.
15f. [ ] Сгенерированные Quarkus классы (`*_ClientProxy`, `*_Synthetic_Bean` в
    `generated-bytecode.jar`) не индексируются (CQ-048, часть CQ-024).
15b. [x] Найдено реплеем и исправлено: `find_cycles` scope=class падал на вложенном классе с
    владельцем без рёбер; `change_session`/`plan_change`/`verify_change`/`find_impacted_tests`
    с целью `Class#method` требовали граф (CQ-050).
15c. [ ] Реплей: отделить внутренние ошибки (`TOOL_ERROR`) от ответов на неверный запрос
    (`CLASS_NOT_FOUND`, `AMBIGUOUS_METHOD`, неверные аргументы) в `failures`.

### Фаза 4. Платная проверка
15. [ ] Только после фаз 1–2 и реплея: повторить v3 (Quill-плечо, тот же baseline), отчёт по
    тем же метрикам + отдельно по «тяжёлым» задачам.

- [x] Общий офлайн-детектор Codex/Claude: `scripts/quill_response_reuse_audit.py`, [правило и ограничения](benchmarks/response-reuse-policy.md). Проверяет доставку и покрытие, включая отклонённые клиентом попытки; неоднозначные семантические повторы/чтения требуют разбора, а не объявляются автоматически лишними. `review_required` блокирует автоматическое разрешение; исходные ответы/решения не переписываются.

## Flaky tests (fixed 2026-11-21)

- [x] DependencyIndexerTest failed now and then in the full suite deleting its TempDir: a deferred
  dependency-cache write was still running, and it resolved the cache directory only when it ran,
  after the test had restored quill.cache.dir, so it could also write into the user's real cache.
  The write path is now resolved when the write is scheduled, and the test's teardown awaits
  pending writes.
- [x] KotlinWarmupCoordinatorTest.changesDuringForegroundAnalysisRetryInsteadOfPublishingOldResult
  saw a third analysis when FSEvents delivered a late event for the source request() had just
  written; it now uses a watcher that reports nothing.

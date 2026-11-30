package org.treblereel.mcp.mcp.project;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;
import org.treblereel.mcp.core.*;
import org.treblereel.mcp.diagnostics.QuillLog;
import org.treblereel.mcp.index.BuildStatusInspector;
import org.treblereel.mcp.index.ProjectUpdater;
import org.treblereel.mcp.model.*;
import org.treblereel.mcp.workspace.*;

/** Owns event-driven preparation; only completed observations are exposed to requests. */
final class ProjectPreparation implements AutoCloseable {
    private static final ObjectMapper JSON = Json.MAPPER;
    private final ProjectRegistry registry;
    private final ProjectScope scope;
    private final KotlinDirectoryWatcher.Factory watcherFactory;
    private final ConcurrentHashMap<Path, State> states = new ConcurrentHashMap<>();
    private final ExecutorService workers =
            Executors.newThreadPerTaskExecutor(
                    Thread.ofVirtual().name("quill-project-prepare-", 0).factory());
    private final ScheduledExecutorService timer =
            Executors.newSingleThreadScheduledExecutor(
                    Thread.ofPlatform().daemon().name("quill-project-observe-", 0).factory());
    private final Semaphore slots = new Semaphore(2, true);

    /**
     * How long a request waits for its read barrier; above the 5.2 s worst fseventsd latency
     * measured under load.
     */
    static final long READ_BARRIER_SECONDS = 10;

    /**
     * Background control polling of a leader with a live watcher; requests always check controls
     * themselves.
     */
    private static final long CONTROL_POLL_NANOS = TimeUnit.SECONDS.toNanos(1);

    private volatile ProjectScope.Snapshot projects;

    /**
     * The snapshot being reconciled, set before any of its projects starts preparing. {@link
     * #projects} is published only after the whole pass, so a preparation that reads it during the
     * first pass finds null (casehub, 2026-11-22: every project's first preparation failed).
     */
    private volatile ProjectScope.Snapshot discovered;

    private volatile boolean closed;
    private long nextReconcile;
    private final CompletableFuture<Void> initial = new CompletableFuture<>();
    private volatile String startupFailure;

    /** Projects the last reconcile could not start observing, retried on the next one. */
    private final Map<Path, String> stateFailures = new ConcurrentHashMap<>();

    private final long startupStarted = System.nanoTime();
    private boolean integrationsUpgraded;

    CompletableFuture<Void> initialPreparation() {
        return initial;
    }

    /** See {@link ProjectRegistry#PREVIOUS_GENERATION_GRACE_NANOS}. */
    static final long PREVIOUS_GENERATION_GRACE_NANOS =
            ProjectRegistry.PREVIOUS_GENERATION_GRACE_NANOS;

    private record Waiter(String selector, CompletableFuture<Void> completion, long since) {}

    private final Set<Waiter> waiters = ConcurrentHashMap.newKeySet();

    CompletableFuture<Void> awaitReady(String selector) {
        var completion = new CompletableFuture<Void>();
        var waiter = new Waiter(selector, completion, System.nanoTime());
        waiters.add(waiter);
        completion.whenComplete((ignored, failure) -> waiters.remove(waiter));
        signalWaiters();
        return completion;
    }

    /** How many preparations ran for the project at {@code root}; 0 when it is not observed. */
    long preparations(Path root) {
        Path wanted = real(root);
        return states.entrySet().stream()
                .filter(entry -> real(entry.getKey()).equals(wanted))
                .mapToLong(entry -> entry.getValue().preparations.get())
                .sum();
    }

    private static Path real(Path path) {
        try {
            return path.toRealPath();
        } catch (IOException missing) {
            return path.toAbsolutePath().normalize();
        }
    }

    int waitingRequests() {
        return waiters.size();
    }

    /** What each project not yet prepared is doing, for a request that gave up waiting for it. */
    List<String> waitStatus() {
        if (projects == null)
            return List.of(
                    "project discovery for "
                            + TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - startupStarted)
                            + " s");
        return states.values().stream().map(State::waitStatus).filter(Objects::nonNull).toList();
    }

    private void signalWaiters() {
        for (var waiter : waiters) {
            boolean graceOver =
                    System.nanoTime() - waiter.since() >= PREVIOUS_GENERATION_GRACE_NANOS;
            if (!pending(waiter.selector(), graceOver) && waiters.remove(waiter))
                waiter.completion().complete(null);
        }
    }

    private boolean pending(String selector, boolean graceOver) {
        if (closed || startupFailure != null) return false;
        var snapshot = projects;
        if (snapshot == null) return true;
        for (var project : select(snapshot, selector)) {
            var state = states.get(project.root());
            if (state == null) continue;
            synchronized (state) {
                if (state.stopped) continue;
                // A follower cannot speed up the leader's work, and a busy leader keeps announcing
                // new
                // revisions: answer from the generation in hand, marked stale, rather than time
                // out.
                if (!state.leading && state.lastPrepared != null) continue;
                // A leader with a generation gives its refresh a moment, then answers from it.
                if (graceOver && state.lastPrepared != null) continue;
                if (state.ready == null
                        || state.preparedRevision != state.revision.get()
                        || state.ready.issues().stream()
                                .anyMatch(issue -> issue.code().equals("refresh_pending")))
                    return true;
            }
        }
        return false;
    }

    void startAsync() {
        workers.execute(
                () -> {
                    try {
                        start();
                        if (closed) return;
                        if (scope instanceof WorkspaceProjectScope workspace)
                            WorkspaceDependencyGraph.discover(workspace.manifest());
                        initial.complete(null);
                    } catch (Throwable failure) {
                        startupFailure = ProjectRegistry.safeMessage(failure);
                        initial.completeExceptionally(failure);
                    } finally {
                        signalWaiters();
                    }
                });
    }

    ProjectPreparation(ProjectRegistry registry, ProjectScope scope) {
        this(registry, scope, KotlinDirectoryWatcher.DEFAULT);
    }

    ProjectPreparation(
            ProjectRegistry registry,
            ProjectScope scope,
            KotlinDirectoryWatcher.Factory watcherFactory) {
        this.registry = registry;
        this.scope = scope;
        this.watcherFactory = watcherFactory;
        org.treblereel.mcp.index.SourceOverlay.use(
                org.treblereel.mcp.mcp.semantic.JavaSemanticQueries.sourceCompiler());
    }

    void start() {
        timer.scheduleWithFixedDelay(this::tick, 100, 100, TimeUnit.MILLISECONDS);
        reconcile();
        for (State state : states.values()) state.awaitInitial();
    }

    List<String> projectNames() {
        return projects == null
                ? List.of()
                : projects.projects().stream().map(ProjectScope.Project::name).toList();
    }

    private synchronized void reconcile() {
        if (closed) return;
        var snapshot = scope.snapshot();
        if (closed) return;
        if (!integrationsUpgraded) {
            registry.upgradeProjectIntegrations();
            integrationsUpgraded = true;
        }
        registry.expectProjects(snapshot.projects().size());
        discovered = snapshot;
        Set<Path> retained = new HashSet<>();
        for (var project : snapshot.projects()) {
            retained.add(project.root());
            State current = states.get(project.root());
            if (current != null && current.project.equals(project)) continue;
            // Observing a project reads Git metadata and its layout: done outside the map, and a
            // project
            // that cannot be observed reports its own issue instead of stopping the rest of the
            // workspace.
            State next;
            try {
                next = new State(project);
            } catch (RuntimeException failure) {
                if (current != null && states.remove(project.root(), current)) current.close();
                String message = ProjectRegistry.safeMessage(failure);
                if (!Objects.equals(message, stateFailures.put(project.root(), message)))
                    QuillLog.info("Cannot observe " + project.name() + ": " + message);
                continue;
            }
            stateFailures.remove(project.root());
            State previous = states.put(project.root(), next);
            if (previous != null) previous.close();
        }
        stateFailures.keySet().retainAll(retained);
        boolean removed = false;
        for (var entry : states.entrySet()) {
            if (!retained.contains(entry.getKey())
                    && states.remove(entry.getKey(), entry.getValue())) {
                entry.getValue().close();
                removed = true;
            }
        }
        if (removed) registry.retireRemoved(retained);
        projects = snapshot;
    }

    private void tick() {
        if (closed) return;
        try {
            if (System.nanoTime() >= nextReconcile) {
                nextReconcile = System.nanoTime() + TimeUnit.SECONDS.toNanos(1);
                reconcile();
            }
            states.values().forEach(State::tick);
            if (!waiters.isEmpty()) signalWaiters();
        } catch (Throwable failure) {
            // An escaping throwable would cancel the fixed-delay task for good and leave every
            // project pending.
            QuillLog.info("Project observation failed: " + ProjectRegistry.safeMessage(failure));
            states.values().forEach(State::changed);
        }
    }

    ProjectRegistry.Resolution resolve(String selector) {
        if (closed) throw new IllegalStateException("Project registry is closed");
        var snapshot = projects;
        if (snapshot == null) {
            Path root =
                    scope instanceof WorkspaceProjectScope workspace
                            ? workspace.root()
                            : Path.of(System.getProperty("user.dir")).toAbsolutePath().normalize();
            var issue =
                    new ProjectRegistry.ProjectIssue(
                                    selector == null ? "server" : selector,
                                    root,
                                    "refresh_pending",
                                    null,
                                    startupFailure == null
                                            ? "Discovering projects and preparing indexes"
                                            : "Project preparation will retry: " + startupFailure,
                                    "Retry the same query after preparation; do not start another build",
                                    false)
                            .readiness(
                                    startupFailure == null
                                            ? ProjectRegistry.ReadinessReason
                                                    .INPUT_PREPARATION_RUNNING
                                            : ProjectRegistry.ReadinessReason
                                                    .PREPARATION_RETRY_SCHEDULED,
                                    startupFailure == null
                                            ? "discovering_projects"
                                            : "retry_scheduled",
                                    TimeUnit.NANOSECONDS.toMillis(
                                            System.nanoTime() - startupStarted),
                                    1000L,
                                    false);
            return new ProjectRegistry.Resolution(
                    List.of(), List.of(issue.legacyMessage()), List.of(issue));
        }
        List<ProjectRegistry.ProjectEntry> entries = new ArrayList<>();
        List<String> errors = new ArrayList<>(snapshot.diagnostics());
        List<ProjectRegistry.ProjectIssue> issues = new ArrayList<>();
        // Name and path selection use the already reconciled scope; coordinate aliases are
        // resolved by the workspace catalog during background reconciliation.
        var chosen = select(snapshot, selector);
        for (var project : chosen) {
            String failure =
                    states.containsKey(project.root()) ? null : stateFailures.get(project.root());
            if (failure == null) continue;
            var issue =
                    new ProjectRegistry.ProjectIssue(
                                    project.name(),
                                    project.root(),
                                    "index_unavailable",
                                    null,
                                    "Project cannot be observed: " + failure,
                                    "Observation will retry automatically; no build is required",
                                    false)
                            .readiness(
                                    ProjectRegistry.ReadinessReason.PREPARATION_RETRY_SCHEDULED,
                                    "observing_project",
                                    TimeUnit.NANOSECONDS.toMillis(
                                            System.nanoTime() - startupStarted),
                                    1000L,
                                    org.treblereel.mcp.index.ProjectIndexStore.findBestAvailableDb(
                                                    project.root())
                                            != null);
            errors.add(issue.legacyMessage());
            issues.add(issue);
        }
        var selected =
                chosen.stream().map(p -> states.get(p.root())).filter(Objects::nonNull).toList();
        var barriers = new HashMap<State, CompletableFuture<Void>>();
        for (State state : selected) {
            state.checkControls();
            if (!state.leading) state.exchangeWorktreeAnnouncements();
            if (state.current() && state.events.active())
                barriers.put(
                        state,
                        CompletableFuture.supplyAsync(state.events::awaitDelivery, workers)
                                .thenCompose(barrier -> barrier));
        }
        try {
            CompletableFuture.allOf(barriers.values().toArray(CompletableFuture[]::new))
                    .get(READ_BARRIER_SECONDS, TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Input observation interrupted", interrupted);
        } catch (ExecutionException | TimeoutException unavailable) {
            // This read cannot prove freshness for projects whose own barriers did not arrive.
            barriers.forEach(
                    (state, barrier) -> {
                        if (!barrier.isDone() || barrier.isCompletedExceptionally())
                            state.changed();
                    });
        }
        for (State state : selected) {
            if (state == null) continue;
            state.checkControls();
            var result = state.result();
            entries.addAll(result.projects());
            errors.addAll(result.errors());
            issues.addAll(result.issues());
        }
        return new ProjectRegistry.Resolution(entries, errors, issues);
    }

    List<ProjectScope.Project> selectedProjects(String selector) {
        return projects == null ? List.of() : select(projects, selector);
    }

    private volatile Map<String, Set<Path>> coordinates = Map.of();

    private List<ProjectScope.Project> select(ProjectScope.Snapshot snapshot, String selector) {
        if (selector != null && selector.contains(":")) {
            Set<Path> roots = coordinates.get(selector);
            if (roots != null)
                return snapshot.projects().stream().filter(p -> roots.contains(p.root())).toList();
        }
        if (scope instanceof WorkspaceProjectScope && selector != null && selector.contains(":"))
            return List.of();
        return scope.select(snapshot, selector);
    }

    private final class State implements AutoCloseable {
        final ProjectScope.Project project;
        final Path git;
        final Path watchRoot;
        final Set<Path> contentRoots;

        /**
         * What a build writes, which a project's ignore file usually lists, and the modules leading
         * to it.
         */
        private final Set<Path> buildOutputs = new HashSet<>(), modules = new HashSet<>();

        /**
         * The same, for lookups by a path's ancestors: the watcher asks about every directory and
         * file it walks, and comparing each with every module and output cost caseflows (637
         * modules, 1,228 outputs) over 90 s before the server could answer (2026-11-27).
         */
        private final Set<Path> outputRoots = new HashSet<>(),
                outputAncestors = new HashSet<>(),
                moduleAncestors = new HashSet<>();

        private final List<Path> gitRootsDeepestFirst;

        private final org.treblereel.mcp.core.IgnoredTrees ignoredTrees;
        final Set<Path> gitRoots;
        final KotlinDirectoryWatcher events;
        final AtomicLong revision = new AtomicLong();

        /** Preparations run for this project, for diagnostics and tests. */
        final AtomicLong preparations = new AtomicLong();

        volatile Map<Path, Object> controls;
        volatile boolean stopped;
        private CompletableFuture<Void> preparing;

        /**
         * The worker running {@link #preparing}: cancelling the future alone would not interrupt
         * it.
         */
        private Future<?> preparingTask;

        private ProjectRegistry.Resolution ready;
        private ProjectRegistry.ProjectEntry lastPrepared, fallback;
        private String fallbackCode;
        private long preparedRevision = -1, changedAt, retryAt;
        private long worktreeRevision, preparedWorktreeRevision = -1;

        /** The leader's last worktree announcement: its token, or what a follower last read. */
        private long announcedWorktree = -1;

        private boolean announcedTrusted;
        private String followedWorktree;
        private Object followedStamp;
        private volatile boolean followerTrusted;
        private String announcedGeneration;
        private volatile String stage = "queued";

        /** A marked Maven build is still writing outputs; preparation waits for its result. */
        private volatile boolean buildRunning;

        final BackgroundLeadership leadership;

        /**
         * This server does the project's background work; followers only re-prepare on
         * announcements.
         */
        private volatile boolean leading;

        private Set<Path> watchedRoots = Set.of();
        private long nextLeadershipCheck;
        private long nextControlCheck;
        private long preparingStarted, preparingRevision;
        private long retryDelay = TimeUnit.SECONDS.toNanos(1);

        State(ProjectScope.Project project) {
            this.project = project;
            var gitDirectory =
                    new org.eclipse.jgit.storage.file.FileRepositoryBuilder()
                            .findGitDir(project.root().toFile())
                            .getGitDir();
            Path canonical = project.root().toAbsolutePath().normalize();
            try {
                canonical = canonical.toRealPath();
            } catch (IOException unavailable) {
            }
            watchRoot = canonical;
            try {
                git = gitDirectory == null ? null : gitDirectory.toPath().toRealPath();
            } catch (IOException failure) {
                throw new IllegalStateException("Cannot observe Git metadata", failure);
            }
            events = new KotlinDirectoryWatcher(watcherFactory, this::observed, this::changed);
            var inputs = new HashSet<Path>();
            inputs.add(watchRoot);
            try {
                var layout =
                        org.treblereel.mcp.index.ProjectLayout.discoverClassesDirs(
                                project.root(), false);
                var paths = new ArrayList<>(layout.moduleDirectories());
                layout.outputs().forEach(output -> paths.add(output.directory()));
                for (Path path : paths) if (Files.isDirectory(path)) inputs.add(path.toRealPath());
                for (Path module : layout.moduleDirectories())
                    if (Files.isDirectory(module)) modules.add(module.toRealPath());
                for (var output : layout.outputs())
                    if (Files.isDirectory(output.directory()))
                        buildOutputs.add(output.directory().toRealPath());
            } catch (IOException | RuntimeException unavailable) {
                QuillLog.swallowed(unavailable); /* Resolution reports invalid layouts. */
            }
            var minimal = new ArrayList<Path>();
            inputs.stream()
                    .sorted(Comparator.comparingInt(Path::getNameCount))
                    .forEach(
                            path -> {
                                if (minimal.stream().noneMatch(path::startsWith)) minimal.add(path);
                            });
            contentRoots = Set.copyOf(minimal);
            ignoredTrees = org.treblereel.mcp.core.IgnoredTrees.of(watchRoot);
            var repositories = new HashSet<Path>();
            if (git != null) {
                repositories.add(git);
                try {
                    Path common =
                            git.resolve(Files.readString(git.resolve("commondir")).strip())
                                    .normalize()
                                    .toRealPath();
                    repositories.add(common);
                } catch (IOException ignored) {
                }
            }
            gitRoots = Set.copyOf(repositories);
            gitRootsDeepestFirst =
                    gitRoots.stream()
                            .sorted(Comparator.comparingInt(Path::getNameCount).reversed())
                            .toList();
            outputRoots.addAll(buildOutputs);
            for (var bases : List.of(modules, contentRoots))
                for (Path base : bases) {
                    outputRoots.add(base.resolve("target"));
                    outputRoots.add(base.resolve("build"));
                }
            for (Path output : buildOutputs)
                for (Path at = output; at != null; at = at.getParent()) outputAncestors.add(at);
            for (Path module : modules)
                for (Path at = module; at != null; at = at.getParent()) moduleAncestors.add(at);
            var roots = new HashSet<>(contentRoots);
            roots.addAll(gitRoots);
            watchedRoots = Set.copyOf(roots);
            leadership = new BackgroundLeadership(project.root());
            leading = leadership.tryLead();
            registry.backgroundRole(project.root(), leading);
            if (leading) events.configure(roots, this::relevant);
            else
                QuillLog.info(
                        "Another Quill server leads background work for "
                                + project.name()
                                + "; this one serves queries from its published index");
            controls = controls(project.root(), git, !leading);
            try {
                schedule();
            } catch (RuntimeException | Error failure) {
                events.close();
                leadership.close();
                throw failure;
            }
        }

        boolean relevant(Path path) {
            for (Path repository : gitRoots) if (repository.startsWith(path)) return true;
            for (Path repository : gitRootsDeepestFirst) {
                if (!path.startsWith(repository)) continue;
                String relative = repository.relativize(path).toString().replace('\\', '/');
                return relative.equals("HEAD")
                        || relative.equals("index")
                        || relative.equals("packed-refs")
                        || relative.equals("config")
                        || relative.equals("refs")
                        || relative.startsWith("refs/");
            }
            Path owner =
                    contentRoots.stream()
                            .filter(path::startsWith)
                            .min(Comparator.comparingInt(Path::getNameCount))
                            .orElse(null);
            if (owner == null) return false;
            String relative = owner.relativize(path).toString().replace('\\', '/');
            if (relative.isEmpty()) return true;
            if (relative.equals(".quill")) return true;
            if (relative.startsWith(".quill/"))
                return relative.equals(".quill/refs.json")
                        || relative.equals(".quill/build-state.json")
                        || relative.startsWith(".quill/build-events");
            for (String segment : List.of(".git", ".gradle", "node_modules"))
                if (relative.equals(segment)
                        || relative.startsWith(segment + "/")
                        || relative.contains("/" + segment + "/")) return false;
            boolean underOutput = underBuildDirectory(path);
            // Watching a path the ignore file lists is harmless, missing a build output is not: by
            // name here.
            boolean buildPath =
                    underOutput
                            || relative.startsWith("target/")
                            || relative.contains("/target/")
                            || relative.equals("target")
                            || relative.startsWith("build/")
                            || relative.contains("/build/")
                            || relative.equals("build")
                            || moduleAncestors.contains(path)
                            || outputAncestors.contains(path);
            if (!buildPath && ignoredTrees.ignored(path)) return false;
            if (Files.isDirectory(path) || !Files.exists(path)) return true;
            String name = path.getFileName().toString();
            // Quill's own record of the last resolved classpath, written while indexing; not a
            // build input.
            if (name.equals("quill-classpath.sha256")) return false;
            return !underOutput
                    || name.endsWith(".java")
                    || name.endsWith(".kt")
                    || name.endsWith(".class")
                    || name.startsWith("quill-");
        }

        /**
         * A build's output tree: a discovered output directory, or {@code target}/{@code build}
         * directly under a module or content root. A source package that happens to be named {@code
         * build} is not one.
         */
        private boolean underBuildDirectory(Path path) {
            for (Path at = path; at != null; at = at.getParent())
                if (outputRoots.contains(at)) return true;
            return false;
        }

        void observed(Path path) {
            if (path != null && path.startsWith(watchRoot)) {
                String relative = watchRoot.relativize(path).toString().replace('\\', '/');
                if (!relative.startsWith(".git/")
                        && !relative.startsWith(".quill/")
                        && !Files.isDirectory(path)
                        && !WorktreeInspector.isIndexInputPath(relative)
                        && !path.getFileName().toString().startsWith("quill-")) {
                    synchronized (this) {
                        worktreeRevision++;
                        unpinWorktree();
                    }
                    return;
                }
            }
            if (ownPublication(path)) return;
            changed();
        }

        /** This server's own publication rewrote refs.json; it is no change to prepare for. */
        private boolean ownPublication(Path path) {
            return path.endsWith(Path.of(".quill", "refs.json"))
                    && org.treblereel.mcp.index.ProjectIndexStore.refsWrittenHere(path);
        }

        /** Called with this state's lock held, on every change the snapshot may not reflect. */
        private void unpinWorktree() {
            WorktreeSnapshotCache.shared().invalidate(project.root());
        }

        /**
         * A leader tells followers each time its watcher reported a worktree change, at most once
         * per tick; a follower treats a new announcement as a worktree change of its own.
         */
        void exchangeWorktreeAnnouncements() {
            if (leading) {
                boolean trusted = events.active();
                long token;
                synchronized (this) {
                    token = revision.get() + worktreeRevision;
                    if (token == announcedWorktree && trusted == announcedTrusted) return;
                    if (!trusted) unpinWorktree();
                    announcedWorktree = token;
                    announcedTrusted = trusted;
                }
                leadership.announceWorktree(token, trusted);
                return;
            }
            // One stat per tick; the file is read only when it changed.
            Object stamp;
            try {
                var attributes =
                        Files.readAttributes(
                                project.root().resolve(BackgroundLeadership.WORKTREE),
                                java.nio.file.attribute.BasicFileAttributes.class);
                stamp =
                        java.util.List.of(
                                attributes.lastModifiedTime(),
                                attributes.size(),
                                String.valueOf(attributes.fileKey()));
            } catch (IOException | RuntimeException absent) {
                stamp = "absent";
            }
            // A leader that exits stops writing; this server takes over within a second and unpins
            // then.
            if (stamp.equals(followedStamp)) return;
            followedStamp = stamp;
            String announcement = BackgroundLeadership.worktreeAnnouncement(project.root());
            boolean trusted = BackgroundLeadership.trusted(announcement);
            synchronized (this) {
                if (java.util.Objects.equals(announcement, followedWorktree)
                        && trusted == followerTrusted) return;
                followedWorktree = announcement;
                followerTrusted = trusted;
                worktreeRevision++;
                unpinWorktree();
            }
        }

        synchronized void changed() {
            if (stopped) return;
            unpinWorktree();
            revision.incrementAndGet();
            changedAt = System.nanoTime();
            retryAt = 0;
            retryDelay = TimeUnit.SECONDS.toNanos(1);
        }

        void checkControls() {
            Map<Path, Object> next = controls(project.root(), git, !leading);
            if (!next.equals(controls)) {
                Path refs = project.root().resolve(".quill/refs.json");
                boolean onlyOwnPublication =
                        controls != null
                                && next.keySet().stream()
                                        .filter(
                                                file ->
                                                        !Objects.equals(
                                                                next.get(file), controls.get(file)))
                                        .allMatch(file -> file.equals(refs))
                                && ownPublication(refs);
                controls = next;
                if (!onlyOwnPublication) changed();
            }
            ProjectRegistry.ProjectEntry active;
            synchronized (this) {
                active =
                        current() && !ready.projects().isEmpty()
                                ? ready.projects().getFirst()
                                : null;
            }
            if (active != null && !active.generation().matches(active.generation().path()))
                changed();
        }

        /** Takes over when the leading server exits, and steps down if a leader appears. */
        private void checkLeadership() {
            if (System.nanoTime() < nextLeadershipCheck) return;
            nextLeadershipCheck = System.nanoTime() + TimeUnit.SECONDS.toNanos(1);
            boolean now = leadership.tryLead();
            if (now == leading) return;
            leading = now;
            synchronized (this) {
                unpinWorktree();
            }
            registry.backgroundRole(project.root(), now);
            controls = controls(project.root(), git, !now);
            if (now) {
                QuillLog.info("Took over background work for " + project.name());
                events.configure(watchedRoots, this::relevant);
            } else {
                events.configure(Set.of(), path -> false);
            }
            changed();
        }

        void tick() {
            if (stopped) return;
            checkLeadership();
            // Requests check controls and the leader's worktree announcement themselves before
            // answering, so the background polls them once a second; only a leader whose watcher
            // is down keeps every tick. A follower at 100 ms cost a workspace server of 33
            // projects thousands of stats a second while idle (2026-11-21).
            long now = System.nanoTime();
            boolean poll = leading && !events.active() || now >= nextControlCheck;
            if (poll) {
                nextControlCheck = now + CONTROL_POLL_NANOS;
                checkControls();
            }
            if (leading) {
                events.checkHealth();
                if (!events.active() && events.recover()) changed();
            }
            // A leader compares counters in memory; a follower reads a file.
            if (leading || poll) exchangeWorktreeAnnouncements();
            synchronized (this) {
                // A follower does not poll a refresh it does not run; the leader's announcement
                // wakes it.
                // A refresh runs elsewhere: prepare when it ends, neither on every tick nor on
                // every retry (caseflows, 2026-11-27: 265 preparations in a minute of one refresh,
                // then one a second).
                boolean refreshing =
                        ready != null
                                && ready.issues().stream()
                                        .anyMatch(i -> i.code().equals("refresh_pending"))
                                && registry.refreshRunning(project.root());
                if (preparing == null
                        && (ready == null
                                || preparedRevision != revision.get()
                                || !refreshing
                                        && (leading
                                                        && ready.issues().stream()
                                                                .anyMatch(
                                                                        i ->
                                                                                i.code()
                                                                                        .equals(
                                                                                                "refresh_pending"))
                                                || ready.projects().isEmpty()
                                                        && System.nanoTime() >= retryAt))) {
                    // With a generation to serve, outputs a running build is still writing are
                    // checked once it ends.
                    buildRunning = lastPrepared != null && RunningBuilds.running(project.root());
                    if (!buildRunning
                            && System.nanoTime() - changedAt >= TimeUnit.MILLISECONDS.toNanos(100))
                        schedule();
                } else if (preparing == null
                        && current()
                        && !ready.projects().isEmpty()
                        && preparedWorktreeRevision != worktreeRevision) {
                    schedule(false);
                }
            }
        }

        synchronized void schedule() {
            schedule(true);
        }

        synchronized void schedule(boolean inputsChanged) {
            if (closed || stopped || preparing != null) return;
            long version = revision.get(), worktreeVersion = worktreeRevision;
            var completion = new CompletableFuture<Void>();
            preparing = completion;
            preparingStarted = System.nanoTime();
            preparingRevision = version;
            preparingTask =
                    workers.submit(
                            () -> {
                                // With the debug capture on: which preparations ran, why and for
                                // how long (caseflows: several Quill processes held most cores).
                                var trace =
                                        org.treblereel.mcp.diagnostics.DebugTrace.start(
                                                "index_preparation");
                                trace.event(
                                        "preparation_started",
                                        java.util.Map.of(
                                                "project",
                                                project.name(),
                                                "inputs_changed",
                                                inputsChanged));
                                try {
                                    // Each tree is walked once per preparation.
                                    org.treblereel.mcp.core.ContentHashes.withinPreparation(
                                            () ->
                                                    org.treblereel.mcp.index.ProjectIndexStore
                                                            .publishingAsServer(
                                                                    () ->
                                                                            prepare(
                                                                                    version,
                                                                                    worktreeVersion,
                                                                                    inputsChanged)));
                                    if (trace.enabled())
                                        trace.event("preparation_outcome", outcome(version));
                                    completion.complete(null);
                                } catch (Throwable failure) {
                                    trace.event(
                                            "preparation_failed",
                                            java.util.Map.of(
                                                    "error_type",
                                                    failure.getClass().getSimpleName(),
                                                    "stage",
                                                    String.valueOf(stage)));
                                    synchronized (this) {
                                        if (!stopped && revision.get() == version) {
                                            var issue =
                                                    new ProjectRegistry.ProjectIssue(
                                                                    project.name(),
                                                                    project.root(),
                                                                    "index_unavailable",
                                                                    null,
                                                                    "Input preparation failed: "
                                                                            + ProjectRegistry
                                                                                    .safeMessage(
                                                                                            failure),
                                                                    "Preparation will retry automatically; no build is required",
                                                                    false)
                                                            .readiness(
                                                                    ProjectRegistry.ReadinessReason
                                                                            .PREPARATION_RETRY_SCHEDULED,
                                                                    stage,
                                                                    TimeUnit.NANOSECONDS.toMillis(
                                                                            System.nanoTime()
                                                                                    - preparingStarted),
                                                                    TimeUnit.NANOSECONDS.toMillis(
                                                                            retryDelay),
                                                                    org.treblereel.mcp.index
                                                                                    .ProjectIndexStore
                                                                                    .findBestAvailableDb(
                                                                                            project
                                                                                                    .root())
                                                                            != null);
                                            ready =
                                                    new ProjectRegistry.Resolution(
                                                            List.of(),
                                                            List.of(issue.legacyMessage()),
                                                            List.of(issue));
                                            if (lastPrepared != null)
                                                registry.retireSuperseded(lastPrepared);
                                            preparedRevision = version;
                                            retryAt = System.nanoTime() + retryDelay;
                                            retryDelay =
                                                    Math.min(
                                                            TimeUnit.SECONDS.toNanos(30),
                                                            retryDelay * 2);
                                        }
                                    }
                                    QuillLog.info(
                                            "Preparation failed for "
                                                    + project.name()
                                                    + ": "
                                                    + failure);
                                    completion.completeExceptionally(failure);
                                } finally {
                                    trace.close();
                                    synchronized (this) {
                                        preparing = null;
                                        notifyAll();
                                    }
                                    signalWaiters();
                                }
                            });
        }

        /**
         * What a preparation ended with: whether it serves a generation, which one, and the
         * readiness issues it reports, so a stale index can be told from a missing build.
         */
        private synchronized Map<String, Object> outcome(long version) {
            var fields = new LinkedHashMap<String, Object>();
            boolean superseded = revision.get() != version;
            boolean published = !superseded && ready != null && !ready.projects().isEmpty();
            fields.put("published", published);
            fields.put("superseded", superseded);
            if (lastPrepared != null)
                fields.put("generation", lastPrepared.observations().freshness().indexId());
            fields.put(
                    "issues",
                    ready == null
                            ? List.of()
                            : ready.issues().stream()
                                    .map(ProjectRegistry.ProjectIssue::code)
                                    .distinct()
                                    .sorted()
                                    .toList());
            return fields;
        }

        void prepare(long version, long worktreeVersion, boolean inputsChanged) {
            preparations.incrementAndGet();
            ProjectRegistry.Resolution result;
            boolean acquired = false;
            // Hashes other Quill processes saved for this project spare re-reading unchanged files.
            org.treblereel.mcp.core.ContentHashes.load(project.root());
            try {
                stage = "waiting_preparation_slot";
                slots.acquire();
                acquired = true;
                stage =
                        inputsChanged
                                ? "resolving_index_and_build_events"
                                : "refreshing_worktree_status";
                if (inputsChanged) registry.invalidateReadiness(project.root());
                result = inputsChanged ? registry.resolveUnprepared(project.name(), true) : ready;
                if (lastPrepared != null
                        && result.issues().stream()
                                .anyMatch(
                                        i ->
                                                i.code().equals("refresh_pending")
                                                        || i.code().equals("index_refresh_failed")))
                    result =
                            new ProjectRegistry.Resolution(
                                    List.of(), result.errors(), result.issues());
                if (inputsChanged
                        && leading
                        && !result.projects().isEmpty()
                        && result.issues().stream()
                                .allMatch(issue -> issue.code().equals("build_required"))) {
                    var entry = result.projects().getFirst();
                    String indexed =
                            entry.read(reader -> reader.index.getMetadata().get("last_commit"));
                    String head = GitAnalyzer.resolveHead(entry.root());
                    if (head != null && !head.equals(indexed)) {
                        offerPublished(entry);
                        stage = "refreshing_commit_index";
                        if (ProjectUpdater.updateAfterCommit(entry.root())) {
                            registry.invalidateReadiness(entry.root());
                            result = registry.resolveUnprepared(project.name(), true);
                        }
                    }
                    // A merge nobody built here: Quill compiles the changed sources itself.
                    if (!result.projects().isEmpty()
                            && !RunningBuilds.running(entry.root())) {
                        var current = result.projects().getFirst();
                        var changed =
                                UsageCoverage.changedSources(
                                        current.read(reader -> reader.index.getMetadata()));
                        if (changed != null && !changed.isEmpty()) offerPublished(current);
                        stage = "refreshing_source_overlay";
                        if (changed != null
                                && !changed.isEmpty()
                                && ProjectUpdater.updateFromSources(current.root(), changed)) {
                            registry.invalidateReadiness(current.root());
                            result = registry.resolveUnprepared(project.name(), true);
                        }
                    }
                }
                List<ProjectRegistry.ProjectEntry> prepared = new ArrayList<>();
                for (var entry : result.projects()) {
                    var previous =
                            lastPrepared != null && lastPrepared.generation() == entry.generation()
                                    ? lastPrepared
                                    : null;
                    stage =
                            inputsChanged
                                    ? "capturing_input_evidence"
                                    : "refreshing_worktree_status";
                    // A follower relies on the leader's watcher, which announces every change it
                    // prepares.
                    var observations =
                            inputsChanged
                                    ? capture(
                                            entry,
                                            previous == null ? null : previous.observations(),
                                            events.active() || !leading)
                                    : captureWorktree(entry);
                    prepared.add(
                            new ProjectRegistry.ProjectEntry(
                                    entry.name(), entry.root(), entry.generation(), observations));
                }
                result =
                        new ProjectRegistry.Resolution(
                                prepared,
                                result.errors(),
                                result.issues().stream()
                                        .map(
                                                issue ->
                                                        issue.code().equals("index_refresh_failed")
                                                                ? issue.readiness(
                                                                        issue.reason(),
                                                                        issue.stage(),
                                                                        issue.elapsedMs(),
                                                                        TimeUnit.NANOSECONDS
                                                                                .toMillis(
                                                                                        retryDelay),
                                                                        issue
                                                                                .previousGenerationAvailable())
                                                                : issue)
                                        .toList());
                if (scope instanceof WorkspaceProjectScope workspace) {
                    // The scope's last discovery: walking the workspace again cost 70-200 ms per
                    // preparation on casehub.
                    var catalog =
                            WorkspaceCoordinateCatalog.discover(
                                    workspace.manifest(), workspace.discovery());
                    Map<String, Set<Path>> aliases = new HashMap<>();
                    catalog.modulesByGa()
                            .forEach(
                                    (ga, modules) ->
                                            aliases.put(
                                                    ga,
                                                    modules.stream()
                                                            .map(
                                                                    module ->
                                                                            discovered
                                                                                    .projects()
                                                                                    .stream()
                                                                                    .filter(
                                                                                            p ->
                                                                                                    p.name()
                                                                                                            .equals(
                                                                                                                    module
                                                                                                                            .repository()))
                                                                                    .map(
                                                                                            ProjectScope
                                                                                                            .Project
                                                                                                    ::root)
                                                                                    .findFirst()
                                                                                    .orElse(null))
                                                            .filter(Objects::nonNull)
                                                            .collect(
                                                                    java.util.stream.Collectors
                                                                            .toUnmodifiableSet())));
                    coordinates = Map.copyOf(aliases);
                }
                // Deliver edits that raced capture before publishing, without holding a preparation
                // slot.
                slots.release();
                acquired = false;
                if (events.active()) {
                    stage = "waiting_input_event_delivery";
                    try {
                        CompletableFuture.supplyAsync(events::awaitDelivery, workers)
                                .thenCompose(barrier -> barrier)
                                .get(
                                        KotlinDirectoryWatcher.DELIVERY_TIMEOUT_NANOS,
                                        TimeUnit.NANOSECONDS);
                    } catch (ExecutionException | TimeoutException unavailable) {
                        changed();
                    }
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Input preparation interrupted", interrupted);
            } finally {
                if (acquired) slots.release();
            }
            org.treblereel.mcp.core.ContentHashes.save(project.root());
            // The walk this preparation took, still cached; any change since then fails the pin
            // below.
            var captured =
                    result.projects().isEmpty()
                            ? null
                            : WorktreeSnapshotCache.shared().get(project.root());
            synchronized (this) {
                if (!stopped && lastPrepared == null && !result.projects().isEmpty())
                    lastPrepared = result.projects().getFirst();
                if (!stopped && revision.get() == version) {
                    // Nothing changed since this preparation walked the worktree: its snapshot
                    // serves
                    // queries until the watcher or the leader reports a change.
                    if (worktreeRevision == worktreeVersion
                            && captured != null
                            && !result.projects().isEmpty()
                            && (leading ? events.active() : followerTrusted))
                        WorktreeSnapshotCache.shared().pin(project.root(), captured);
                    ready = result;
                    if (result.issues().stream()
                            .anyMatch(
                                    i ->
                                            i.code().equals("refresh_pending")
                                                    || i.code().equals("index_refresh_failed")))
                        ready =
                                new ProjectRegistry.Resolution(
                                        List.of(), result.errors(), result.issues());
                    preparedRevision = version;
                    preparedWorktreeRevision = worktreeVersion;
                    if (inputsChanged && leading) leadership.announcePrepared();
                    if (!result.projects().isEmpty()) {
                        lastPrepared = result.projects().getFirst();
                        fallback = null;
                        String id =
                                result.projects()
                                        .getFirst()
                                        .observations()
                                        .metadata()
                                        .get("index_id");
                        if (!Objects.equals(id, announcedGeneration)) {
                            announcedGeneration = id;
                            QuillLog.info("Prepared " + project.name() + " generation " + id);
                        }
                    }
                    retryAt = System.nanoTime() + retryDelay;
                    if (result.projects().isEmpty()
                            && result.issues().stream()
                                    .noneMatch(i -> i.code().equals("refresh_pending")))
                        retryDelay = Math.min(TimeUnit.SECONDS.toNanos(30), retryDelay * 2);
                    // Without a build file nothing but a build file appearing changes the answer,
                    // and
                    // the controls stat the project's own build files: no timed retries.
                    if (result.projects().isEmpty()
                            && !result.issues().isEmpty()
                            && result.issues().stream()
                                    .allMatch(i -> i.code().equals("unsupported_project")))
                        retryAt = Long.MAX_VALUE;
                }
                if (!stopped && lastPrepared != null) registry.retireSuperseded(lastPrepared);
            }
        }

        /**
         * Before a refresh that may take minutes, a server with nothing prepared yet serves the
         * published index in hand as the previous generation, so requests answer after the grace
         * instead of waiting out the refresh.
         */
        private void offerPublished(ProjectRegistry.ProjectEntry entry) {
            if (lastPrepared != null) return;
            stage = "capturing_input_evidence";
            var observations = capture(entry, null, events.active() || !leading);
            synchronized (this) {
                if (!stopped && lastPrepared == null)
                    lastPrepared =
                            new ProjectRegistry.ProjectEntry(
                                    entry.name(), entry.root(), entry.generation(), observations);
                notifyAll();
            }
        }

        synchronized void awaitInitial() {
            while (!stopped
                    && lastPrepared == null
                    && (ready == null || preparedRevision != revision.get())) {
                if (preparing == null) schedule();
                try {
                    wait(100);
                } catch (InterruptedException error) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("Preparation interrupted", error);
                }
            }
        }

        synchronized String waitStatus() {
            if (current()) return null;
            String doing =
                    preparing != null
                            ? stage
                                    + " for "
                                    + TimeUnit.NANOSECONDS.toSeconds(
                                            System.nanoTime() - preparingStarted)
                                    + " s"
                            : buildRunning ? "the running build" : "its turn to prepare";
            return project.name()
                    + ": "
                    + doing
                    + (leading ? "" : ", following another Quill server")
                    + (leading && !events.active() ? ", input watcher recovering" : "");
        }

        synchronized boolean current() {
            return ready != null
                    && !ready.projects().isEmpty()
                    && preparedRevision == revision.get();
        }

        synchronized ProjectRegistry.Resolution result() {
            if (ready != null && preparedRevision == revision.get()) {
                if (!ready.projects().isEmpty() || lastPrepared == null) return ready;
                return previousResult(ready);
            }
            boolean waitingForBuild = preparing == null && buildRunning;
            var reason =
                    leading && !events.active()
                            ? ProjectRegistry.ReadinessReason.INPUT_OBSERVATION_RECOVERING
                            : waitingForBuild
                                    ? ProjectRegistry.ReadinessReason.BUILD_RUNNING
                                    : preparing == null || stage.equals("waiting_preparation_slot")
                                            ? ProjectRegistry.ReadinessReason.PREPARATION_QUEUED
                                            : revision.get() != preparingRevision
                                                    ? ProjectRegistry.ReadinessReason
                                                            .INPUTS_CHANGING
                                                    : ProjectRegistry.ReadinessReason
                                                            .INPUT_PREPARATION_RUNNING;
            var issue =
                    new ProjectRegistry.ProjectIssue(
                                    project.name(),
                                    project.root(),
                                    "refresh_pending",
                                    null,
                                    "Input preparation: "
                                            + (waitingForBuild
                                                    ? "waiting for the running build"
                                                    : preparing == null ? "queued" : stage),
                                    "Retry the same query after preparation; do not narrow targets or start another build",
                                    false)
                            .readiness(
                                    reason,
                                    waitingForBuild
                                            ? "build_running"
                                            : preparing == null ? "queued" : stage,
                                    preparing == null
                                            ? 0L
                                            : TimeUnit.NANOSECONDS.toMillis(
                                                    System.nanoTime() - preparingStarted),
                                    1000L,
                                    lastPrepared != null
                                            || ready != null
                                                    && (!ready.projects().isEmpty()
                                                            || ready.issues().stream()
                                                                    .anyMatch(
                                                                            ProjectRegistry
                                                                                            .ProjectIssue
                                                                                    ::previousGenerationAvailable)));
            return previousResult(
                    new ProjectRegistry.Resolution(
                            List.of(), List.of(issue.legacyMessage()), List.of(issue)));
        }

        private ProjectRegistry.Resolution previousResult(ProjectRegistry.Resolution unavailable) {
            if (lastPrepared == null || unavailable.issues().isEmpty()) return unavailable;
            var issue = unavailable.issues().getFirst();
            if (fallback == null || !issue.code().equals(fallbackCode)) {
                var previous = lastPrepared.observations();
                var old = previous.freshness();
                var reasons = new LinkedHashSet<>(old.staleReasons());
                reasons.add("previous_generation");
                reasons.add(issue.code());
                var freshness =
                        new MetaEnvelope(
                                old.indexId(),
                                old.indexedAt(),
                                old.lastCommit(),
                                old.currentCommit(),
                                old.commitStale(),
                                old.worktreeDirty(),
                                old.worktreeChangedFiles(),
                                old.structuralChangedFiles(),
                                true,
                                List.copyOf(reasons),
                                true,
                                0,
                                0,
                                0);
                var sources = previous.sourceFreshness().deepCopy();
                ((ObjectNode) sources).put("state", "unknown");
                var compiled = previous.buildFreshness().deepCopy();
                ((ObjectNode) compiled).put("state", "unknown");
                var observations =
                        new ProjectReadSnapshot(
                                previous.metadata(),
                                previous.classes(),
                                sources,
                                compiled,
                                previous.worktree(),
                                freshness,
                                previous.structuralPaths(),
                                (modules, meta) -> {
                                    try {
                                        var build =
                                                (ObjectNode)
                                                        JSON.readTree(
                                                                previous.buildStatus()
                                                                        .apply(modules, meta));
                                        build.put("status", "refresh_pending")
                                                .put("reason", issue.reason().code())
                                                .put("action", issue.reason().action)
                                                .put(
                                                        "recommended_action",
                                                        issue.recommendedAction());
                                        return build.toString();
                                    } catch (IOException invalid) {
                                        throw new IllegalStateException(invalid);
                                    }
                                },
                                previous.verificationPlan());
                ProjectDependencyQueries.reuseSnapshot(previous, observations);
                fallback =
                        new ProjectRegistry.ProjectEntry(
                                lastPrepared.name(),
                                lastPrepared.root(),
                                lastPrepared.generation(),
                                observations);
                fallbackCode = issue.code();
            }
            return new ProjectRegistry.Resolution(
                    List.of(fallback), List.of(), unavailable.issues());
        }

        private ProjectReadSnapshot capture(
                ProjectRegistry.ProjectEntry entry, ProjectReadSnapshot previous, boolean trusted) {
            stage = "loading_type_graph";
            return entry.readWithGraph(
                    reader -> {
                        Map<String, String> metadata = reader.index.getMetadata();
                        var classes =
                                previous == null
                                        ? reader.symbols.findAllClasses()
                                        : previous.classes();
                        stage = "capturing_worktree";
                        var worktree = WorktreeSnapshotCache.shared().refresh(entry.root());
                        MetaEnvelope freshness =
                                MetaEnvelope.from(
                                        metadata,
                                        worktree.currentCommit(),
                                        worktree.structuralFingerprint(),
                                        worktree.structuralDirty(),
                                        worktree.dirty(),
                                        worktree.changes().size(),
                                        worktree.structuralChanges().size(),
                                        0,
                                        0);
                        stage = "checking_source_inputs";
                        var sources = UsageCoverage.sourceFreshness(metadata);
                        String indexedInputs = metadata.get("indexed_input_fingerprint");
                        boolean inputsChanged =
                                indexedInputs != null
                                        && !indexedInputs.equals(worktree.indexInputFingerprint());
                        if (!trusted
                                || inputsChanged
                                || !sources.path("state").asText().equals("matching")) {
                            var reasons = new ArrayList<>(freshness.staleReasons());
                            if (!trusted) reasons.add("input_watch_unavailable");
                            if (inputsChanged) reasons.add("indexed_inputs_changed");
                            if (sources.path("state").asText().equals("changed"))
                                reasons.add(
                                        sources.path("language_scope").asText().equals("jvm")
                                                ? "indexed_jvm_sources_changed"
                                                : "indexed_java_sources_changed");
                            else if (!sources.path("state").asText().equals("matching"))
                                reasons.add("source_snapshot_unavailable");
                            freshness =
                                    new MetaEnvelope(
                                            freshness.indexId(),
                                            freshness.indexedAt(),
                                            freshness.lastCommit(),
                                            freshness.currentCommit(),
                                            freshness.commitStale(),
                                            freshness.worktreeDirty(),
                                            freshness.worktreeChangedFiles(),
                                            freshness.structuralChangedFiles(),
                                            true,
                                            List.copyOf(reasons),
                                            true,
                                            0,
                                            0,
                                            0);
                        }
                        stage = "checking_build_inputs";
                        var build = BuildStatusInspector.capture(entry.root(), metadata, freshness);
                        stage = "checking_compiled_outputs";
                        var compiled = UsageCoverage.buildFreshness(build);
                        if (Boolean.TRUE.equals(build.fingerprintChanged())
                                || compiled.path("changed_after_index").asBoolean()
                                || compiled.path("state").asText().equals("unknown")) {
                            var reasons = new ArrayList<>(freshness.staleReasons());
                            reasons.add("compiled_snapshot_changed");
                            freshness =
                                    new MetaEnvelope(
                                            freshness.indexId(),
                                            freshness.indexedAt(),
                                            freshness.lastCommit(),
                                            freshness.currentCommit(),
                                            freshness.commitStale(),
                                            freshness.worktreeDirty(),
                                            freshness.worktreeChangedFiles(),
                                            freshness.structuralChangedFiles(),
                                            true,
                                            List.copyOf(reasons),
                                            true,
                                            0,
                                            0,
                                            0);
                        }
                        stage = "preparing_verification_plan";
                        var plan = VerificationPlanQueries.prepare(entry.root());
                        var result =
                                new ProjectReadSnapshot(
                                        metadata,
                                        classes,
                                        sources,
                                        compiled,
                                        WorktreeStatusQueries.capture(
                                                entry.root(), metadata, worktree),
                                        freshness,
                                        worktree.structuralChanges().stream()
                                                .map(WorktreeInspector.Change::projectPath)
                                                .toList(),
                                        build::inspect,
                                        plan,
                                        UsageCoverage.drift(metadata, build));
                        stage = "preparing_dependency_evidence";
                        ProjectDependencyQueries.prepareSnapshot(reader, entry.root(), result);
                        return result;
                    });
        }

        @Override
        public void close() {
            synchronized (this) {
                stopped = true;
                if (preparing != null) preparing.cancel(true);
                // A removed project's preparation stops at its next interruption point instead of
                // running to the end.
                if (preparingTask != null) preparingTask.cancel(true);
                notifyAll();
            }
            events.close();
            leadership.close();
        }
    }

    static ProjectReadSnapshot captureWorktree(ProjectRegistry.ProjectEntry entry) {
        var previous = entry.observations();
        var worktree = WorktreeSnapshotCache.shared().refresh(entry.root());
        var old = previous.freshness();
        var observed =
                MetaEnvelope.from(
                        previous.metadata(),
                        worktree.currentCommit(),
                        worktree.structuralFingerprint(),
                        worktree.structuralDirty(),
                        worktree.dirty(),
                        worktree.changes().size(),
                        worktree.structuralChanges().size(),
                        0,
                        0);
        var reasons = new LinkedHashSet<>(old.staleReasons());
        reasons.addAll(observed.staleReasons());
        String indexedInputs = previous.metadata().get("indexed_input_fingerprint");
        if (indexedInputs != null && !indexedInputs.equals(worktree.indexInputFingerprint()))
            reasons.add("indexed_inputs_changed");
        boolean stale = old.structureStale() || observed.structureStale() || !reasons.isEmpty();
        var freshness =
                new MetaEnvelope(
                        old.indexId(),
                        old.indexedAt(),
                        old.lastCommit(),
                        observed.currentCommit(),
                        old.commitStale() || observed.commitStale(),
                        worktree.dirty(),
                        worktree.changes().size(),
                        worktree.structuralChanges().size(),
                        stale,
                        List.copyOf(reasons),
                        stale,
                        0,
                        0,
                        0);
        var result =
                new ProjectReadSnapshot(
                        previous.metadata(),
                        previous.classes(),
                        previous.sourceFreshness(),
                        previous.buildFreshness(),
                        WorktreeStatusQueries.capture(entry.root(), previous.metadata(), worktree),
                        freshness,
                        previous.structuralPaths(),
                        previous.buildStatus(),
                        previous.verificationPlan(),
                        previous.drift());
        ProjectDependencyQueries.reuseSnapshot(previous, result);
        return result;
    }

    private record Stamp(Object identity, long size, Object modified, Object changed) {}

    private static Map<Path, Object> controls(Path root, Path git, boolean following) {
        List<Path> files =
                new ArrayList<>(
                        List.of(
                                root.resolve(".quill/refs.json"),
                                root.resolve(".quill/build-state.json"),
                                root.resolve(".quill/build-events")));
        // Only a follower watches the leader's announcements; the leader writes them.
        if (following) files.add(root.resolve(BackgroundLeadership.REVISION));
        if (git != null)
            files.addAll(
                    List.of(git.resolve("HEAD"), git.resolve("index"), git.resolve("packed-refs")));
        for (Path parent = root.getParent(); parent != null; parent = parent.getParent())
            files.add(parent.resolve("pom.xml"));
        // A project without one waits for a build file to appear instead of retrying on a timer.
        for (String build :
                List.of(
                        "pom.xml",
                        "build.gradle",
                        "build.gradle.kts",
                        "settings.gradle",
                        "settings.gradle.kts")) files.add(root.resolve(build));
        Map<Path, Object> result = new HashMap<>();
        for (Path file : files) {
            try {
                // One stat per file where the unix view exists; this runs on every tick and twice
                // per request.
                Map<String, Object> unix;
                try {
                    unix = Files.readAttributes(file, "unix:fileKey,size,lastModifiedTime,ctime");
                } catch (UnsupportedOperationException | IllegalArgumentException ignored) {
                    unix = null;
                }
                if (unix != null) {
                    result.put(
                            file,
                            new Stamp(
                                    unix.get("fileKey"),
                                    (Long) unix.get("size"),
                                    unix.get("lastModifiedTime"),
                                    unix.get("ctime")));
                } else {
                    var attr = Files.readAttributes(file, BasicFileAttributes.class);
                    result.put(
                            file,
                            new Stamp(
                                    attr.fileKey(),
                                    attr.size(),
                                    attr.lastModifiedTime(),
                                    attr.lastModifiedTime()));
                }
            } catch (IOException | SecurityException absent) {
                result.put(file, "unavailable");
            }
        }
        return Map.copyOf(result);
    }

    @Override
    public void close() {
        closed = true;
        signalWaiters();
        initial.cancel(true);
        timer.shutdownNow();
        workers.shutdownNow();
        synchronized (this) {
            states.values().forEach(State::close);
            states.clear();
        }
    }
}

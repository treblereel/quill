package org.treblereel.mcp.workspace;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.treblereel.mcp.diagnostics.QuillLog;

/** Dynamically reconciled project scope for an explicitly initialized workspace. */
public final class WorkspaceProjectScope implements ProjectScope {

    /** After a change, the workspace is rediscovered every second... */
    private static final long RECONCILE_INTERVAL_NANOS = Duration.ofSeconds(1).toNanos();

    /**
     * ...and each unchanged discovery doubles the wait up to this. One discovery of 41 repositories
     * costs about 58 ms of CPU, half of what an idle workspace server spent at one per second.
     */
    private static final long MAX_RECONCILE_INTERVAL_NANOS = Duration.ofSeconds(15).toNanos();

    private record State(
            Snapshot snapshot,
            WorkspaceDiscovery.Result discovery,
            long checkedAtNanos,
            long intervalNanos) {
        State(Snapshot snapshot, WorkspaceDiscovery.Result discovery, long checkedAtNanos) {
            this(snapshot, discovery, checkedAtNanos, RECONCILE_INTERVAL_NANOS);
        }

        String fingerprint() {
            return discovery.fingerprint();
        }
    }

    private final java.util.function.LongSupplier clock;
    private final java.util.function.Function<WorkspaceManifest, WorkspaceDiscovery.Result>
            discovery;

    private final WorkspaceManifest manifest;
    private final AtomicReference<State> state =
            new AtomicReference<>(
                    new State(
                            new Snapshot(0, List.of()),
                            new WorkspaceDiscovery.Result(List.of(), "", List.of()),
                            0));

    public WorkspaceProjectScope(Path workspaceRoot) {
        this(workspaceRoot, System::nanoTime, WorkspaceDiscovery::discover);
    }

    WorkspaceProjectScope(
            Path workspaceRoot,
            java.util.function.LongSupplier clock,
            java.util.function.Function<WorkspaceManifest, WorkspaceDiscovery.Result> discovery) {
        this.clock = clock;
        this.discovery = discovery;
        try {
            this.manifest = WorkspaceManifestStore.read(workspaceRoot);
        } catch (IOException failure) {
            throw new IllegalArgumentException(
                    "Could not read workspace manifest: " + failure.getMessage(), failure);
        }
        refresh();
    }

    @Override
    public Snapshot snapshot() {
        State current = state.get();
        if (clock.getAsLong() - current.checkedAtNanos() >= current.intervalNanos()) {
            reconcile(false);
        }
        return state.get().snapshot();
    }

    public Snapshot refresh() {
        return reconcile(true);
    }

    /** The repositories behind the current snapshot, found without walking the workspace again. */
    public WorkspaceDiscovery.Result discovery() {
        return state.get().discovery();
    }

    public Path root() {
        return manifest.root();
    }

    public WorkspaceManifest manifest() {
        return manifest;
    }

    @Override
    public List<Project> select(Snapshot snapshot, String selector) {
        if (selector == null || selector.isBlank()) return snapshot.projects();
        String value = selector.strip();
        List<Project> direct =
                snapshot.projects().stream()
                        .filter(
                                project ->
                                        project.name().equalsIgnoreCase(value)
                                                || relativeMatches(project.root(), value)
                                                || containsAbsolute(project.root(), value))
                        .toList();
        if (!direct.isEmpty() || !value.contains(":")) return direct;

        WorkspaceCoordinateCatalog.Result coordinates =
                WorkspaceCoordinateCatalog.discover(manifest);
        var providers = coordinates.modulesByGa().getOrDefault(value, List.of());
        var repositoryNames =
                providers.stream()
                        .map(WorkspaceCoordinateCatalog.Module::repository)
                        .collect(java.util.stream.Collectors.toSet());
        return snapshot.projects().stream()
                .filter(project -> repositoryNames.contains(project.name()))
                .toList();
    }

    private synchronized Snapshot reconcile(boolean force) {
        State previous = state.get();
        long now = clock.getAsLong();
        if (!force && now - previous.checkedAtNanos() < previous.intervalNanos()) {
            return previous.snapshot();
        }
        WorkspaceDiscovery.Result discovery = this.discovery.apply(manifest);
        if (discovery.fingerprint().equals(previous.fingerprint())
                && discovery.diagnostics().equals(previous.snapshot().diagnostics())) {
            state.set(
                    new State(
                            previous.snapshot(),
                            discovery,
                            now,
                            Math.min(MAX_RECONCILE_INTERVAL_NANOS, previous.intervalNanos() * 2)));
            return previous.snapshot();
        }
        List<Project> projects =
                discovery.repositories().stream()
                        .map(repository -> new Project(repository.name(), repository.root()))
                        .toList();
        long revision = previous.snapshot().revision() + 1;
        Snapshot snapshot = new Snapshot(revision, projects, discovery.diagnostics());
        state.set(new State(snapshot, discovery, now));
        return snapshot;
    }

    private String relative(Path projectRoot) {
        return normalize(manifest.root().relativize(projectRoot));
    }

    private boolean relativeMatches(Path projectRoot, String selector) {
        String repository = relative(projectRoot);
        String normalized = normalize(selector);
        return repository.equalsIgnoreCase(normalized)
                || normalized.regionMatches(true, 0, repository + "/", 0, repository.length() + 1);
    }

    private boolean containsAbsolute(Path projectRoot, String selector) {
        try {
            Path path = Path.of(selector);
            return path.isAbsolute() && path.toAbsolutePath().normalize().startsWith(projectRoot);
        } catch (RuntimeException invalidPath) {
            QuillLog.swallowed(invalidPath);
            return false;
        }
    }

    private static String normalize(String value) {
        return value.replace('\\', '/');
    }

    private static String normalize(Path value) {
        return value.toString().replace('\\', '/');
    }
}

package org.treblereel.mcp.core;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.util.*;
import org.eclipse.jgit.diff.DiffEntry;
import org.eclipse.jgit.diff.DiffFormatter;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.ObjectReader;
import org.eclipse.jgit.lib.PersonIdent;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.revwalk.RevCommit;
import org.eclipse.jgit.revwalk.RevWalk;
import org.eclipse.jgit.storage.file.FileRepositoryBuilder;
import org.eclipse.jgit.treewalk.AbstractTreeIterator;
import org.eclipse.jgit.treewalk.CanonicalTreeParser;
import org.eclipse.jgit.treewalk.EmptyTreeIterator;
import org.eclipse.jgit.util.io.DisabledOutputStream;
import org.treblereel.mcp.model.GitCommitFile;
import org.treblereel.mcp.model.GitCommitRecord;
import org.treblereel.mcp.model.GitFileStats;

public final class GitAnalyzer {

    private GitAnalyzer() {}

    public record GitAnalysisResult(
            List<GitFileStats> fileStats,
            List<GitCommitRecord> commits,
            List<GitCommitFile> commitFiles,
            String headHash,
            String headShortHash,
            int scannedCommits,
            int repositoryCommits) {
        public static GitAnalysisResult empty() {
            return new GitAnalysisResult(List.of(), List.of(), List.of(), null, null, 0, 0);
        }

        public boolean isEmpty() {
            return commits.isEmpty();
        }
    }

    /** A commit that changed files inside the project, newest first in a history. */
    public record Commit(
            String hash,
            String author,
            String authorEmail,
            String committedAt,
            String message,
            List<Change> changes) {}

    /** A file a commit changed: its repository path and the change type. */
    public record Change(String filePath, String changeType) {}

    public static GitAnalysisResult analyze(
            Path projectRoot, int maxCommits, Map<String, Integer> sourceFileToClassId) {
        Path gitDir = findGitDir(projectRoot);
        if (gitDir == null) {
            return GitAnalysisResult.empty();
        }

        try (Repository repo =
                new FileRepositoryBuilder().setGitDir(gitDir.toFile()).readEnvironment().build()) {

            ObjectId head = repo.resolve("HEAD");
            if (head == null) {
                return GitAnalysisResult.empty();
            }

            List<RevCommit> revCommits = new ArrayList<>();
            int repositoryCommits = 0;
            try (RevWalk walk = new RevWalk(repo)) {
                walk.markStart(walk.parseCommit(head));
                for (RevCommit c : walk) {
                    repositoryCommits++;
                    if (revCommits.size() < maxCommits) revCommits.add(c);
                }
            }
            String projectPrefix = projectPrefix(repo, projectRoot);
            return aggregate(
                    commits(repo, revCommits, projectPrefix),
                    projectPrefix,
                    sourceFileToClassId,
                    head.getName(),
                    revCommits.size(),
                    repositoryCommits);
        } catch (IOException e) {
            throw new RuntimeException("Git analysis failed", e);
        }
    }

    /**
     * The analysis at HEAD from an earlier one at {@code baseHead}, walking only the commits since.
     * It equals {@link #analyze} when the new commits form a single-parent chain down to {@code
     * baseHead} and the whole history still fits in {@code maxCommits}; otherwise (a merge, a
     * rewritten history, a sliding window) it returns null. {@code baseCommits} are the earlier
     * analysis's commits, newest first.
     */
    public static GitAnalysisResult extend(
            Path projectRoot,
            int maxCommits,
            Map<String, Integer> sourceFileToClassId,
            String baseHead,
            List<Commit> baseCommits,
            int baseScanned,
            int baseRepositoryCommits) {
        if (baseScanned != baseRepositoryCommits) return null;
        Path gitDir = findGitDir(projectRoot);
        if (gitDir == null) return null;
        try (Repository repo =
                new FileRepositoryBuilder().setGitDir(gitDir.toFile()).readEnvironment().build()) {
            ObjectId head = repo.resolve("HEAD");
            ObjectId base = ObjectId.fromString(baseHead);
            if (head == null || !repo.getObjectDatabase().has(base)) return null;
            List<RevCommit> chain = new ArrayList<>();
            try (RevWalk walk = new RevWalk(repo)) {
                RevCommit at = walk.parseCommit(head);
                while (!at.getId().equals(base)) {
                    if (at.getParentCount() != 1 || baseScanned + chain.size() >= maxCommits)
                        return null;
                    chain.add(at);
                    at = walk.parseCommit(at.getParent(0));
                }
            }
            String projectPrefix = projectPrefix(repo, projectRoot);
            List<Commit> commits = new ArrayList<>(commits(repo, chain, projectPrefix));
            commits.addAll(baseCommits);
            return aggregate(
                    commits,
                    projectPrefix,
                    sourceFileToClassId,
                    head.getName(),
                    baseScanned + chain.size(),
                    baseRepositoryCommits + chain.size());
        } catch (IOException | IllegalArgumentException e) {
            return null;
        }
    }

    /**
     * The project files each commit changed against its first parent; commits without any are left
     * out.
     */
    private static List<Commit> commits(
            Repository repo, List<RevCommit> revCommits, String projectPrefix) throws IOException {
        List<Commit> result = new ArrayList<>();
        try (ObjectReader reader = repo.newObjectReader();
                DiffFormatter df = new DiffFormatter(DisabledOutputStream.INSTANCE)) {
            df.setRepository(repo);
            df.setDetectRenames(true);

            for (RevCommit commit : revCommits) {
                PersonIdent author = commit.getAuthorIdent();
                AbstractTreeIterator parentIter;
                if (commit.getParentCount() > 0) {
                    RevCommit parent = commit.getParent(0);
                    try (RevWalk rw = new RevWalk(repo)) {
                        parent = rw.parseCommit(parent.getId());
                    }
                    CanonicalTreeParser p = new CanonicalTreeParser();
                    p.reset(reader, parent.getTree());
                    parentIter = p;
                } else {
                    parentIter = new EmptyTreeIterator();
                }

                CanonicalTreeParser commitIter = new CanonicalTreeParser();
                commitIter.reset(reader, commit.getTree());

                List<Change> changes = new ArrayList<>();
                for (DiffEntry diff : df.scan(parentIter, commitIter)) {
                    String filePath =
                            diff.getChangeType() == DiffEntry.ChangeType.DELETE
                                    ? diff.getOldPath()
                                    : diff.getNewPath();
                    if (!projectPrefix.isEmpty() && !filePath.startsWith(projectPrefix)) continue;
                    changes.add(new Change(filePath, diff.getChangeType().name()));
                }
                if (changes.isEmpty()) continue;
                result.add(
                        new Commit(
                                commit.getName(),
                                author.getName(),
                                author.getEmailAddress(),
                                formatInstant(author.getWhenAsInstant()),
                                commit.getShortMessage(),
                                List.copyOf(changes)));
            }
        }
        return result;
    }

    /** Commit rows, per-commit file rows and per-file statistics of a history, newest first. */
    private static GitAnalysisResult aggregate(
            List<Commit> commits,
            String projectPrefix,
            Map<String, Integer> sourceFileToClassId,
            String headHash,
            int scannedCommits,
            int repositoryCommits) {
        List<GitCommitRecord> commitRecords = new ArrayList<>();
        List<GitCommitFile> commitFiles = new ArrayList<>();
        Map<String, FileAgg> fileAggs = new LinkedHashMap<>();
        for (Commit commit : commits) {
            int commitId = commitRecords.size() + 1;
            for (Change change : commit.changes()) {
                String localPath = change.filePath().substring(projectPrefix.length());
                Integer classId =
                        sourceFileToClassId != null ? sourceFileToClassId.get(localPath) : null;
                commitFiles.add(
                        new GitCommitFile(
                                commitId, classId, change.filePath(), change.changeType()));
                fileAggs.computeIfAbsent(change.filePath(), k -> new FileAgg(classId))
                        .record(commit.author(), commit.committedAt());
            }
            commitRecords.add(
                    new GitCommitRecord(
                            commitId,
                            commit.hash(),
                            commit.hash().substring(0, 7),
                            commit.author(),
                            commit.authorEmail(),
                            commit.committedAt(),
                            commit.message()));
        }

        List<GitFileStats> fileStats = new ArrayList<>();
        int fsId = 1;
        for (var entry : fileAggs.entrySet()) {
            FileAgg agg = entry.getValue();
            fileStats.add(
                    new GitFileStats(
                            fsId++,
                            entry.getKey(),
                            agg.classId,
                            agg.commitCount,
                            agg.lastModified,
                            agg.lastAuthor,
                            agg.firstCommit,
                            agg.authors.size()));
        }
        return new GitAnalysisResult(
                fileStats,
                commitRecords,
                commitFiles,
                headHash,
                headHash.substring(0, 7),
                scannedCommits,
                repositoryCommits);
    }

    /**
     * The project's path inside its git worktree with a trailing slash, empty when the project is
     * the worktree, or null without a repository. Commit file paths start with it.
     */
    public static String projectPrefix(Path projectRoot) {
        Path gitDir = findGitDir(projectRoot);
        if (gitDir == null) return null;
        try (Repository repo =
                new FileRepositoryBuilder().setGitDir(gitDir.toFile()).readEnvironment().build()) {
            return projectPrefix(repo, projectRoot);
        } catch (IOException e) {
            return null;
        }
    }

    private static String projectPrefix(Repository repo, Path projectRoot) throws IOException {
        Path gitWorkTree = repo.getWorkTree().toPath().toRealPath();
        Path realProjectRoot = projectRoot.toRealPath();
        if (realProjectRoot.equals(gitWorkTree)) return "";
        String prefix = gitWorkTree.relativize(realProjectRoot).toString().replace('\\', '/');
        return prefix.endsWith("/") ? prefix : prefix + "/";
    }

    public static boolean hasGitRepo(Path projectRoot) {
        return findGitDir(projectRoot) != null;
    }

    public static String resolveHead(Path projectRoot) {
        Path gitDir = findGitDir(projectRoot);
        if (gitDir == null) return null;
        try (Repository repo =
                new FileRepositoryBuilder().setGitDir(gitDir.toFile()).readEnvironment().build()) {
            ObjectId head = repo.resolve("HEAD");
            return head != null ? head.getName() : null;
        } catch (IOException e) {
            return null;
        }
    }

    /**
     * Paths (relative to the repository root) that differ between two commits, at most {@code
     * limit} of them; {@code null} when either commit or the repository cannot be read.
     */
    public static List<String> changedPaths(
            Path projectRoot, String fromCommit, String toCommit, int limit) {
        Path gitDir = findGitDir(projectRoot);
        if (gitDir == null || fromCommit == null || toCommit == null) return null;
        try (Repository repo =
                        new FileRepositoryBuilder()
                                .setGitDir(gitDir.toFile())
                                .readEnvironment()
                                .build();
                var walk = new org.eclipse.jgit.revwalk.RevWalk(repo);
                DiffFormatter diff = new DiffFormatter(DisabledOutputStream.INSTANCE)) {
            ObjectId from = repo.resolve(fromCommit), to = repo.resolve(toCommit);
            if (from == null || to == null) return null;
            diff.setRepository(repo);
            List<String> paths = new java.util.ArrayList<>();
            for (DiffEntry entry :
                    diff.scan(walk.parseCommit(from).getTree(), walk.parseCommit(to).getTree())) {
                paths.add(
                        entry.getChangeType() == DiffEntry.ChangeType.DELETE
                                ? entry.getOldPath()
                                : entry.getNewPath());
                if (paths.size() >= limit) break;
            }
            return paths;
        } catch (IOException | RuntimeException unreadable) {
            return null;
        }
    }

    /** Returns the current branch name, or {@code null} outside a readable Git repository. */
    public static String resolveBranch(Path projectRoot) {
        Path gitDir = findGitDir(projectRoot);
        if (gitDir == null) return null;
        try (Repository repository =
                new FileRepositoryBuilder().setGitDir(gitDir.toFile()).readEnvironment().build()) {
            return repository.getBranch();
        } catch (IOException error) {
            return null;
        }
    }

    public static String resolveCurrentBranch(Path projectRoot) {
        Path gitDir = findGitDir(projectRoot);
        if (gitDir == null) return null;
        try (Repository repo =
                new FileRepositoryBuilder().setGitDir(gitDir.toFile()).readEnvironment().build()) {
            String branch = repo.getBranch();
            if (branch != null && branch.length() == 40) return null;
            return branch;
        } catch (IOException e) {
            return null;
        }
    }

    static Path findGitDir(Path from) {
        Path dir = from;
        while (dir != null) {
            Path gitPath = dir.resolve(".git");
            if (Files.isDirectory(gitPath)) return gitPath;
            if (Files.isRegularFile(gitPath)) {
                try {
                    String content = Files.readString(gitPath).trim();
                    if (content.startsWith("gitdir:")) {
                        Path resolved =
                                dir.resolve(content.substring("gitdir:".length()).trim())
                                        .normalize();
                        if (Files.isDirectory(resolved)) return resolved;
                    }
                } catch (IOException e) {
                    // fall through
                }
            }
            dir = dir.getParent();
        }
        return null;
    }

    private static String formatInstant(Instant instant) {
        return DateTimeFormatter.ISO_INSTANT.format(instant);
    }

    private static class FileAgg {
        final Integer classId;
        int commitCount;
        String lastModified;
        String lastAuthor;
        String firstCommit;
        final Set<String> authors = new LinkedHashSet<>();

        FileAgg(Integer classId) {
            this.classId = classId;
        }

        void record(String author, String date) {
            commitCount++;
            authors.add(author);
            if (lastModified == null || date.compareTo(lastModified) > 0) {
                lastModified = date;
                lastAuthor = author;
            }
            if (firstCommit == null || date.compareTo(firstCommit) < 0) {
                firstCommit = date;
            }
        }
    }
}

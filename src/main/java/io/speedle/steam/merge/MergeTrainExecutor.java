package io.speedle.steam.merge;

import io.speedle.steam.git.WorktreeManager;
import io.speedle.steam.git.WorktreeManager.GitContext;
import io.speedle.steam.git.WorktreeManager.WorktreeHandle;
import io.speedle.steam.util.ChildEnvironment;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/** Serially verifies and integrates reviewed local commits. */
public final class MergeTrainExecutor {
    public enum Status {
        EMPTY, MERGED, HELD_HEAD_MOVED, HELD_CONFLICT, HELD_PATCH_CHANGED, HELD_CHECKS_FAILED, HELD_GIT_ERROR
    }

    public record Result(String id, Status status, String message, boolean refreshEquivalent, String verifiedHeadSha) {
        static Result empty() {
            return new Result(null, Status.EMPTY, "No ready queue items", false, null);
        }
    }

    private static final Duration CHECK_TIMEOUT = Duration.ofMinutes(10);
    private static final int DIAGNOSTIC_LIMIT = 4096;
    private static final Set<String> CHECK_ENV = Set.of("PATH", "HOME", "USER", "LOGNAME", "LANG", "LC_ALL",
            "TMPDIR", "TMP", "TEMP", "JAVA_HOME", "SYSTEMROOT", "WINDIR", "PATHEXT", "USERPROFILE");

    private final GitContext context;
    private final WorktreeManager git;
    private final MergeQueueStore store;
    private final Duration timeout;

    public MergeTrainExecutor(GitContext context, WorktreeManager git, MergeQueueStore store) {
        this(context, git, store, CHECK_TIMEOUT);
    }

    MergeTrainExecutor(GitContext context, WorktreeManager git, MergeQueueStore store, Duration timeout) {
        this.context = context;
        this.git = git;
        this.store = store;
        this.timeout = timeout;
    }

    /** The caller confirms this branch head has been reviewed; snapshot it without moving any ref. */
    public MergeQueueItem enqueue(String branch, String baseBranch, boolean priority, String summary)
            throws IOException, InterruptedException {
        if (branch.equals(baseBranch)) throw new IllegalArgumentException("Cannot queue a branch into itself");
        Path repo = context.repoRoot();
        String head = git.localBranchHead(repo, branch)
                .orElseThrow(() -> new IllegalArgumentException("Unknown local branch: " + branch));
        String base = git.localBranchHead(repo, baseBranch)
                .orElseThrow(() -> new IllegalArgumentException("Unknown local base branch: " + baseBranch));
        MergeQueueItem item = new MergeQueueItem(branch, branch, baseBranch, head,
                git.patchIdAgainstBase(repo, base, head), priority, false, null,
                Instant.now().getEpochSecond(), summary);
        store.add(item);
        return item;
    }

    public Result runNext() throws IOException {
        return store.processNext(this::process);
    }

    public List<Result> runAll() throws IOException {
        List<Result> results = new ArrayList<>();
        for (Result result; (result = runNext()).status() != Status.EMPTY; ) results.add(result);
        return List.copyOf(results);
    }

    private Result process(MergeQueueItem item) throws IOException {
        Path repo = context.repoRoot();
        String reviewed = item.reviewedHeadSha();
        WorktreeHandle worktree = null;
        boolean equivalent = false;
        String verified = null;
        try {
            if (!reviewed.equals(git.localBranchHead(repo, item.branch()).orElse(null))) {
                return held(item, Status.HELD_HEAD_MOVED, "head moved since review", false, null);
            }
            if (item.branch().equals(item.baseBranch())) {
                return held(item, Status.HELD_GIT_ERROR, "Cannot queue a branch into itself", false, null);
            }
            String base = git.localBranchHead(repo, item.baseBranch())
                    .orElseThrow(() -> new IOException("Unknown local base branch: " + item.baseBranch()));
            List<List<String>> checks;
            try {
                checks = MergeChecksConfig.load(repo);
            } catch (IOException e) {
                return held(item, Status.HELD_CHECKS_FAILED, e.getMessage(), false, null);
            }
            String before = git.patchIdAgainstBase(repo, base, reviewed);
            // If the exact reviewed commit is already in the base, there is no remaining patch to compare.
            if (!git.isAncestor(repo, reviewed, base) && item.reviewedPatchId() != null
                    && !item.reviewedPatchId().equals(before)) {
                return held(item, Status.HELD_PATCH_CHANGED,
                        "Reviewed patch-id mismatch before refresh; re-review required", false, null);
            }

            worktree = git.createWorktree(context, "queue-" + UUID.randomUUID(), "head", reviewed);
            Path path = worktree.worktreePath();
            String candidate = reviewed;
            if (!git.isAncestor(repo, base, reviewed)) {
                var refresh = git.mergeBaseIntoWorktree(path, base);
                if (!refresh.merged()) return held(item, Status.HELD_CONFLICT, refresh.message(), false, null);
                candidate = git.currentHeadSha(path);
                String after = git.patchIdAgainstBase(path, base, candidate);
                if (!Objects.equals(before, after)) {
                    return held(item, Status.HELD_PATCH_CHANGED,
                            "Patch-id mismatch after refresh; re-review required ("
                                    + Objects.toString(before, "empty") + " -> " + Objects.toString(after, "empty") + ")",
                            false, null);
                }
                equivalent = true;
            }
            verified = candidate;
            for (List<String> argv : checks) {
                String failure = runCheck(path, argv);
                if (failure == null && (!verified.equals(git.currentHeadSha(path)) || !git.isTrackedTreeClean(path))) {
                    failure = argv + " changed the checked HEAD or tracked files";
                }
                if (failure != null) return held(item, Status.HELD_CHECKS_FAILED, failure, equivalent, verified);
            }
            var integration = git.integrateQueueHead(repo, item.branch(), reviewed, item.baseBranch(), base,
                    worktree, verified);
            if (!integration.merged()) {
                Status status = integration.message().equals("head moved since review")
                        ? Status.HELD_HEAD_MOVED : Status.HELD_GIT_ERROR;
                return held(item, status, integration.message(), equivalent, verified);
            }
            return new Result(item.id(), Status.MERGED, integration.message(), equivalent, verified);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Queue run interrupted", e);
        } catch (IOException e) {
            if (Thread.currentThread().isInterrupted()) throw new IOException("Queue run interrupted", e);
            return held(item, Status.HELD_GIT_ERROR, e.getMessage(), equivalent, verified);
        } finally {
            // Git cleanup must be able to wait for subprocesses even on cancellation.
            boolean interrupted = Thread.interrupted();
            try {
                git.cleanupWorktree(repo, worktree, true);
            } finally {
                if (interrupted) Thread.currentThread().interrupt();
            }
        }
    }

    private static Result held(MergeQueueItem item, Status status, String message, boolean equivalent, String sha) {
        String clean = message == null ? status.toString() : message.replaceAll("[\\p{Cntrl}&&[^\\r\\n\\t]]", "?");
        if (clean.length() > DIAGNOSTIC_LIMIT) clean = clean.substring(0, DIAGNOSTIC_LIMIT) + "…";
        return new Result(item.id(), status, clean, equivalent, sha);
    }

    private String runCheck(Path worktree, List<String> argv) throws InterruptedException {
        ProcessBuilder builder = ChildEnvironment.scrub(new ProcessBuilder(argv))
                .directory(worktree.toFile()).redirectErrorStream(true);
        builder.environment().keySet().retainAll(CHECK_ENV);
        Process process;
        try {
            process = builder.start();
        } catch (IOException e) {
            return argv + " could not start: " + e.getMessage();
        }
        ByteArrayOutputStream snippet = new ByteArrayOutputStream();
        Thread drain = Thread.ofVirtual().start(() -> {
            try (InputStream out = process.getInputStream()) {
                byte[] buffer = new byte[8192];
                for (int n; (n = out.read(buffer)) != -1; ) {
                    synchronized (snippet) {
                        snippet.write(buffer, 0, Math.min(n, DIAGNOSTIC_LIMIT - snippet.size()));
                    }
                }
            } catch (IOException ignored) {
                // The process may have been killed; keep any output read so far.
            }
        });
        try {
            process.getOutputStream().close();
            boolean done = process.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS);
            if (!done) terminate(process);
            drain.join(500);
            if (done && process.exitValue() == 0) return null;
            synchronized (snippet) {
                return argv + (done ? " exited " + process.exitValue() : " timed out after " + timeout)
                        + ": " + snippet.toString(StandardCharsets.UTF_8).strip();
            }
        } catch (IOException e) {
            return argv + " failed: " + e.getMessage();
        } finally {
            if (process.isAlive()) terminate(process);
            drain.interrupt();
        }
    }

    private static void terminate(Process process) {
        process.descendants().forEach(ProcessHandle::destroyForcibly);
        process.destroyForcibly();
    }
}

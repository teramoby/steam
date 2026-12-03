package io.speedle.steam.git;

import io.speedle.steam.util.ChildEnvironment;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.channels.Channels;
import java.nio.channels.SeekableByteChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.FileSystem;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SecureDirectoryStream;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributeView;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Deque;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

/**
 * Manages isolated Git worktrees so multiple LLM CLIs can edit, be cross-reviewed,
 * or race in parallel without polluting the user's working tree.
 */
public final class WorktreeManager {
    /**
     * Serializes mutations that touch the shared git dir (worktree registration, refs, merges).
     * Parallel {@code git worktree add} / {@code commit} calls otherwise race on index and ref locks.
     */
    private final Object gitMutationLock = new Object();

    /** Untracked-file context is bounded so a raw `git status --untracked-files=all` cannot flood prompts. */
    private static final int MAX_UNTRACKED_CONTEXT_FILES = 20;
    private static final int MAX_UNTRACKED_FILE_BYTES = 8 * 1024;
    private static final int MAX_UNTRACKED_CONTEXT_CHARS = 24_000;
    private static final int MAX_STATUS_BYTES = 256 * 1024;

    public record GitContext(
            Path repoRoot,
            Path gitCommonDir,
            String currentBranch,
            String headSha
    ) {}

    public record WorktreeHandle(
            Path worktreePath,
            String branchName,
            String baseSha
    ) {}

    public record MergeResult(boolean merged, String message) {}

    public record WorkspaceDiff(String diff, boolean reviewedHeadCommit, String error) {
        public WorkspaceDiff(String diff, boolean reviewedHeadCommit) {
            this(diff, reviewedHeadCommit, null);
        }
    }

    public Optional<GitContext> detectContext(Path workspace) {
        if (workspace == null || !Files.isDirectory(workspace)) {
            return Optional.empty();
        }
        CmdOut rootOut = runGit(workspace, List.of("rev-parse", "--show-toplevel"));
        if (rootOut.exitCode != 0 || rootOut.stdout.isBlank()) {
            return Optional.empty();
        }
        Path repoRoot = Path.of(rootOut.stdout.trim()).toAbsolutePath().normalize();

        CmdOut headOut = runGit(repoRoot, List.of("rev-parse", "--verify", "HEAD"));
        if (headOut.exitCode != 0 || headOut.stdout.isBlank()) {
            return Optional.empty();
        }
        String headSha = headOut.stdout.trim();

        CmdOut commonOut = runGit(repoRoot, List.of("rev-parse", "--git-common-dir"));
        Path commonDir = commonOut.exitCode == 0 && !commonOut.stdout.isBlank()
                ? repoRoot.resolve(commonOut.stdout.trim()).toAbsolutePath().normalize()
                : repoRoot.resolve(".git");

        CmdOut branchOut = runGit(repoRoot, List.of("symbolic-ref", "--quiet", "--short", "HEAD"));
        String branch = branchOut.exitCode == 0 && !branchOut.stdout.isBlank()
                ? branchOut.stdout.trim()
                : "HEAD";

        return Optional.of(new GitContext(repoRoot, commonDir, branch, headSha));
    }

    public String currentHeadSha(Path repoRoot) {
        CmdOut out = runGit(repoRoot, List.of("rev-parse", "HEAD"));
        return out.exitCode == 0 ? out.stdout.trim() : "";
    }

    public Optional<String> localBranchHead(Path repo, String branch) {
        String ref = "refs/heads/" + branch;
        if (branch == null || runGit(repo, List.of("check-ref-format", ref)).exitCode != 0) {
            return Optional.empty();
        }
        CmdOut out = runGit(repo, List.of("show-ref", "--verify", "--hash", ref));
        return out.exitCode == 0 ? Optional.of(out.stdout.trim()) : Optional.empty();
    }

    /** Patch ID of the effective diff, or null for an empty diff. Both processes must succeed. */
    public String patchIdAgainstBase(Path repo, String baseRef, String headRef)
            throws IOException, InterruptedException {
        String base = commitSha(repo, baseRef);
        String head = commitSha(repo, headRef);
        CmdOut fork = runGit(repo, List.of("merge-base", base, head));
        if (fork.exitCode != 0) {
            throw new IOException("Cannot find merge base: " + fork.stderr.trim());
        }
        ProcessBuilder diff = gitBuilder(repo, List.of("diff", "--no-ext-diff", "--no-textconv",
                "--no-color", "--no-renames", "--binary", "--full-index", "--patch",
                "--src-prefix=a/", "--dst-prefix=b/", fork.stdout.trim(), head, "--"));
        ProcessBuilder patchId = gitBuilder(repo, List.of("patch-id", "--stable"));
        // Do not feed diagnostics into patch-id, or pipe through a shell.
        diff.redirectError(ProcessBuilder.Redirect.DISCARD);
        patchId.redirectError(ProcessBuilder.Redirect.DISCARD);
        List<Process> pipeline = ProcessBuilder.startPipeline(List.of(diff, patchId));
        try {
            pipeline.getFirst().getOutputStream().close();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
            for (Process process : pipeline) {
                if (!process.waitFor(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS)) {
                    throw new IOException("git patch-id pipeline timed out");
                }
                if (process.exitValue() != 0) {
                    throw new IOException("git patch-id pipeline failed (exit " + process.exitValue() + ")");
                }
            }
            // A single diff produces at most one patch-id line.
            String output = readFully(pipeline.getLast().getInputStream()).trim();
            if (output.isEmpty()) return null;
            if (!output.matches("[0-9a-f]+ [0-9a-f]+")) {
                throw new IOException("Unexpected git patch-id output");
            }
            return output.substring(0, output.indexOf(' '));
        } finally {
            pipeline.forEach(p -> {
                if (p.isAlive()) p.destroyForcibly();
            });
        }
    }

    private static String commitSha(Path repo, String ref) throws IOException {
        CmdOut out = runGit(repo, List.of("rev-parse", "--verify", "--end-of-options", ref + "^{commit}"));
        if (out.exitCode != 0) {
            throw new IOException("Cannot resolve commit: " + ref);
        }
        return out.stdout.trim();
    }

    public boolean isAncestor(Path repo, String ancestorSha, String headSha) throws IOException {
        CmdOut out = runGit(repo, List.of("merge-base", "--is-ancestor", "--",
                commitSha(repo, ancestorSha), commitSha(repo, headSha)));
        if (out.exitCode > 1) throw new IOException("git merge-base failed: " + out.stderr.trim());
        return out.exitCode == 0;
    }

    public MergeResult mergeBaseIntoWorktree(Path worktree, String baseSha) throws IOException {
        synchronized (gitMutationLock) {
            CmdOut merge = runGit(worktree, List.of(
                    "-c", "user.name=steam", "-c", "user.email=steam@localhost", "-c", "rerere.enabled=false",
                    "merge", "--ff", "--no-edit", "--no-gpg-sign", commitSha(worktree, baseSha)));
            if (merge.exitCode == 0) return new MergeResult(true, "refreshed");
            CmdOut conflicts = runGit(worktree, List.of("diff", "--name-only", "--diff-filter=U"));
            if (conflicts.exitCode == 0 && !conflicts.stdout.isBlank()) {
                CmdOut abort = runGit(worktree, List.of("merge", "--abort"));
                if (abort.exitCode != 0) throw new IOException("Cannot abort queue refresh: " + abort.stderr.trim());
                return new MergeResult(false, "Refresh conflict: " + conflicts.stdout.trim());
            }
            throw new IOException("Cannot refresh queue head: " + (merge.stdout + merge.stderr).trim());
        }
    }

    /**
     * Integrates the exact checked commit. Refresh makes this a fast-forward; if the base moves,
     * do not create an unchecked merge commit. Only touch a checked-out base at integration.
     */
    public MergeResult integrateQueueHead(Path repo, String branch, String reviewedSha, String baseBranch,
                                         String baseSha, WorktreeHandle verified, String verifiedSha)
            throws IOException {
        if (baseBranch != null && baseBranch.startsWith("refs/heads/")) {
            baseBranch = baseBranch.substring("refs/heads/".length());
        }
        synchronized (gitMutationLock) {
            String baseRef = "refs/heads/" + baseBranch;
            CmdOut worktrees = runGit(repo, List.of("worktree", "list", "--porcelain", "-z"));
            if (worktrees.exitCode != 0) throw new IOException("Cannot list worktrees: " + worktrees.stderr.trim());
            Path baseWorktree = null;
            Path current = null;
            for (String field : worktrees.stdout.split("\0")) {
                if (field.startsWith("worktree ")) current = Path.of(field.substring(9));
                if (field.equals("branch " + baseRef)) {
                    if (baseWorktree != null) throw new IOException("Base is checked out in multiple worktrees");
                    baseWorktree = current;
                }
            }
            if (!verifiedSha.equals(currentHeadSha(verified.worktreePath()))
                    || !verifiedSha.equals(localBranchHead(repo, verified.branchName()).orElse(null))
                    || !isAncestor(repo, baseSha, verifiedSha)) {
                return new MergeResult(false, "Verified worktree head moved or no longer contains the checked base");
            }
            if (!reviewedSha.equals(localBranchHead(repo, branch).orElse(null))) {
                return new MergeResult(false, "head moved since review");
            }
            if (!baseSha.equals(localBranchHead(repo, baseBranch).orElse(null))) {
                return new MergeResult(false, "base moved during verification; release to retry");
            }
            CmdOut merge;
            if (baseWorktree == null) {
                merge = runGit(repo, List.of("update-ref", "-m", "steam queue: " + branch,
                        baseRef, verifiedSha, baseSha));
            } else {
                CmdOut target = runGit(baseWorktree, List.of("symbolic-ref", "--quiet", "HEAD"));
                if (target.exitCode != 0 || !baseRef.equals(trimmed(target.stdout))
                        || !baseSha.equals(currentHeadSha(baseWorktree))) {
                    return new MergeResult(false, "Base checkout changed during verification");
                }
                if (!isTrackedTreeClean(baseWorktree)) {
                    return new MergeResult(false, "Base worktree has uncommitted tracked changes");
                }
                merge = runGit(baseWorktree, List.of("merge", "--ff-only", "--no-overwrite-ignore", verifiedSha));
                if (merge.exitCode == 0) {
                    CmdOut mergedTarget = runGit(baseWorktree, List.of("symbolic-ref", "--quiet", "HEAD"));
                    String mergedSha = localBranchHead(repo, baseBranch).orElse(null);
                    // A content-changing advance on top of the verified head already contains the checked
                    // commit; never roll it back or reset over it, and report it accurately (also on retry).
                    if (isContentChangingDescendant(repo, verifiedSha, mergedSha)) {
                        reattachIfDetachedAt(repo, baseWorktree, baseBranch, mergedTarget, mergedSha);
                        return advancedPastVerified(baseWorktree, verifiedSha, mergedSha);
                    }
                    // A hook or concurrent writer may advance the base on top of the verified head with
                    // commits that leave the checked tree unchanged; that still integrates exactly the
                    // checked content. Any content change, reset or repoint is held.
                    boolean attached = mergedTarget.exitCode == 0 && baseRef.equals(trimmed(mergedTarget.stdout));
                    if (attached && mergedSha != null && (verifiedSha.equals(mergedSha)
                            || (containsCommit(repo, verifiedSha, mergedSha)
                                    && treesEqual(repo, verifiedSha, mergedSha)))) {
                        // A hook may still leave uncommitted tracked edits; preserve them and hold the item.
                        if (!matchesTree(baseWorktree, mergedSha)) {
                            return new MergeResult(false, "Verified head " + shortSha(verifiedSha) + " is already on "
                                    + baseRef + ", but the base worktree has unexpected tracked modifications"
                                    + " after merge; inspect " + baseWorktree + " manually");
                        }
                    } else {
                        // Held items must not stay integrated: if the base ref was left at the verified
                        // head (e.g. a hook detached or switched HEAD), compare-and-swap it back. The CAS
                        // is a no-op when a concurrent writer already moved the ref elsewhere.
                        String rollbackOld = (mergedSha != null && !mergedSha.isBlank()) ? mergedSha : verifiedSha;
                        CmdOut rollback = rollbackOld.equals(verifiedSha)
                                ? runGit(repo, List.of("update-ref", "-m", "steam queue rollback",
                                        baseRef, baseSha, rollbackOld))
                                : null;
                        String held = "Base checkout does not match the verified head after merge";
                        String afterRollback = localBranchHead(repo, baseBranch).orElse(null);
                        if (!baseSha.equals(afterRollback)) {
                            if (verifiedSha.equals(afterRollback)) {
                                return new MergeResult(false, "Rollback of " + baseRef + " to " + shortSha(baseSha)
                                        + " failed; verified head " + shortSha(verifiedSha) + " is still integrated on "
                                        + baseRef + "; inspect " + baseWorktree + " manually");
                            }
                            if (afterRollback == null) {
                                String rollbackProblem = rollback != null && rollback.exitCode != 0
                                        ? " after rollback failed with exit code " + rollback.exitCode : "";
                                return new MergeResult(false, held + "; could not resolve " + baseRef + rollbackProblem
                                        + "; inspect " + baseWorktree + " manually");
                            }
                            if (containsCommit(repo, verifiedSha, afterRollback)) {
                                if (!treesEqual(repo, verifiedSha, afterRollback)) {
                                    return advancedPastVerified(baseWorktree, verifiedSha, afterRollback);
                                }
                                return new MergeResult(false, held + "; " + baseRef + " advanced past verified head "
                                        + shortSha(verifiedSha) + "; inspect " + baseWorktree + " manually");
                            }
                            // Never overwrite a commit some other writer placed on the base ref.
                            return new MergeResult(false, held + "; " + baseRef
                                    + " moved to an unrelated commit and was not overwritten; inspect "
                                    + baseWorktree + " manually");
                        }
                        // Only restore when the index and tracked working tree still match the verified tree.
                        if (!matchesTree(baseWorktree, verifiedSha)) {
                            if (baseSha.equals(localBranchHead(repo, baseBranch).orElse(null))) {
                                runGit(baseWorktree, List.of("symbolic-ref", "HEAD", baseRef));
                            }
                            return new MergeResult(false, held
                                    + "; the base worktree has unexpected tracked modifications;"
                                    + " inspect " + baseWorktree + " manually");
                        }
                        Optional<String> pathProblem = restorationPathProblem(repo, baseWorktree, baseSha, verifiedSha);
                        if (pathProblem.isPresent()) {
                            if (baseSha.equals(localBranchHead(repo, baseBranch).orElse(null))) {
                                runGit(baseWorktree, List.of("symbolic-ref", "HEAD", baseRef));
                            }
                            return new MergeResult(false, held
                                    + "; " + pathProblem.get() + "; inspect HEAD and the base worktree at "
                                    + baseWorktree + " manually");
                        }
                        if (!restoreBaseWorktree(repo, baseWorktree, baseBranch, baseSha, verifiedSha)) {
                            return new MergeResult(false, held
                                    + "; automatic restoration of the base worktree failed; inspect HEAD and the base"
                                    + " worktree at " + baseWorktree + " manually");
                        }
                        return new MergeResult(false, held);
                    }
                }
            }
            return merge.exitCode == 0 ? new MergeResult(true, "Merged " + branch + " into " + baseBranch)
                    : new MergeResult(false, "Cannot integrate queue head: " + (merge.stdout + merge.stderr).trim());
        }
    }

    private boolean isContentChangingDescendant(Path repo, String verifiedSha, String sha) {
        return sha != null && !sha.isBlank() && !verifiedSha.equals(sha)
                && containsCommit(repo, verifiedSha, sha) && !treesEqual(repo, verifiedSha, sha);
    }

    /**
     * Re-attaches a base worktree HEAD that a hook detached exactly at {@code mergedSha}, but only while
     * the branch still points there. Uses {@code symbolic-ref} alone, so the index, working tree and refs
     * are left untouched; failures are ignored because the caller already holds the item.
     */
    private void reattachIfDetachedAt(Path repo, Path baseWorktree, String baseBranch, CmdOut mergedTarget,
                                      String mergedSha) {
        if (mergedTarget.exitCode == 0 || !isHexObjectId(mergedSha)) return;
        String baseRef = "refs/heads/" + baseBranch;
        try {
            if (runGit(baseWorktree, List.of("symbolic-ref", "--quiet", "HEAD")).exitCode == 0) return;
            if (!mergedSha.equals(currentHeadSha(baseWorktree))) return;
            if (!mergedSha.equals(localBranchHead(repo, baseBranch).orElse(null))) return;
            runGit(baseWorktree, List.of("symbolic-ref", "HEAD", baseRef));
        } catch (RuntimeException ignored) {
            // Best effort: the held result already tells the user to inspect the base worktree.
        }
    }

    private MergeResult advancedPastVerified(Path baseWorktree, String verifiedSha, String newerSha) {
        String held = "Base branch advanced past verified head " + shortSha(verifiedSha)
                + " with content changes (now " + shortSha(newerSha) + ")";
        if (!matchesTree(baseWorktree, newerSha)) held += " and base worktree has tracked modifications";
        return new MergeResult(false, held + "; inspect " + baseWorktree + " manually");
    }

    /** Restores the index and working tree before re-attaching HEAD; false on any failure. */
    private boolean restoreBaseWorktree(Path repo, Path baseWorktree, String baseBranch, String baseSha,
                                        String verifiedSha) {
        try {
            if (!baseSha.equals(localBranchHead(repo, baseBranch).orElse(null))) return false;
            if (runGit(baseWorktree, List.of("read-tree", "-m", "-u", verifiedSha, baseSha)).exitCode != 0) {
                return false;
            }
            return runGit(baseWorktree, List.of("symbolic-ref", "HEAD", "refs/heads/" + baseBranch)).exitCode == 0;
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** Fail-closed tree identity check: any git error or blank output counts as different. */
    private boolean treesEqual(Path repo, String shaA, String shaB) {
        if (!isHexObjectId(shaA) || !isHexObjectId(shaB)) return false;
        try {
            CmdOut a = runGit(repo, List.of("rev-parse", "--verify", "--quiet", "--end-of-options", shaA + "^{tree}"));
            CmdOut b = runGit(repo, List.of("rev-parse", "--verify", "--quiet", "--end-of-options", shaB + "^{tree}"));
            if (a.exitCode != 0 || b.exitCode != 0) return false;
            String treeA = trimmed(a.stdout);
            return !treeA.isEmpty() && treeA.equals(trimmed(b.stdout));
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** True only if both the index and the tracked working tree are identical to the commit's tree. */
    private boolean matchesTree(Path worktree, String sha) {
        if (!isHexObjectId(sha)) return false;
        try {
            return runGit(worktree, List.of("diff", "--quiet", "--no-ext-diff", "--end-of-options", sha, "--"))
                    .exitCode == 0
                    && runGit(worktree, List.of("diff", "--cached", "--quiet", "--no-ext-diff",
                            "--end-of-options", sha, "--")).exitCode == 0;
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** Reports the first untracked or ignored path that blocks restoration, or a Git failure. */
    private Optional<String> restorationPathProblem(Path repo, Path baseWorktree, String baseSha, String verifiedSha) {
        String failure = "could not check for conflicting untracked or ignored files";
        if (!isHexObjectId(baseSha) || !isHexObjectId(verifiedSha)) return Optional.of(failure);
        try {
            // Report both ends of a rename so restoring the old path is checked too.
            CmdOut diff = runGit(repo, List.of("diff", "--no-renames", "--name-only", "-z", "--end-of-options",
                    baseSha, verifiedSha, "--"));
            if (diff.exitCode != 0) return Optional.of(failure);
            // With no exclusion rules, --others includes ignored files.
            CmdOut others = runGit(baseWorktree, List.of("ls-files", "-z", "--others"));
            if (others.exitCode != 0) return Optional.of(failure);
            if (diff.stdout.isEmpty() || others.stdout.isEmpty()) return Optional.empty();

            String[] changedPaths = diff.stdout.split("\0");
            for (String other : others.stdout.split("\0")) {
                // Git lists an embedded repository as a directory with a trailing slash.
                String path = other.endsWith("/") ? other.substring(0, other.length() - 1) : other;
                for (String changed : changedPaths) {
                    if (path.equals(changed) || path.startsWith(changed + "/") || changed.startsWith(path + "/")) {
                        return Optional.of("conflicting untracked or ignored path '" + other + "' blocks restoration");
                    }
                }
            }
            return Optional.empty();
        } catch (RuntimeException e) {
            return Optional.of(failure);
        }
    }

    /** Fail-closed ancestry check: any git error or missing commit counts as not contained. */
    private boolean containsCommit(Path repo, String ancestorSha, String headSha) {
        if (!isHexObjectId(ancestorSha) || !isHexObjectId(headSha)) return false;
        try {
            return isAncestor(repo, ancestorSha, headSha);
        } catch (IOException | RuntimeException e) {
            return false;
        }
    }

    private static boolean isHexObjectId(String sha) {
        return sha != null && sha.matches("[0-9a-fA-F]{40,64}");
    }

    private static String shortSha(String sha) {
        return sha == null ? "unknown" : sha.substring(0, Math.min(7, sha.length()));
    }

    private static String trimmed(String text) {
        return text == null ? "" : text.trim();
    }

    public boolean isTrackedTreeClean(Path worktree) throws IOException {
        CmdOut status = runGit(worktree, List.of("status", "--porcelain", "--untracked-files=no"));
        if (status.exitCode != 0) throw new IOException("git status failed: " + status.stderr.trim());
        return status.stdout.isBlank();
    }

    public WorktreeHandle createWorktree(GitContext ctx, String runId, String taskId, String baseSha) throws IOException {
        synchronized (gitMutationLock) {
            String safeTask = sanitizeRefSegment(taskId);
            String safeRun = sanitizeRefSegment(runId);
            String effectiveBase = (baseSha != null && !baseSha.isBlank()) ? baseSha : ctx.headSha();
            Path wtRoot = ctx.gitCommonDir().resolve("steam-worktrees");
            Files.createDirectories(wtRoot);

            Path wtPath = wtRoot.resolve(safeRun + "-" + safeTask);
            String branchName = "steam/" + safeRun + "/" + safeTask;

            if (Files.exists(wtPath)) {
                runGit(ctx.repoRoot(), List.of("worktree", "remove", "--force", wtPath.toString()));
                deleteDirectoryQuietly(wtPath);
            }

            CmdOut addOut = runGit(ctx.repoRoot(),
                    List.of("worktree", "add", "-B", branchName, wtPath.toString(), effectiveBase));
            if (addOut.exitCode != 0) {
                throw new IOException("Failed to create git worktree: " + addOut.stderr.trim());
            }
            ensureSteamExcluded(wtPath);
            return new WorktreeHandle(wtPath, branchName, effectiveBase);
        }
    }

    /**
     * Stages and commits any uncommitted edits left by a CLI worker, then checks if branch moved ahead of baseSha.
     * Run-state under {@code .steam/runs/} and {@code .steam/worktrees/} is never staged (worktree
     * {@code info/exclude} + {@code git reset}); tracked project config such as {@code .steam/rules.md}
     * and {@code .steam/agents.json} remains reviewable and mergeable.
     */
    public boolean commitPendingAndCheckChanges(Path worktree, String baseSha, String commitMessage) {
        synchronized (gitMutationLock) {
            CmdOut status = runGit(worktree, List.of("status", "--porcelain"));
            if (status.exitCode != 0) {
                throw new IllegalStateException("git status failed: " + status.stderr.trim());
            }
            if (!status.stdout.isBlank()) {
                // info/exclude covers run-state for untracked files; reset drops any that slipped through.
                CmdOut add = runGit(worktree, List.of("add", "-A", "--", "."));
                if (add.exitCode != 0) {
                    throw new IllegalStateException("git add failed: " + add.stderr.trim());
                }
                // Fail closed: never leave Steam run-state staged if reset cannot confirm exclusion.
                // Skip the reset when nothing is staged under these paths (fresh worktrees cannot
                // have created them), so behavior does not depend on unmatched-pathspec handling.
                CmdOut excluded = runGit(worktree, List.of(
                        "ls-files", "--cached", "--", ".steam/runs", ".steam/worktrees"));
                if (excluded.exitCode != 0) {
                    throw new IllegalStateException("git ls-files failed: " + excluded.stderr.trim());
                }
                if (!excluded.stdout.isBlank()) {
                    CmdOut reset = runGit(worktree,
                            List.of("reset", "-q", "--", ".steam/runs", ".steam/worktrees"));
                    if (reset.exitCode != 0) {
                        throw new IllegalStateException(
                                "git reset of Steam run-state failed: " + reset.stderr.trim());
                    }
                }
                CmdOut staged = runGit(worktree, List.of("diff", "--cached", "--name-only"));
                if (staged.exitCode != 0) {
                    throw new IllegalStateException("git diff --cached failed: " + staged.stderr.trim());
                }
                if (!staged.stdout.isBlank()) {
                    CmdOut commit = runGit(worktree, List.of(
                            "-c", "user.name=steam",
                            "-c", "user.email=steam@localhost",
                            "commit", "--no-gpg-sign", "-q", "-m", commitMessage
                    ));
                    if (commit.exitCode != 0) {
                        throw new IllegalStateException("git commit failed: " + commit.stderr.trim());
                    }
                }
            }
            CmdOut changed = runGit(worktree, List.of("diff", "--name-only", baseSha + "..HEAD"));
            if (changed.exitCode != 0) {
                throw new IllegalStateException("git diff failed: " + changed.stderr.trim());
            }
            return !changed.stdout.isBlank();
        }
    }

    public String diffAgainstBase(Path worktree, String baseSha, int maxChars) {
        CmdOut stat = runGit(worktree, List.of("diff", "--stat", baseSha + "..HEAD"));
        CmdOut patch = runGit(worktree, List.of("diff", baseSha + "..HEAD"));
        String combined = (stat.stdout.trim() + "\n\n" + patch.stdout.trim()).trim();
        if (combined.length() > maxChars) {
            return combined.substring(0, maxChars) + "\n...[diff truncated at " + maxChars + " chars]";
        }
        return combined;
    }

    /**
     * Working-tree (+ index) diff against {@code baseSha}, including uncommitted tracked edits and
     * untracked files. Used for Coordinator clarification/recovery context before a READY commit:
     * a worker that stops with {@code QUESTION:}/{@code BLOCKED:} may have created new files that
     * plain {@code git diff} cannot show.
     */
    public String diffWorkingTreeAgainstBase(Path worktree, String baseSha, int maxChars) {
        if (worktree == null || baseSha == null || baseSha.isBlank()) {
            return "";
        }
        int untrackedBudget = Math.min(Math.max(0, maxChars) / 2, MAX_UNTRACKED_CONTEXT_CHARS);
        String untracked = untrackedContext(worktree, untrackedBudget);
        int reserve = untracked.isEmpty() ? 0 : untracked.length() + 2;
        int diffBudget = Math.max(0, maxChars - reserve);
        // A UTF-8 prefix this large is enough to enforce the character budget after decoding.
        int byteBudget = (int) Math.min(Integer.MAX_VALUE, 3L * diffBudget + 1);
        CmdOut stat = runGitBounded(worktree, List.of("diff", "--stat", baseSha), byteBudget);
        CmdOut patch = runGitBounded(worktree, List.of("diff", baseSha), byteBudget);
        String tracked = (stat.stdout.trim() + "\n\n" + patch.stdout.trim()).trim();
        if (tracked.length() > diffBudget) {
            tracked = truncateWithNotice(tracked, diffBudget, "...[diff truncated]");
        }
        String combined = untracked.isEmpty() || tracked.isEmpty()
                ? tracked + untracked
                : tracked + "\n\n" + untracked;
        if (combined.length() > maxChars) {
            return combined.substring(0, Math.max(0, maxChars))
                    + "\n...[diff truncated at " + maxChars + " chars]";
        }
        return combined;
    }

    private static String truncateWithNotice(String text, int budget, String notice) {
        if (budget <= 0) {
            return "";
        }
        if (budget <= notice.length()) {
            return notice.substring(0, budget);
        }
        int cut = Math.min(text.length(), budget - notice.length());
        return text.substring(0, cut) + notice;
    }

    /**
     * Lists untracked files (excluding Steam run-state) plus bounded text snippets. Uses
     * {@code -z} so Git never quotes or mangles paths with spaces or non-ASCII characters.
     */
    private String untrackedContext(Path worktree, int maxChars) {
        maxChars = Math.min(maxChars, MAX_UNTRACKED_CONTEXT_CHARS);
        if (maxChars <= 0) {
            return "";
        }
        CmdOut status = runGitBounded(worktree,
                List.of("status", "--porcelain", "-z", "--untracked-files=all"), MAX_STATUS_BYTES);
        if (status.exitCode != 0 || status.stdout.isBlank()) {
            return "";
        }
        // Every -z record ends in NUL; anything after the last NUL was cut by the byte limit.
        int complete = status.stdout.lastIndexOf('\0');
        if (complete < 0) {
            return "";
        }
        String[] records = status.stdout.substring(0, complete).split("\0", -1);
        List<String> paths = new ArrayList<>();
        for (int i = 0; i < records.length; i++) {
            String entry = records[i];
            if (entry.length() >= 2
                    && ("RC".indexOf(entry.charAt(0)) >= 0 || "RC".indexOf(entry.charAt(1)) >= 0)) {
                i++; // Rename/copy records are followed by their original path in a separate field.
                continue;
            }
            if (!entry.startsWith("?? ")) {
                continue;
            }
            String relative = entry.substring(3);
            if (!relative.isBlank() && !isSteamStatePath(relative)) {
                paths.add(relative);
            }
        }
        if (paths.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder("UNTRACKED FILES (not part of `git diff`):");
        int listed = 0;
        for (String relative : paths) {
            if (listed >= MAX_UNTRACKED_CONTEXT_FILES || sb.length() >= maxChars) {
                int remaining = paths.size() - listed;
                if (remaining > 0) {
                    sb.append("\n...[").append(remaining).append(" more untracked files omitted]");
                }
                break;
            }
            sb.append("\n?? ").append(relative);
            listed++;
        }
        int included = 0;
        for (String relative : paths) {
            if (included >= MAX_UNTRACKED_CONTEXT_FILES || sb.length() >= maxChars) {
                break;
            }
            String snippet = untrackedSnippet(worktree, relative);
            if (snippet.isEmpty()) {
                continue;
            }
            if (sb.length() + snippet.length() > maxChars) {
                sb.append(snippet, 0, Math.max(0, maxChars - sb.length()));
                break;
            }
            sb.append(snippet);
            included++;
        }
        return sb.length() > maxChars ? sb.substring(0, maxChars) : sb.toString();
    }

    private static String untrackedSnippet(Path worktree, String relative) {
        List<String> segments = confinedSegments(relative);
        if (segments.isEmpty()) {
            return "";
        }
        byte[] bytes = readConfinedRegularFile(worktree, segments);
        if (bytes == null) {
            return ""; // Listed only: the file could not be opened safely inside the worktree.
        }
        if (bytes.length == 0) {
            return "\n--- untracked: " + relative + " (empty)";
        }
        int sample = Math.min(bytes.length, 4_096);
        for (int i = 0; i < sample; i++) {
            if (bytes[i] == 0) {
                return "\n--- untracked: " + relative + " (binary content omitted)";
            }
        }
        String content = new String(bytes, StandardCharsets.UTF_8);
        StringBuilder block = new StringBuilder()
                .append("\n--- untracked: ").append(relative).append("\n").append(content);
        if (!content.endsWith("\n")) {
            block.append("\n");
        }
        if (bytes.length == MAX_UNTRACKED_FILE_BYTES) {
            block.append("...[untracked snippet truncated at ")
                    .append(MAX_UNTRACKED_FILE_BYTES)
                    .append(" bytes]\n");
        }
        return block.toString();
    }

    /**
     * Splits a Git worktree-relative path into plain components. Returns an empty list for anything
     * that is absolute, empty, has {@code .}/{@code ..} or empty components, or contains NUL or a
     * backslash, so callers never resolve it outside the worktree.
     */
    static List<String> confinedSegments(String relative) {
        if (relative == null || relative.isEmpty()
                || relative.indexOf('\0') >= 0 || relative.indexOf('\\') >= 0) {
            return List.of();
        }
        List<String> segments = new ArrayList<>();
        for (String part : relative.split("/", -1)) {
            if (part.isEmpty() || part.equals(".") || part.equals("..")) {
                return List.of();
            }
            segments.add(part);
        }
        return List.copyOf(segments);
    }

    /**
     * Reads at most {@link #MAX_UNTRACKED_FILE_BYTES} of a regular file, walking each parent with
     * {@link SecureDirectoryStream} and {@code NOFOLLOW_LINKS} from the worktree's real root, so a
     * symlinked or swapped parent cannot redirect the read. Returns null when the file is missing, not a
     * regular file, any component is a symlink, or the platform has no secure directory stream.
     */
    private static byte[] readConfinedRegularFile(Path worktree, List<String> segments) {
        Deque<DirectoryStream<Path>> opened = new ArrayDeque<>();
        try {
            Path root = worktree.toRealPath();
            FileSystem fs = root.getFileSystem();
            List<Path> names = new ArrayList<>(segments.size());
            for (String segment : segments) {
                Path name = fs.getPath(segment);
                if (name.isAbsolute() || name.getRoot() != null || name.getNameCount() != 1
                        || !name.toString().equals(segment)) {
                    return null;
                }
                names.add(name);
            }
            DirectoryStream<Path> rootStream = Files.newDirectoryStream(root);
            opened.push(rootStream);
            if (!(rootStream instanceof SecureDirectoryStream<Path> current)) {
                return null; // No anchored traversal available: list the path without reading it.
            }
            for (Path parent : names.subList(0, names.size() - 1)) {
                SecureDirectoryStream<Path> child = current.newDirectoryStream(parent, LinkOption.NOFOLLOW_LINKS);
                opened.push(child);
                current = child;
            }
            Path leaf = names.getLast();
            BasicFileAttributeView view = current.getFileAttributeView(
                    leaf, BasicFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
            BasicFileAttributes attributes = view == null ? null : view.readAttributes();
            if (attributes == null || !attributes.isRegularFile()) {
                return null;
            }
            try (SeekableByteChannel channel = current.newByteChannel(
                    leaf, Set.of(StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS));
                 InputStream in = Channels.newInputStream(channel)) {
                return in.readNBytes(MAX_UNTRACKED_FILE_BYTES);
            }
        } catch (IOException | RuntimeException e) {
            return null;
        } finally {
            while (!opened.isEmpty()) {
                try {
                    opened.pop().close();
                } catch (IOException ignored) {
                    // Best-effort close of read-only directory handles.
                }
            }
        }
    }

    private static boolean isSteamStatePath(String relative) {
        String normalized = relative.replace('\\', '/');
        return normalized.equals(".steam/runs")
                || normalized.startsWith(".steam/runs/")
                || normalized.equals(".steam/worktrees")
                || normalized.startsWith(".steam/worktrees/");
    }

    /**
     * Appends run-state excludes to the worktree-local {@code info/exclude}.
     * Tracked project config under {@code .steam/} (rules, agents) stays visible to status/commit.
     */
    void ensureSteamExcluded(Path worktree) {
        if (worktree == null) {
            return;
        }
        try {
            CmdOut pathOut = runGit(worktree, List.of("rev-parse", "--git-path", "info/exclude"));
            if (pathOut.exitCode != 0 || pathOut.stdout.isBlank()) {
                return;
            }
            Path exclude = Path.of(pathOut.stdout.trim());
            if (!exclude.isAbsolute()) {
                exclude = worktree.resolve(exclude).normalize();
            }
            Files.createDirectories(exclude.getParent());
            String existing = Files.exists(exclude) ? Files.readString(exclude) : "";
            StringBuilder extra = new StringBuilder();
            if (!existing.contains(".steam/runs/")) {
                extra.append(".steam/runs/\n");
            }
            if (!existing.contains(".steam/worktrees/")) {
                extra.append(".steam/worktrees/\n");
            }
            if (extra.isEmpty()) {
                return;
            }
            String prefix = existing.isEmpty() || existing.endsWith("\n") ? "" : "\n";
            Files.writeString(exclude, existing + prefix + extra);
        } catch (IOException ignored) {
            // best-effort defence; commit reset still excludes run-state
        }
    }

    public String workspaceDiff(Path repoRoot, String baseRef, int maxChars) {
        WorkspaceDiff result = workspaceDiffWithSource(repoRoot, baseRef, maxChars);
        if (result.error() != null) {
            throw new IllegalStateException(result.error());
        }
        return result.diff();
    }

    public WorkspaceDiff workspaceDiffWithSource(Path repoRoot, String baseRef, int maxChars) {
        String base = baseRef == null || baseRef.isBlank() ? "HEAD" : baseRef.trim();
        CmdOut diff = runGit(repoRoot, List.of("diff", "--end-of-options", base, "--"));
        if (diff.exitCode != 0) {
            return new WorkspaceDiff("", false, workspaceDiffError("compute git diff", diff));
        }
        boolean reviewedHeadCommit = false;
        if ((baseRef == null || baseRef.isBlank()) && diff.stdout.isBlank()) {
            diff = runGit(repoRoot, List.of("show", "--stat", "--patch", "-1", "HEAD"));
            if (diff.exitCode != 0) {
                return new WorkspaceDiff("", false, workspaceDiffError("read HEAD with git show", diff));
            }
            reviewedHeadCommit = true;
        }
        String text = diff.stdout.trim();
        if (text.length() > maxChars) {
            text = text.substring(0, maxChars) + "\n...[diff truncated]";
        }
        return new WorkspaceDiff(text, reviewedHeadCommit);
    }

    private static String workspaceDiffError(String operation, CmdOut result) {
        String detail = result.stderr.isBlank() ? "exit code " + result.exitCode : result.stderr.strip();
        return "Failed to " + operation + ": " + detail;
    }

    /** Resolves the baseline of a review diff to a commit before reading its tree. */
    public Optional<String> resolveTrustedBaseCommit(Path repoRoot, String baseRef) {
        if (repoRoot == null || baseRef == null || baseRef.isBlank()) return Optional.empty();
        String ref = baseRef.trim();
        try {
            int symmetric = ref.indexOf("...");
            if (symmetric >= 0) {
                String left = symmetric == 0 ? "HEAD" : ref.substring(0, symmetric);
                String right = symmetric + 3 == ref.length() ? "HEAD" : ref.substring(symmetric + 3);
                CmdOut base = runGit(repoRoot, List.of("merge-base", "--",
                        commitSha(repoRoot, left), commitSha(repoRoot, right)));
                String sha = trimmed(base.stdout);
                return base.exitCode == 0 && isHexObjectId(sha) ? Optional.of(sha) : Optional.empty();
            }
            int range = ref.indexOf("..");
            String left = range < 0 ? ref : (range == 0 ? "HEAD" : ref.substring(0, range));
            return Optional.of(commitSha(repoRoot, left));
        } catch (IOException e) {
            return Optional.empty();
        }
    }

    /**
     * True when the working tree or index differs from {@code HEAD} — the same condition
     * {@link #workspaceDiff} uses before falling back to {@code git show -1 HEAD}.
     */
    public boolean hasUncommittedChanges(Path repoRoot) {
        if (repoRoot == null) {
            return false;
        }
        CmdOut diff = runGit(repoRoot, List.of("diff", "HEAD"));
        return diff.exitCode == 0 && !diff.stdout.isBlank();
    }

    /**
     * True when {@code HEAD} has a parent commit ({@code HEAD^} resolves).
     */
    public boolean hasParentCommit(Path repoRoot) {
        if (repoRoot == null) {
            return false;
        }
        CmdOut out = runGit(repoRoot, List.of("rev-parse", "--verify", "HEAD^"));
        return out.exitCode == 0 && !out.stdout.isBlank();
    }

    /**
     * Returns true when {@code relativePath} is modified, staged, or untracked in the revision
     * range being reviewed ({@code baseRef}..worktree, or worktree vs {@code HEAD} when
     * {@code baseRef} is blank). Uses {@code git diff --quiet} exit status so pathname quoting
     * ({@code core.quotePath}) cannot hide dirty rules. Gitignored files that exist on disk but
     * are not tracked are treated as dirty so review cannot load untrusted workspace rules.
     */
    public boolean isPathDirtyRelativeTo(Path repoRoot, String baseRef, String relativePath) {
        if (repoRoot == null || relativePath == null || relativePath.isBlank()) {
            return false;
        }
        String normalized = relativePath.replace('\\', '/');
        // git diff --quiet implies --exit-code: 1 = differences, 0 = clean, other = error.
        if (baseRef != null && !baseRef.isBlank()) {
            CmdOut named = runGit(repoRoot, List.of("diff", "--quiet", baseRef.trim(), "--", normalized));
            if (named.exitCode == 1) {
                return true;
            }
        } else {
            CmdOut vsHead = runGit(repoRoot, List.of("diff", "--quiet", "HEAD", "--", normalized));
            if (vsHead.exitCode == 1) {
                return true;
            }
        }
        // Gitignored / untracked on-disk files are still readable by the rules loader.
        Path onDisk = repoRoot.resolve(normalized).normalize();
        if (Files.exists(onDisk) || Files.exists(onDisk, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            CmdOut tracked = runGit(repoRoot, List.of("ls-files", "--error-unmatch", "--", normalized));
            if (tracked.exitCode != 0) {
                return true;
            }
        }
        return false;
    }

    /**
     * Reads a blob at {@code ref:relativePath}, bounded to
     * {@link io.speedle.steam.agent.PromptRulesLoader#CHAR_COUNT_SCAN_LIMIT}{@code * 4} bytes so a
     * giant blob cannot exhaust memory before the rules loader applies its character cap.
     * Returns empty when the path does not exist at that ref or git fails.
     */
    public Optional<String> showFileAtRef(Path repoRoot, String ref, String relativePath) {
        if (repoRoot == null || relativePath == null || relativePath.isBlank()) {
            return Optional.empty();
        }
        String trustedRef = (ref == null || ref.isBlank()) ? "HEAD" : ref.trim();
        String normalized = relativePath.replace('\\', '/');
        int maxBytes = io.speedle.steam.agent.PromptRulesLoader.CHAR_COUNT_SCAN_LIMIT * 4;
        CmdOut out = runGitBounded(repoRoot, List.of("show", trustedRef + ":" + normalized), maxBytes);
        if (out.exitCode != 0) {
            return Optional.empty();
        }
        return Optional.of(out.stdout == null ? "" : out.stdout);
    }

    /**
     * Reads a regular file, resolving symlinks only through the selected Git tree.
     * Absolute targets, repository escapes, and paths beyond the symlink or component limits are rejected.
     */
    public Optional<String> showResolvedFileAtRef(Path repoRoot, String ref, String relativePath) {
        if (repoRoot == null || relativePath == null || relativePath.isBlank()) {
            return Optional.empty();
        }
        return showResolvedFileAtRef(repoRoot, ref, relativePath, WorktreeManager::runGitBounded);
    }

    /** Output cap for single-object {@code rev-parse} and single-path {@code ls-tree} lookups. */
    private static final int TREE_LOOKUP_MAX_BYTES = 1024 * 1024;
    private static final int MAX_TREE_STEPS = 128;

    static Optional<String> showResolvedFileAtRef(Path repoRoot, String ref, String relativePath,
                                                 BoundedGitRunner git) {
        if (repoRoot == null || ref == null || ref.isBlank() || relativePath == null || relativePath.isBlank()) {
            return Optional.empty();
        }
        if (relativePath.startsWith("/")) return Optional.empty();
        CmdOut tree = git.run(repoRoot, List.of("rev-parse", "--verify", "--end-of-options", ref + "^{tree}"),
                TREE_LOOKUP_MAX_BYTES);
        if (tree.exitCode != 0 || tree.stdout == null) return Optional.empty();
        String treeSha = tree.stdout.trim();
        var pending = new ArrayDeque<>(Arrays.asList(relativePath.split("/", -1)));
        var directory = new ArrayList<String>();
        int hops = 0;
        int steps = 0;
        while (!pending.isEmpty()) {
            if (++steps > MAX_TREE_STEPS) return Optional.empty();
            String name = pending.removeFirst();
            if (name.isEmpty() || name.equals(".")) continue;
            if (name.equals("..")) {
                if (directory.isEmpty()) return Optional.empty();
                directory.removeLast();
                continue;
            }
            String path = directory.isEmpty() ? name : String.join("/", directory) + "/" + name;
            CmdOut entry = git.run(repoRoot, List.of("--literal-pathspecs", "ls-tree", "-z", treeSha, "--", path),
                    TREE_LOOKUP_MAX_BYTES);
            if (entry.exitCode != 0 || entry.stdout == null) return Optional.empty();
            int tab = entry.stdout.indexOf('\t');
            if (tab < 0 || !(path + "\0").equals(entry.stdout.substring(tab + 1))) {
                return Optional.empty();
            }
            String[] metadata = entry.stdout.substring(0, tab).split(" ");
            if (metadata.length != 3) return Optional.empty();
            switch (metadata[0]) {
                case "040000" -> directory.add(name);
                case "100644", "100755" -> {
                    if (!pending.isEmpty()) return Optional.empty();
                    int limit = io.speedle.steam.agent.PromptRulesLoader.CHAR_COUNT_SCAN_LIMIT * 4;
                    CmdOut blob = git.run(repoRoot, List.of("cat-file", "blob", metadata[2]), limit);
                    return blob.exitCode == 0 ? Optional.ofNullable(blob.stdout) : Optional.empty();
                }
                case "120000" -> {
                    if (++hops > 16) return Optional.empty();
                    int maxTargetBytes = 4096;
                    CmdOut link = git.run(repoRoot, List.of("cat-file", "blob", metadata[2]), maxTargetBytes + 1);
                    if (link.exitCode != 0 || link.stdout == null) return Optional.empty();
                    String target = link.stdout;
                    if (target.isEmpty() || target.startsWith("/") || target.contains("\\")
                            || target.contains("\0") || target.contains("\uFFFD")
                            || target.getBytes(StandardCharsets.UTF_8).length > maxTargetBytes) {
                        return Optional.empty();
                    }
                    for (String component : Arrays.asList(target.split("/", -1)).reversed()) {
                        pending.addFirst(component);
                    }
                }
                default -> {
                    return Optional.empty();
                }
            }
        }
        return Optional.empty();
    }

    public MergeResult mergeBranch(Path repoRoot, String branchName, String mergeTitle) {
        synchronized (gitMutationLock) {
            CmdOut merge = runGit(repoRoot, List.of(
                    "-c", "user.name=steam",
                    "-c", "user.email=steam@localhost",
                    "merge", "--no-edit", "--no-gpg-sign", "-m", "steam: " + mergeTitle, branchName
            ));
            if (merge.exitCode == 0) {
                return new MergeResult(true, "merged " + branchName);
            }
            runGit(repoRoot, List.of("merge", "--abort"));
            return new MergeResult(false,
                    "merge conflict on branch " + branchName + " (branch preserved for manual inspection): "
                            + merge.stderr.trim());
        }
    }

    public void cleanupWorktree(Path repoRoot, WorktreeHandle handle, boolean deleteBranch) {
        if (handle == null) return;
        synchronized (gitMutationLock) {
            runGit(repoRoot, List.of("worktree", "remove", "--force", handle.worktreePath().toString()));
            deleteDirectoryQuietly(handle.worktreePath());
            if (deleteBranch && handle.branchName() != null && !handle.branchName().isBlank()) {
                runGit(repoRoot, List.of("branch", "-D", handle.branchName()));
            }
        }
    }

    public String compactFileListing(Path workspace, int maxFiles) {
        CmdOut ls = runGit(workspace, List.of("ls-files"));
        List<String> files = new ArrayList<>();
        if (ls.exitCode == 0 && !ls.stdout.isBlank()) {
            for (String line : ls.stdout.split("\\R")) {
                if (!line.isBlank()) {
                    files.add(line.trim());
                    if (files.size() >= maxFiles) break;
                }
            }
        } else if (workspace != null && Files.isDirectory(workspace)) {
            try (Stream<Path> walk = Files.walk(workspace, 3)) {
                walk.filter(Files::isRegularFile)
                        .map(p -> workspace.relativize(p).toString())
                        .filter(p -> !p.startsWith(".git/") && !p.startsWith("target/"))
                        .limit(maxFiles)
                        .forEach(files::add);
            } catch (IOException ignored) {
            }
        }
        return files.isEmpty() ? "(empty workspace)" : String.join("\n", files);
    }

    private static String sanitizeRefSegment(String raw) {
        if (raw == null || raw.isBlank()) {
            return "task";
        }
        String clean = raw.trim().replaceAll("[^A-Za-z0-9._-]", "-").replaceAll("-{2,}", "-");
        return clean.length() > 48 ? clean.substring(0, 48) : clean;
    }

    private static void deleteDirectoryQuietly(Path dir) {
        if (dir == null || !Files.exists(dir)) return;
        try (Stream<Path> s = Files.walk(dir)) {
            s.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException ignored) {
                }
            });
        } catch (IOException ignored) {
        }
    }

    record CmdOut(int exitCode, String stdout, String stderr) {}

    @FunctionalInterface
    interface BoundedGitRunner {
        CmdOut run(Path cwd, List<String> args, int maxStdoutBytes);
    }

    /**
     * Runs git while draining stdout and stderr concurrently. Reading only after
     * {@code waitFor} deadlocks once either pipe fills (about 64KiB), which large
     * diffs and {@code ls-files} listings hit regularly.
     */
    private static CmdOut runGit(Path cwd, List<String> args) {
        return runGitBounded(cwd, args, Integer.MAX_VALUE);
    }

    private static ProcessBuilder gitBuilder(Path cwd, List<String> args) {
        List<String> cmd = new ArrayList<>();
        cmd.add("git");
        cmd.addAll(args);
        ProcessBuilder pb = new ProcessBuilder(cmd);
        if (cwd != null) pb.directory(cwd.toFile());
        ChildEnvironment.scrub(pb);
        pb.environment().put("GIT_TERMINAL_PROMPT", "0");
        return pb;
    }

    private static CmdOut runGitBounded(Path cwd, List<String> args, int maxStdoutBytes) {
        Process p = null;
        ExecutorService io = Executors.newVirtualThreadPerTaskExecutor();
        try {
            p = gitBuilder(cwd, args).start();
            p.getOutputStream().close();
            Process proc = p;
            int limit = Math.max(0, maxStdoutBytes);
            Future<String> outF = io.submit(() -> readBounded(proc.getInputStream(), limit));
            Future<String> errF = io.submit(() -> readFully(proc.getErrorStream()));
            boolean finished = proc.waitFor(30, TimeUnit.SECONDS);
            if (!finished) {
                proc.destroyForcibly();
                proc.waitFor(2, TimeUnit.SECONDS);
            }
            String out = awaitQuiet(outF, 5);
            String err = awaitQuiet(errF, 5);
            if (!finished) {
                return new CmdOut(124, out, err.isBlank() ? "git command timed out" : err);
            }
            return new CmdOut(proc.exitValue(), out, err);
        } catch (Exception e) {
            if (p != null && p.isAlive()) {
                p.destroyForcibly();
            }
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            return new CmdOut(127, "", e.getMessage() == null ? "git error" : e.getMessage());
        } finally {
            io.shutdownNow();
            try {
                io.awaitTermination(2, TimeUnit.SECONDS);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private static String readFully(InputStream in) {
        return readBounded(in, Integer.MAX_VALUE);
    }

    private static String readBounded(InputStream in, int maxBytes) {
        try {
            if (maxBytes <= 0) {
                in.transferTo(OutputStream.nullOutputStream());
                return "";
            }
            byte[] buffer = new byte[8192];
            java.io.ByteArrayOutputStream kept = new java.io.ByteArrayOutputStream(
                    Math.min(maxBytes, 65_536));
            int total = 0;
            int n;
            while ((n = in.read(buffer)) != -1) {
                if (total < maxBytes) {
                    int toKeep = Math.min(n, maxBytes - total);
                    kept.write(buffer, 0, toKeep);
                    total += toKeep;
                }
                // Keep draining so the child cannot block on a full pipe once we hit the cap.
                if (total >= maxBytes && maxBytes != Integer.MAX_VALUE) {
                    in.transferTo(OutputStream.nullOutputStream());
                    break;
                }
            }
            return kept.toString(StandardCharsets.UTF_8);
        } catch (IOException e) {
            return "";
        }
    }

    private static String awaitQuiet(Future<String> future, int seconds) {
        try {
            String value = future.get(seconds, TimeUnit.SECONDS);
            return value == null ? "" : value;
        } catch (Exception e) {
            future.cancel(true);
            return "";
        }
    }
}

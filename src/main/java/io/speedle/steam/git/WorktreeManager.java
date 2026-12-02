package io.speedle.steam.git;

import io.speedle.steam.util.ChildEnvironment;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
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

    public record GitContext(
            Path repoRoot,
            Path gitCommonDir,
            String currentBranch,
            String headSha
    ) {}

    public static final class WorktreeHandle {
        private final Path worktreePath;
        private String branchName;
        private final String baseSha;

        public WorktreeHandle(Path worktreePath, String branchName, String baseSha) {
            this.worktreePath = worktreePath;
            this.branchName = branchName;
            this.baseSha = baseSha;
        }

        public Path worktreePath() {
            return worktreePath;
        }

        public String branchName() {
            return branchName;
        }

        public String baseSha() {
            return baseSha;
        }

        /** Updates the branch identity after adopting a previously published PR branch on resume. */
        public void rebindBranch(String branchName) {
            if (branchName != null && !branchName.isBlank()) {
                this.branchName = branchName;
            }
        }
    }

    public record MergeResult(boolean merged, String message) {}

    public record RemoteInfo(String name, String url) {}

    public record PushResult(boolean pushed, String headSha, String message) {}

    public record SyncResult(boolean synced, String headSha, String message) {}

    public Optional<RemoteInfo> detectRemote(Path repoRoot) {
        CmdOut list = runGit(repoRoot, List.of("remote"));
        if (list.exitCode != 0 || list.stdout.isBlank()) {
            return Optional.empty();
        }
        List<String> names = list.stdout.lines().map(String::trim).filter(n -> !n.isEmpty()).toList();
        if (names.isEmpty()) {
            return Optional.empty();
        }
        String name = names.contains("origin") ? "origin" : names.getFirst();
        CmdOut url = runGit(repoRoot, List.of("remote", "get-url", name));
        if (url.exitCode != 0 || url.stdout.isBlank()) {
            return Optional.empty();
        }
        return Optional.of(new RemoteInfo(name, url.stdout.trim()));
    }

    public PushResult pushBranch(Path worktree, String remoteName, String branchName) {
        synchronized (gitMutationLock) {
            String head = currentHeadSha(worktree);
            CmdOut push = runGit(worktree, List.of(
                    "push", "-u", remoteName, "HEAD:refs/heads/" + branchName));
            if (push.exitCode == 0) {
                return new PushResult(true, head, "pushed " + branchName + " to " + remoteName);
            }
            return new PushResult(false, head, push.stderr.trim());
        }
    }

    public boolean isCleanWorkingTree(Path repoRoot) {
        CmdOut status = runGit(repoRoot, List.of("status", "--porcelain"));
        return status.exitCode == 0 && status.stdout.isBlank();
    }

    public SyncResult syncBranchFromRemote(Path repoRoot, String remoteName, String branchName) {
        synchronized (gitMutationLock) {
            if (branchName == null || branchName.isBlank()) {
                return new SyncResult(false, currentHeadSha(repoRoot), "no branch name given");
            }
            CmdOut fetch = runGit(repoRoot, List.of("fetch", remoteName, branchName));
            if (fetch.exitCode != 0) {
                return new SyncResult(false, currentHeadSha(repoRoot), "git fetch failed: " + fetch.stderr.trim());
            }
            if ("HEAD".equals(branchName)) {
                return new SyncResult(false, currentHeadSha(repoRoot), "detached HEAD; local branch not updated");
            }
            CmdOut current = runGit(repoRoot, List.of("symbolic-ref", "--quiet", "--short", "HEAD"));
            if (current.exitCode != 0 || !current.stdout.trim().equals(branchName)) {
                return new SyncResult(false, currentHeadSha(repoRoot),
                        "current branch is not " + branchName + "; local branch not updated");
            }
            if (!isCleanWorkingTree(repoRoot)) {
                return new SyncResult(false, currentHeadSha(repoRoot),
                        "working tree has local changes; skipped fast-forward");
            }
            CmdOut merge = runGit(repoRoot, List.of("merge", "--ff-only", remoteName + "/" + branchName));
            String head = currentHeadSha(repoRoot);
            if (merge.exitCode == 0) {
                return new SyncResult(true, head, "fast-forwarded " + branchName + " from " + remoteName);
            }
            return new SyncResult(false, head, "fast-forward failed: " + merge.stderr.trim());
        }
    }

    /**
     * Points an existing worktree at a previously published PR branch so resume can continue
     * without regenerating the worker's initial commit on a fresh run id.
     *
     * <p>When the PR branch is already checked out in another worktree, this mirrors that commit
     * into the current worktree's branch so pushes can still target the published PR branch.
     */
    public SyncResult adoptRemoteBranch(Path worktree, String remoteName, String branchName) {
        synchronized (gitMutationLock) {
            if (branchName == null || branchName.isBlank()) {
                return new SyncResult(false, currentHeadSha(worktree), "no branch name given");
            }
            CmdOut fetch = runGit(worktree, List.of("fetch", remoteName, branchName));
            if (fetch.exitCode != 0) {
                return new SyncResult(false, currentHeadSha(worktree), "git fetch failed: " + fetch.stderr.trim());
            }
            if (!isCleanWorkingTree(worktree)) {
                return new SyncResult(false, currentHeadSha(worktree),
                        "working tree has local changes; skipped branch adoption");
            }
            CmdOut checkout = runGit(worktree, List.of(
                    "checkout", "-B", branchName, remoteName + "/" + branchName));
            if (checkout.exitCode == 0) {
                return new SyncResult(true, currentHeadSha(worktree),
                        "adopted " + branchName + " from " + remoteName);
            }
            // Branch may already be locked by the preserved worktree from a previous pending run.
            CmdOut reset = runGit(worktree, List.of("reset", "--hard", remoteName + "/" + branchName));
            String head = currentHeadSha(worktree);
            if (reset.exitCode == 0) {
                return new SyncResult(true, head,
                        "mirrored " + branchName + " from " + remoteName + " into the current worktree");
            }
            return new SyncResult(false, head, "could not adopt branch: " + checkout.stderr.trim()
                    + (reset.stderr.isBlank() ? "" : "; " + reset.stderr.trim()));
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
            return new WorktreeHandle(wtPath, branchName, effectiveBase);
        }
    }

    /**
     * Stages and commits any uncommitted edits left by a CLI worker, then checks if branch moved ahead of baseSha.
     */
    public boolean commitPendingAndCheckChanges(Path worktree, String baseSha, String commitMessage) {
        synchronized (gitMutationLock) {
            CmdOut status = runGit(worktree, List.of("status", "--porcelain"));
            if (status.exitCode != 0) {
                throw new IllegalStateException("git status failed: " + status.stderr.trim());
            }
            if (!status.stdout.isBlank()) {
                CmdOut add = runGit(worktree, List.of("add", "-A"));
                CmdOut commit = runGit(worktree, List.of(
                        "-c", "user.name=steam",
                        "-c", "user.email=steam@localhost",
                        "commit", "--no-gpg-sign", "-q", "-m", commitMessage
                ));
                if (add.exitCode != 0 || commit.exitCode != 0) {
                    throw new IllegalStateException(
                            "git commit failed: " + (commit.stderr.isBlank() ? add.stderr : commit.stderr).trim());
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

    public String workspaceDiff(Path repoRoot, String baseRef, int maxChars) {
        CmdOut diff;
        if (baseRef != null && !baseRef.isBlank()) {
            diff = runGit(repoRoot, List.of("diff", baseRef.trim()));
        } else {
            diff = runGit(repoRoot, List.of("diff", "HEAD"));
            if (diff.stdout.isBlank()) {
                diff = runGit(repoRoot, List.of("show", "--stat", "--patch", "-1", "HEAD"));
            }
        }
        String text = diff.stdout.trim();
        if (text.length() > maxChars) {
            return text.substring(0, maxChars) + "\n...[diff truncated]";
        }
        return text;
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

    private record CmdOut(int exitCode, String stdout, String stderr) {}

    /**
     * Runs git while draining stdout and stderr concurrently. Reading only after
     * {@code waitFor} deadlocks once either pipe fills (about 64KiB), which large
     * diffs and {@code ls-files} listings hit regularly.
     */
    private static CmdOut runGit(Path cwd, List<String> args) {
        List<String> cmd = new ArrayList<>();
        cmd.add("git");
        cmd.addAll(args);
        Process p = null;
        ExecutorService io = Executors.newVirtualThreadPerTaskExecutor();
        try {
            ProcessBuilder pb = new ProcessBuilder(cmd);
            if (cwd != null) {
                pb.directory(cwd.toFile());
            }
            ChildEnvironment.scrub(pb);
            pb.environment().put("GIT_TERMINAL_PROMPT", "0");
            p = pb.start();
            p.getOutputStream().close();
            Process proc = p;
            Future<String> outF = io.submit(() -> readFully(proc.getInputStream()));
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
        try {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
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

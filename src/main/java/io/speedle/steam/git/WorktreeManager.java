package io.speedle.steam.git;

import io.speedle.steam.util.ChildEnvironment;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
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

    public record WorktreeHandle(
            Path worktreePath,
            String branchName,
            String baseSha
    ) {}

    public record MergeResult(boolean merged, String message) {}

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
     * {@code baseRef} is blank). Gitignored files that exist on disk but are not tracked are
     * treated as dirty so review cannot load untrusted workspace rules.
     */
    public boolean isPathDirtyRelativeTo(Path repoRoot, String baseRef, String relativePath) {
        if (repoRoot == null || relativePath == null || relativePath.isBlank()) {
            return false;
        }
        String normalized = relativePath.replace('\\', '/');
        if (baseRef != null && !baseRef.isBlank()) {
            CmdOut named = runGit(repoRoot, List.of("diff", "--name-only", baseRef.trim(), "--", normalized));
            if (named.exitCode == 0 && containsPath(named.stdout, normalized)) {
                return true;
            }
        } else {
            CmdOut unstaged = runGit(repoRoot, List.of("diff", "--name-only", "HEAD", "--", normalized));
            if (unstaged.exitCode == 0 && containsPath(unstaged.stdout, normalized)) {
                return true;
            }
            CmdOut staged = runGit(repoRoot, List.of("diff", "--name-only", "--cached", "--", normalized));
            if (staged.exitCode == 0 && containsPath(staged.stdout, normalized)) {
                return true;
            }
        }
        CmdOut untracked = runGit(repoRoot, List.of(
                "ls-files", "--others", "--exclude-standard", "--", normalized));
        if (untracked.exitCode == 0 && containsPath(untracked.stdout, normalized)) {
            return true;
        }
        // Gitignored (or otherwise untracked) files still exist on disk and would be read by the
        // rules loader — treat them as untrusted during review.
        Path onDisk = repoRoot.resolve(normalized).normalize();
        if (Files.exists(onDisk)) {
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

    private static boolean containsPath(String stdout, String relativePath) {
        if (stdout == null || stdout.isBlank()) {
            return false;
        }
        for (String line : stdout.split("\\R")) {
            if (relativePath.equals(line.trim().replace('\\', '/'))) {
                return true;
            }
        }
        return false;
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
        return runGitBounded(cwd, args, Integer.MAX_VALUE);
    }

    private static CmdOut runGitBounded(Path cwd, List<String> args, int maxStdoutBytes) {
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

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
        CmdOut out = runGit(repo, List.of("merge-base", "--is-ancestor",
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
                if (target.exitCode != 0 || !baseRef.equals(target.stdout.trim())
                        || !baseSha.equals(currentHeadSha(baseWorktree))) {
                    return new MergeResult(false, "Base checkout changed during verification");
                }
                if (!isTrackedTreeClean(baseWorktree)) {
                    return new MergeResult(false, "Base worktree has uncommitted tracked changes");
                }
                merge = runGit(baseWorktree, List.of("merge", "--ff-only", "--no-overwrite-ignore", verifiedSha));
            }
            return merge.exitCode == 0 ? new MergeResult(true, "Merged " + branch + " into " + baseBranch)
                    : new MergeResult(false, "Cannot integrate queue head: " + (merge.stdout + merge.stderr).trim());
        }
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
        if (maxChars <= 0) {
            return "";
        }
        CmdOut status = runGitBounded(worktree,
                List.of("status", "--porcelain", "-z", "--untracked-files=all"), MAX_STATUS_BYTES);
        if (status.exitCode != 0 || status.stdout.isBlank()) {
            return "";
        }
        List<String> paths = new ArrayList<>();
        for (String entry : status.stdout.split("\0")) {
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
        Path root = worktree.toAbsolutePath().normalize();
        Path file = root.resolve(relative).normalize();
        if (!file.startsWith(root) || Files.isSymbolicLink(file) || !Files.isRegularFile(file)) {
            return "";
        }
        byte[] bytes;
        try (InputStream in = Files.newInputStream(file)) {
            bytes = in.readNBytes(MAX_UNTRACKED_FILE_BYTES);
        } catch (IOException e) {
            return "";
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

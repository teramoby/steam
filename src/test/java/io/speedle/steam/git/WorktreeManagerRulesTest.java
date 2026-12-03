package io.speedle.steam.git;

import static org.assertj.core.api.Assertions.assertThat;

import io.speedle.steam.agent.PromptRulesLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class WorktreeManagerRulesTest {
    @TempDir
    Path tempDir;

    @Test
    void showFileAtRefBoundsGiantBlob() throws Exception {
        Path repo = tempDir.resolve("repo");
        Files.createDirectories(repo);
        initRepo(repo);

        Path rules = repo.resolve(".steam/rules.md");
        Files.createDirectories(rules.getParent());
        // Slightly over the byte cap so truncation is observable without a multi-minute write.
        int overCap = PromptRulesLoader.CHAR_COUNT_SCAN_LIMIT * 4 + 64;
        StringBuilder giant = new StringBuilder(overCap);
        giant.append("HEAD");
        while (giant.length() < overCap) {
            giant.append('A');
        }
        Files.writeString(rules, giant.toString(), StandardCharsets.UTF_8);
        git(repo, "add", ".steam/rules.md");
        git(repo, "commit", "-m", "giant rules");

        WorktreeManager mgr = new WorktreeManager();
        Optional<String> body = mgr.showFileAtRef(repo, "HEAD", ".steam/rules.md");
        assertThat(body).isPresent();
        assertThat(body.get().length())
                .isLessThanOrEqualTo(PromptRulesLoader.CHAR_COUNT_SCAN_LIMIT * 4);
        assertThat(body.get()).startsWith("HEAD");
        assertThat(body.get()).doesNotContain("never-reached-tail");
    }

    @Test
    void isPathDirtyRelativeToDetectsDirtyFileUnderQuotedPath() throws Exception {
        Path repo = tempDir.resolve("repo-quoted");
        Files.createDirectories(repo);
        initRepo(repo);

        Path nested = Files.createDirectories(repo.resolve("docs with space/子目录"));
        Path rules = nested.resolve("rules.md");
        Files.writeString(rules, "trusted", StandardCharsets.UTF_8);
        git(repo, "add", "docs with space/子目录/rules.md");
        git(repo, "commit", "-m", "add unicode spaced path");

        Files.writeString(rules, "dirty", StandardCharsets.UTF_8);

        WorktreeManager mgr = new WorktreeManager();
        assertThat(mgr.isPathDirtyRelativeTo(repo, null, "docs with space/子目录/rules.md")).isTrue();
    }

    @Test
    void isPathDirtyRelativeToDetectsGitignoredUntrackedFile() throws Exception {
        Path repo = tempDir.resolve("repo-ignored");
        Files.createDirectories(repo);
        initRepo(repo);
        Files.writeString(repo.resolve(".gitignore"), ".steam/rules.md\n", StandardCharsets.UTF_8);
        git(repo, "add", ".gitignore");
        git(repo, "commit", "-m", "ignore rules");

        Path rules = repo.resolve(".steam/rules.md");
        Files.createDirectories(rules.getParent());
        Files.writeString(rules, "ignored-but-present", StandardCharsets.UTF_8);

        WorktreeManager mgr = new WorktreeManager();
        assertThat(mgr.isPathDirtyRelativeTo(repo, null, ".steam/rules.md")).isTrue();
        assertThat(mgr.hasUncommittedChanges(repo)).isFalse();
    }

    @Test
    void commitPendingExcludesSteamRunStateButKeepsTrackedRules() throws Exception {
        Path repo = tempDir.resolve("repo-steam-exclude");
        Files.createDirectories(repo);
        initRepo(repo);
        Path rules = repo.resolve(".steam/rules.md");
        Files.createDirectories(rules.getParent());
        Files.writeString(rules, "base rules\n", StandardCharsets.UTF_8);
        git(repo, "add", ".steam/rules.md");
        git(repo, "commit", "-m", "track rules");

        WorktreeManager mgr = new WorktreeManager();
        WorktreeManager.GitContext ctx = mgr.detectContext(repo).orElseThrow();
        WorktreeManager.WorktreeHandle handle = mgr.createWorktree(ctx, "run1", "t1", ctx.headSha());

        Path exclude = Path.of(git(handle.worktreePath(), "rev-parse", "--git-path", "info/exclude").trim());
        if (!exclude.isAbsolute()) {
            exclude = handle.worktreePath().resolve(exclude).normalize();
        }
        String excludeText = Files.readString(exclude);
        assertThat(excludeText).contains(".steam/runs/");
        assertThat(excludeText).contains(".steam/worktrees/");

        Files.createDirectories(handle.worktreePath().resolve(".steam/runs/x"));
        Files.writeString(handle.worktreePath().resolve(".steam/runs/x/t1.last.md"), "READY: decoy\n");
        Files.writeString(handle.worktreePath().resolve("feature.txt"), "ok\n");

        assertThat(mgr.commitPendingAndCheckChanges(
                handle.worktreePath(), handle.baseSha(), "steam(t1): feature")).isTrue();
        String names = git(handle.worktreePath(), "diff", "--name-only", handle.baseSha() + "..HEAD");
        assertThat(names).contains("feature.txt");
        assertThat(names).doesNotContain(".steam/runs");
        assertThat(names).doesNotContain(".last.md");
    }

    @Test
    void commitPendingKeepsTrackedSteamRulesEdits() throws Exception {
        Path repo = tempDir.resolve("repo-steam-rules-edit");
        Files.createDirectories(repo);
        initRepo(repo);
        Path rules = repo.resolve(".steam/rules.md");
        Files.createDirectories(rules.getParent());
        Files.writeString(rules, "original\n", StandardCharsets.UTF_8);
        git(repo, "add", ".steam/rules.md");
        git(repo, "commit", "-m", "track rules");

        WorktreeManager mgr = new WorktreeManager();
        WorktreeManager.GitContext ctx = mgr.detectContext(repo).orElseThrow();
        WorktreeManager.WorktreeHandle handle = mgr.createWorktree(ctx, "run2", "rules", ctx.headSha());

        Files.writeString(handle.worktreePath().resolve(".steam/rules.md"), "worker edit\n", StandardCharsets.UTF_8);
        Files.createDirectories(handle.worktreePath().resolve(".steam/runs/local"));
        Files.writeString(handle.worktreePath().resolve(".steam/runs/local/noise.last.md"), "READY: noise\n");

        assertThat(mgr.commitPendingAndCheckChanges(
                handle.worktreePath(), handle.baseSha(), "steam(rules): edit rules")).isTrue();
        String names = git(handle.worktreePath(), "diff", "--name-only", handle.baseSha() + "..HEAD");
        assertThat(names).contains(".steam/rules.md");
        assertThat(names).doesNotContain(".steam/runs");
        assertThat(git(handle.worktreePath(), "show", "HEAD:.steam/rules.md")).isEqualTo("worker edit\n");
    }

    @Test
    void diffWorkingTreeAgainstBaseIncludesUntrackedFilesButSkipsSteamState() throws Exception {
        Path repo = tempDir.resolve("repo-untracked-diff");
        Files.createDirectories(repo);
        initRepo(repo);

        WorktreeManager mgr = new WorktreeManager();
        WorktreeManager.GitContext ctx = mgr.detectContext(repo).orElseThrow();
        WorktreeManager.WorktreeHandle handle = mgr.createWorktree(ctx, "run-diff", "t1", ctx.headSha());

        // Clear the worktree exclude so this test exercises the explicit Steam-state filter.
        Path exclude = Path.of(git(handle.worktreePath(), "rev-parse", "--git-path", "info/exclude").trim());
        if (!exclude.isAbsolute()) {
            exclude = handle.worktreePath().resolve(exclude).normalize();
        }
        Files.writeString(exclude, "", StandardCharsets.UTF_8);

        Files.writeString(handle.worktreePath().resolve("new-file.txt"), "brand new content\n");
        Files.createDirectories(handle.worktreePath().resolve(".steam/runs/run-diff"));
        Files.writeString(handle.worktreePath().resolve(".steam/runs/run-diff/t1.last.md"), "READY: noise\n");
        Files.createDirectories(handle.worktreePath().resolve(".steam/worktrees/other"));
        Files.writeString(handle.worktreePath().resolve(".steam/worktrees/other/file.txt"), "noise\n");

        String diff = mgr.diffWorkingTreeAgainstBase(handle.worktreePath(), handle.baseSha(), 8_000);
        assertThat(diff).contains("UNTRACKED FILES");
        assertThat(diff).contains("new-file.txt");
        assertThat(diff).contains("brand new content");
        assertThat(diff).doesNotContain(".steam/runs").doesNotContain(".steam/worktrees");
    }

    @Test
    void diffWorkingTreeAgainstBaseTruncatesLargeTrackedPatch() throws Exception {
        Path repo = Files.createDirectories(tempDir.resolve("repo-large-diff"));
        initRepo(repo);
        WorktreeManager mgr = new WorktreeManager();
        WorktreeManager.GitContext ctx = mgr.detectContext(repo).orElseThrow();
        Files.writeString(repo.resolve("README.md"), "new content\n".repeat(100_000));
        Files.writeString(repo.resolve("worker-notes.txt"), "still visible\n");

        String diff = mgr.diffWorkingTreeAgainstBase(repo, ctx.headSha(), 1_000);
        assertThat(diff.length()).isLessThanOrEqualTo(1_000);
        assertThat(diff).contains("diff --git a/README.md", "...[diff truncated]", "still visible");
    }

    @Test
    void commitPendingWorksOnFreshWorktreeWithoutSteamRunState() throws Exception {
        Path repo = tempDir.resolve("repo-fresh-worktree");
        Files.createDirectories(repo);
        initRepo(repo);

        WorktreeManager mgr = new WorktreeManager();
        WorktreeManager.GitContext ctx = mgr.detectContext(repo).orElseThrow();
        WorktreeManager.WorktreeHandle handle = mgr.createWorktree(ctx, "run-fresh", "t1", ctx.headSha());
        assertThat(Files.exists(handle.worktreePath().resolve(".steam/runs"))).isFalse();
        assertThat(Files.exists(handle.worktreePath().resolve(".steam/worktrees"))).isFalse();

        Files.writeString(handle.worktreePath().resolve("fresh.txt"), "fresh\n");

        assertThat(mgr.commitPendingAndCheckChanges(
                handle.worktreePath(), handle.baseSha(), "steam(t1): fresh")).isTrue();
        assertThat(git(handle.worktreePath(), "diff", "--name-only", handle.baseSha() + "..HEAD"))
                .contains("fresh.txt");
    }

    @Test
    void commitPendingResetsRunStateStagedWhenExcludeIsUnavailable() throws Exception {
        Path repo = tempDir.resolve("repo-staged-run-state");
        Files.createDirectories(repo);
        initRepo(repo);

        WorktreeManager mgr = new WorktreeManager();
        WorktreeManager.GitContext ctx = mgr.detectContext(repo).orElseThrow();
        WorktreeManager.WorktreeHandle handle = mgr.createWorktree(ctx, "run-reset", "t1", ctx.headSha());

        Path exclude = Path.of(git(handle.worktreePath(), "rev-parse", "--git-path", "info/exclude").trim());
        if (!exclude.isAbsolute()) {
            exclude = handle.worktreePath().resolve(exclude).normalize();
        }
        Files.writeString(exclude, "", StandardCharsets.UTF_8);

        Files.createDirectories(handle.worktreePath().resolve(".steam/runs/run-reset"));
        Files.writeString(handle.worktreePath().resolve(".steam/runs/run-reset/t1.last.md"), "READY: decoy\n");
        Files.writeString(handle.worktreePath().resolve("feature.txt"), "ok\n");

        assertThat(mgr.commitPendingAndCheckChanges(
                handle.worktreePath(), handle.baseSha(), "steam(t1): feature")).isTrue();
        String names = git(handle.worktreePath(), "diff", "--name-only", handle.baseSha() + "..HEAD");
        assertThat(names).contains("feature.txt");
        assertThat(names).doesNotContain(".steam/runs");
        assertThat(names).doesNotContain(".last.md");
    }

    @Test
    void hasUncommittedChangesMatchesWorkspaceDiffFallbackGate() throws Exception {
        Path repo = tempDir.resolve("repo-clean");
        Files.createDirectories(repo);
        initRepo(repo);

        WorktreeManager mgr = new WorktreeManager();
        assertThat(mgr.hasUncommittedChanges(repo)).isFalse();
        // initRepo creates a single root commit — no HEAD^ yet.
        assertThat(mgr.hasParentCommit(repo)).isFalse();

        Files.writeString(repo.resolve("second.txt"), "y\n", StandardCharsets.UTF_8);
        git(repo, "add", "second.txt");
        git(repo, "commit", "-m", "second");
        assertThat(mgr.hasParentCommit(repo)).isTrue();
        assertThat(mgr.hasUncommittedChanges(repo)).isFalse();

        Files.writeString(repo.resolve("dirty.txt"), "x\n", StandardCharsets.UTF_8);
        assertThat(mgr.hasUncommittedChanges(repo)).isFalse(); // untracked only
        git(repo, "add", "dirty.txt");
        assertThat(mgr.hasUncommittedChanges(repo)).isTrue();
    }

    private static void initRepo(Path repo) throws Exception {
        git(repo, "init", "-b", "main");
        git(repo, "config", "user.email", "steam@localhost");
        git(repo, "config", "user.name", "steam");
        git(repo, "config", "commit.gpgsign", "false");
        git(repo, "config", "core.autocrlf", "false");
        Path noHooks = repo.resolve("no-hooks");
        Files.createDirectories(noHooks);
        git(repo, "config", "core.hooksPath", noHooks.toAbsolutePath().toString());
        Files.writeString(repo.resolve("README.md"), "init\n");
        git(repo, "add", "README.md");
        git(repo, "commit", "-m", "init");
    }

    private static String git(Path cwd, String... args) throws Exception {
        List<String> command = new ArrayList<>();
        command.add("git");
        command.addAll(List.of(args));
        ProcessBuilder pb = new ProcessBuilder(command);
        pb.directory(cwd.toFile());
        pb.environment().put("GIT_CONFIG_GLOBAL", "/dev/null");
        pb.environment().put("GIT_CONFIG_SYSTEM", "/dev/null");
        pb.environment().put("GIT_TERMINAL_PROMPT", "0");
        Process process = pb.start();
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<String> outF = pool.submit(() -> new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8));
            Future<String> errF = pool.submit(() -> new String(process.getErrorStream().readAllBytes(), StandardCharsets.UTF_8));
            if (!process.waitFor(30, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                throw new IllegalStateException("git timed out: " + command);
            }
            String out = outF.get(5, TimeUnit.SECONDS);
            String err = errF.get(5, TimeUnit.SECONDS);
            if (process.exitValue() != 0) {
                throw new IllegalStateException("git " + List.of(args) + " failed (" + process.exitValue() + "): " + err + out);
            }
            return out;
        }
    }
}

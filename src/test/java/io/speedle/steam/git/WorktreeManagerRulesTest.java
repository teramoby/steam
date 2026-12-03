package io.speedle.steam.git;

import static org.assertj.core.api.Assertions.assertThat;

import io.speedle.steam.agent.PromptRulesLoader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SecureDirectoryStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Assumptions;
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
    void trustedTreeResolutionRejectsEscapingAndCyclicLinks() throws Exception {
        Path repo = Files.createDirectories(tempDir.resolve("repo-links"));
        initRepo(repo);
        Path steam = Files.createDirectories(repo.resolve(".steam"));
        try {
            Files.createSymbolicLink(steam.resolve("escape.md"), Path.of("../../repo-links/README.md"));
            Files.createSymbolicLink(steam.resolve("cycle.md"), Path.of("cycle.md"));
        } catch (UnsupportedOperationException | IOException ex) {
            Assumptions.assumeTrue(false, "symlinks not supported: " + ex);
        }
        git(repo, "add", ".steam");
        git(repo, "commit", "-m", "add invalid links");

        WorktreeManager mgr = new WorktreeManager();
        assertThat(mgr.showResolvedFileAtRef(repo, "HEAD", ".steam/escape.md")).isEmpty();
        assertThat(mgr.showResolvedFileAtRef(repo, "HEAD", ".steam/cycle.md")).isEmpty();
    }

    @Test
    void trustedTreeResolutionRejectsAbsoluteLinkTarget() throws Exception {
        Path repo = Files.createDirectories(tempDir.resolve("repo-abs"));
        initRepo(repo);
        Path steam = Files.createDirectories(repo.resolve(".steam"));
        try {
            Files.createSymbolicLink(steam.resolve("abs.md"), Path.of("/etc/passwd"));
        } catch (UnsupportedOperationException | IOException ex) {
            Assumptions.assumeTrue(false, "symlinks not supported: " + ex);
        }
        git(repo, "add", ".steam");
        git(repo, "commit", "-m", "add absolute link");

        assertThat(new WorktreeManager().showResolvedFileAtRef(repo, "HEAD", ".steam/abs.md")).isEmpty();
    }

    @Test
    void trustedTreeResolutionRejectsEscapeThroughSymlinkedDirectory() throws Exception {
        Path repo = Files.createDirectories(tempDir.resolve("repo-dirlink"));
        initRepo(repo);
        Path nested = Files.createDirectories(repo.resolve("nested"));
        Path steam = Files.createDirectories(repo.resolve(".steam"));
        try {
            Files.createSymbolicLink(nested.resolve("escape.md"), Path.of("../../outside.md"));
            Files.createSymbolicLink(steam.resolve("linked"), Path.of("../nested"));
        } catch (UnsupportedOperationException | IOException ex) {
            Assumptions.assumeTrue(false, "symlinks not supported: " + ex);
        }
        Files.writeString(tempDir.resolve("outside.md"), "outside\n", StandardCharsets.UTF_8);
        git(repo, "add", "nested", ".steam");
        git(repo, "commit", "-m", "add directory link");

        WorktreeManager mgr = new WorktreeManager();
        assertThat(mgr.showResolvedFileAtRef(repo, "HEAD", ".steam/linked/escape.md")).isEmpty();
        assertThat(mgr.showResolvedFileAtRef(repo, "HEAD", "nested/escape.md")).isEmpty();
    }

    @Test
    void trustedTreeResolutionFailsClosedOnNullRootOrPath() {
        WorktreeManager.BoundedGitRunner noGit = (cwd, args, limit) -> {
            throw new AssertionError("Git must not run: " + args);
        };

        assertThat(WorktreeManager.showResolvedFileAtRef(null, "HEAD", "rules.md", noGit)).isEmpty();
        assertThat(WorktreeManager.showResolvedFileAtRef(tempDir, "HEAD", null, noGit)).isEmpty();
        assertThat(WorktreeManager.showResolvedFileAtRef(tempDir, null, "rules.md", noGit)).isEmpty();
        assertThat(WorktreeManager.showResolvedFileAtRef(tempDir, " ", "rules.md", noGit)).isEmpty();
        assertThat(new WorktreeManager().showResolvedFileAtRef(null, "HEAD", "rules.md")).isEmpty();
        assertThat(new WorktreeManager().showResolvedFileAtRef(tempDir, "HEAD", null)).isEmpty();
    }

    @Test
    void trustedTreeResolutionFailsClosedWhenGitReturnsNoStdout() {
        for (int exitCode : List.of(128, 0)) {
            var missingOutput = new WorktreeManager.CmdOut(exitCode, null, "");
            var tree = new WorktreeManager.CmdOut(0, "tree-sha\n", "");
            var entry = new WorktreeManager.CmdOut(0, "120000 blob link-sha\trules.md\0", "");

            assertThat(WorktreeManager.showResolvedFileAtRef(tempDir, "HEAD", "rules.md",
                    (cwd, args, limit) -> switch (args.getFirst()) {
                        case "rev-parse" -> tree;
                        case "--literal-pathspecs" -> missingOutput;
                        default -> throw new AssertionError("Unexpected Git command: " + args);
                    })).isEmpty();

            assertThat(WorktreeManager.showResolvedFileAtRef(tempDir, "HEAD", "rules.md",
                    (cwd, args, limit) -> switch (args.getFirst()) {
                        case "rev-parse" -> tree;
                        case "--literal-pathspecs" -> entry;
                        case "cat-file" -> missingOutput;
                        default -> throw new AssertionError("Unexpected Git command: " + args);
                    })).isEmpty();
        }
    }

    @Test
    void trustedTreeResolutionCountsComponentsAddedBySymlinks() {
        for (int depth : List.of(126, 127)) {
            String target = "dir/".repeat(depth) + "rules.md";
            Optional<String> result = WorktreeManager.showResolvedFileAtRef(tempDir, "HEAD", "link.md",
                    (cwd, args, limit) -> switch (args.getFirst()) {
                        case "rev-parse" -> new WorktreeManager.CmdOut(0, "tree-sha\n", "");
                        case "--literal-pathspecs" -> {
                            String path = args.getLast();
                            String entry = path.equals("link.md") ? "120000 blob link-sha"
                                    : path.equals(target) ? "100644 blob rules-sha" : "040000 tree dir-sha";
                            yield new WorktreeManager.CmdOut(0, entry + "\t" + path + "\0", "");
                        }
                        case "cat-file" -> new WorktreeManager.CmdOut(0,
                                args.getLast().equals("link-sha") ? target : "trusted rules", "");
                        default -> throw new AssertionError("Unexpected Git command: " + args);
                    });
            assertThat(result).isEqualTo(depth == 126 ? Optional.of("trusted rules") : Optional.empty());
        }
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
        assertThat(diff.length()).isLessThanOrEqualTo(8_000);
        assertThat(diff).contains("UNTRACKED FILES");
        assertThat(diff).contains("?? new-file.txt");
        if (hasSecureDirectoryStream(handle.worktreePath())) {
            assertThat(diff).contains("--- untracked: new-file.txt", "brand new content");
        } else {
            assertThat(diff).doesNotContain("--- untracked:").doesNotContain("brand new content");
        }
        assertThat(diff).doesNotContain(".steam/runs").doesNotContain(".steam/worktrees");
    }

    @Test
    void diffWorkingTreeAgainstBaseReadsNestedUntrackedRegularFiles() throws Exception {
        Path repo = Files.createDirectories(tempDir.resolve("repo-nested-untracked"));
        initRepo(repo);
        WorktreeManager mgr = new WorktreeManager();
        WorktreeManager.GitContext ctx = mgr.detectContext(repo).orElseThrow();
        WorktreeManager.WorktreeHandle handle = mgr.createWorktree(ctx, "run-nested", "t1", ctx.headSha());
        Path nested = Files.createDirectories(handle.worktreePath().resolve("src/deep/dir name"));
        Files.writeString(nested.resolve("notes.txt"), "nested content\n");

        String diff = mgr.diffWorkingTreeAgainstBase(handle.worktreePath(), handle.baseSha(), 8_000);
        assertThat(diff.length()).isLessThanOrEqualTo(8_000);
        assertThat(diff).contains("UNTRACKED FILES", "?? src/deep/dir name/notes.txt");
        if (hasSecureDirectoryStream(handle.worktreePath())) {
            assertThat(diff).contains("--- untracked: src/deep/dir name/notes.txt", "nested content");
        } else {
            assertThat(diff).doesNotContain("--- untracked:").doesNotContain("nested content");
        }
    }

    @Test
    void confinedSegmentsAcceptsOnlyPlainRelativeComponents() {
        assertThat(WorktreeManager.confinedSegments("a.txt")).containsExactly("a.txt");
        assertThat(WorktreeManager.confinedSegments("src/dir name/b.txt")).containsExactly("src", "dir name", "b.txt");
        for (String rejected : new String[] {null, "", "/abs", "a/../b", "./a", "a//b", "dir/", "..", "a\\b", "a\0b"}) {
            assertThat(WorktreeManager.confinedSegments(rejected)).as(String.valueOf(rejected)).isEmpty();
        }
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
        assertThat(diff).contains("diff --git a/README.md", "...[diff truncated]", "?? worker-notes.txt");
        if (hasSecureDirectoryStream(repo)) {
            assertThat(diff).contains("--- untracked: worker-notes.txt", "still visible");
        } else {
            assertThat(diff).doesNotContain("--- untracked:").doesNotContain("still visible");
        }
    }

    /** Mirrors the production check: untracked snippets are read only through a SecureDirectoryStream. */
    private static boolean hasSecureDirectoryStream(Path dir) throws IOException {
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(dir.toRealPath())) {
            return stream instanceof SecureDirectoryStream;
        }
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

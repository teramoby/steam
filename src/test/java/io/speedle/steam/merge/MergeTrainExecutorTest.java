package io.speedle.steam.merge;

import static io.speedle.steam.merge.MergeTrainExecutor.Status.*;
import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.speedle.steam.git.WorktreeManager;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class MergeTrainExecutorTest {
    @TempDir Path repo;
    private final WorktreeManager git = new WorktreeManager();
    private MergeQueueStore store;
    private MergeTrainExecutor train;

    @BeforeEach
    void init() throws Exception {
        command("init", "-b", "main");
        command("config", "user.name", "Merge Train Test");
        command("config", "user.email", "queue@example.test");
        commit("shared.txt", "original\n");
        store = new MergeQueueStore(repo);
        train = new MergeTrainExecutor(git.detectContext(repo).orElseThrow(), git, store);
    }

    @Test
    void cleanRefreshPreservesReviewAndChecksTheRefreshedTree() throws Exception {
        branch("feature", "feature.txt", "reviewed\n");
        var item = train.enqueue("feature", "main", false, null);
        String advancedBase = commit("base.txt", "new base\n");
        checks(List.of("git", "ls-files", "--error-unmatch", "base.txt", "feature.txt"));

        var result = train.runNext();
        assertEquals(MERGED, result.status(), result.message());
        assertTrue(result.refreshEquivalent());
        assertEquals(result.verifiedHeadSha(), command("rev-parse", "main"));
        assertEquals(item.reviewedHeadSha(), command("rev-parse", "feature"));
        assertEquals(item.reviewedPatchId(), git.patchIdAgainstBase(repo, advancedBase, result.verifiedHeadSha()));
        assertEquals("reviewed\n", Files.readString(repo.resolve("feature.txt")));
        assertTrue(store.list().isEmpty());
        assertEquals(1, command("worktree", "list", "--porcelain").lines().filter(l -> l.startsWith("worktree ")).count());
    }

    @Test
    void successfulGitMergeDoesNotDequeueIfBaseRefIsNotAtVerifiedHead() throws Exception {
        branch("feature", "feature.txt", "reviewed\n");
        train.enqueue("feature", "main", false, null);
        String base = command("rev-parse", "main");
        Path scratch = repo.resolve("scratch.txt");
        Files.writeString(scratch, "untracked notes\n");
        Path hooks = Files.createDirectories(repo.resolve("test-hooks"));
        command("config", "core.hooksPath", hooks.toString());
        Path hook = hooks.resolve("post-merge");
        // Emulate a concurrent ref move after the fast-forward, without a timing race.
        Files.writeString(hook, "#!/bin/sh\n"
                + "test \"$(git symbolic-ref -q HEAD)\" != refs/heads/main || "
                + "git update-ref refs/heads/main ORIG_HEAD\n");
        assertTrue(hook.toFile().setExecutable(true));

        var result = train.runNext();
        assertEquals(HELD_GIT_ERROR, result.status(), result.message());
        assertTrue(result.message().contains("after merge"));
        assertBaseWorktreeRestored(base);
        assertEquals("untracked notes\n", Files.readString(scratch));
        assertEquals(List.of("feature"), store.list().stream().map(MergeQueueItem::id).toList());
    }

    @Test
    void detachedBaseHeadAfterMergeRollsBackBaseRefAndHoldsItem() throws Exception {
        branch("feature", "feature.txt", "reviewed\n");
        train.enqueue("feature", "main", false, null);
        String base = command("rev-parse", "main");
        Path scratch = repo.resolve("scratch.txt");
        Files.writeString(scratch, "untracked notes\n");
        Path hooks = Files.createDirectories(repo.resolve("test-hooks"));
        command("config", "core.hooksPath", hooks.toString());
        Path hook = hooks.resolve("post-merge");
        // Detach the base worktree HEAD after the fast-forward while refs/heads/main stays advanced.
        Files.writeString(hook, "#!/bin/sh\n"
                + "test \"$(git symbolic-ref -q HEAD)\" != refs/heads/main || "
                + "git checkout -q --detach\n");
        assertTrue(hook.toFile().setExecutable(true));

        var result = train.runNext();
        assertEquals(HELD_GIT_ERROR, result.status(), result.message());
        assertTrue(result.message().contains("after merge"));
        assertBaseWorktreeRestored(base);
        assertEquals("untracked notes\n", Files.readString(scratch));
        assertEquals(List.of("feature"), store.list().stream().map(MergeQueueItem::id).toList());
    }

    @Test
    void detachedBaseHeadWithTrackedEditReattachesWithoutResettingIndexOrWorktree() throws Exception {
        branch("feature", "feature.txt", "reviewed\n");
        train.enqueue("feature", "main", false, null);
        String base = command("rev-parse", "main");
        Path hooks = Files.createDirectories(repo.resolve("test-hooks"));
        command("config", "core.hooksPath", hooks.toString());
        Path hook = hooks.resolve("post-merge");
        Files.writeString(hook, "#!/bin/sh\n"
                + "test \"$(git symbolic-ref -q HEAD)\" != refs/heads/main || {\n"
                + "git checkout -q --detach && echo hook-edit > shared.txt\n}\n");
        assertTrue(hook.toFile().setExecutable(true));

        var result = train.runNext();
        assertEquals(HELD_GIT_ERROR, result.status(), result.message());
        assertTrue(result.message().contains("unexpected tracked modifications"), result.message());
        assertEquals(base, command("rev-parse", "refs/heads/main"));
        assertEquals("refs/heads/main", command("symbolic-ref", "HEAD"));
        assertEquals("hook-edit\n", Files.readString(repo.resolve("shared.txt")));
        assertEquals("feature.txt", command("diff", "--cached", "--name-only"));
        assertTrue(store.list().getFirst().held());
    }

    @Test
    void failedBaseRefRollbackReportsVerifiedHeadStillIntegrated() throws Exception {
        branch("feature", "feature.txt", "reviewed\n");
        train.enqueue("feature", "main", false, null);
        String base = command("rev-parse", "main");
        Path hooks = Files.createDirectories(repo.resolve("test-hooks"));
        command("config", "core.hooksPath", hooks.toString());
        Path hook = hooks.resolve("post-merge");
        Files.writeString(hook, "#!/bin/sh\n"
                + "test \"$(git symbolic-ref -q HEAD)\" != refs/heads/main || {\n"
                + "git checkout -q --detach && : > \"$(git rev-parse --git-path refs/heads/main.lock)\"\n}\n");
        assertTrue(hook.toFile().setExecutable(true));

        var result = train.runNext();
        assertEquals(HELD_GIT_ERROR, result.status(), result.message());
        assertTrue(result.message().contains("Rollback of refs/heads/main to " + base.substring(0, 7)
                + " failed; verified head " + result.verifiedHeadSha().substring(0, 7)
                + " is still integrated on refs/heads/main"), result.message());
        assertEquals(result.verifiedHeadSha(), command("rev-parse", "refs/heads/main"));
        assertEquals(List.of("feature"), store.list().stream().map(MergeQueueItem::id).toList());
    }

    @Test
    void unrelatedBaseRefMoveAfterMergeIsHeldAndNotOverwritten() throws Exception {
        branch("feature", "feature.txt", "reviewed\n");
        train.enqueue("feature", "main", false, null);
        Path hooks = Files.createDirectories(repo.resolve("test-hooks"));
        command("config", "core.hooksPath", hooks.toString());
        Path hook = hooks.resolve("post-merge");
        // Point the base ref at a parentless commit that neither is the base nor contains the verified head.
        Files.writeString(hook, "#!/bin/sh\n"
                + "test \"$(git symbolic-ref -q HEAD)\" != refs/heads/main || {\n"
                + "c=$(git -c user.name=hook -c user.email=hook@localhost commit-tree -m unrelated HEAD^{tree})\n"
                + "git update-ref refs/heads/main \"$c\"\n"
                + "echo \"$c\" > \"$(git rev-parse --git-dir)/unrelated-sha\"\n}\n");
        assertTrue(hook.toFile().setExecutable(true));

        var result = train.runNext();
        assertEquals(HELD_GIT_ERROR, result.status(), result.message());
        assertTrue(result.message().contains("unrelated commit"), result.message());
        String unrelated = Files.readString(repo.resolve(".git/unrelated-sha")).strip();
        assertEquals(unrelated, command("rev-parse", "refs/heads/main"));
        assertEquals(List.of("feature"), store.list().stream().map(MergeQueueItem::id).toList());
    }

    @Test
    void descendantAdvanceThatChangesContentIsHeldAndNotOverwritten() throws Exception {
        branch("feature", "feature.txt", "reviewed\n");
        train.enqueue("feature", "main", false, null);
        Path hooks = Files.createDirectories(repo.resolve("test-hooks"));
        command("config", "core.hooksPath", hooks.toString());
        Path hook = hooks.resolve("post-merge");
        // Commit an unchecked content change on top of the fast-forwarded head.
        Files.writeString(hook, "#!/bin/sh\n"
                + "test \"$(git symbolic-ref -q HEAD)\" != refs/heads/main || {\n"
                + "echo unchecked > shared.txt\n"
                + "git -c user.name=hook -c user.email=hook@localhost commit -q -a "
                + "--no-gpg-sign --no-verify -m unchecked\n"
                + "git rev-parse HEAD > \"$(git rev-parse --git-dir)/descendant-sha\"\n}\n");
        assertTrue(hook.toFile().setExecutable(true));

        var result = train.runNext();
        assertEquals(HELD_GIT_ERROR, result.status(), result.message());
        String descendant = Files.readString(repo.resolve(".git/descendant-sha")).strip();
        assertAdvancedPastVerified(result.message(), descendant);
        assertEquals(descendant, command("rev-parse", "refs/heads/main"));
        assertEquals("unchecked\n", Files.readString(repo.resolve("shared.txt")));
        assertEquals(List.of("feature"), store.list().stream().map(MergeQueueItem::id).toList());

        // On retry the queue refreshes onto the descendant and checks that exact tree, so integrating it is
        // an "Already up to date" fast-forward: it must neither misreport the clean checkout nor move main.
        store.release("feature");
        var retry = train.runNext();
        assertEquals(MERGED, retry.status(), retry.message());
        assertEquals(descendant, retry.verifiedHeadSha());
        assertFalse(retry.message().contains("unrelated commit"), retry.message());
        assertFalse(retry.message().contains("tracked modifications"), retry.message());
        assertEquals(descendant, command("rev-parse", "refs/heads/main"));
        assertEquals("refs/heads/main", command("symbolic-ref", "HEAD"));
        assertTrue(store.list().isEmpty());
        assertEquals("unchecked\n", Files.readString(repo.resolve("shared.txt")));
    }

    @Test
    void descendantAdvanceThatChangesContentAndDetachesHeadReattachesWithoutMutation() throws Exception {
        branch("feature", "feature.txt", "reviewed\n");
        train.enqueue("feature", "main", false, null);
        Path hooks = Files.createDirectories(repo.resolve("test-hooks"));
        command("config", "core.hooksPath", hooks.toString());
        Path hook = hooks.resolve("post-merge");
        // Commit an unchecked content change, then detach HEAD at that commit while main still points to it.
        Files.writeString(hook, "#!/bin/sh\n"
                + "test \"$(git symbolic-ref -q HEAD)\" != refs/heads/main || {\n"
                + "echo unchecked > shared.txt\n"
                + "git -c user.name=hook -c user.email=hook@localhost commit -q -a "
                + "--no-gpg-sign --no-verify -m unchecked\n"
                + "git rev-parse HEAD > \"$(git rev-parse --git-dir)/descendant-sha\"\n"
                + "git checkout -q --detach\n}\n");
        assertTrue(hook.toFile().setExecutable(true));

        var result = train.runNext();
        assertEquals(HELD_GIT_ERROR, result.status(), result.message());
        String descendant = Files.readString(repo.resolve(".git/descendant-sha")).strip();
        assertAdvancedPastVerified(result.message(), descendant);
        assertEquals(descendant, command("rev-parse", "refs/heads/main"));
        assertEquals("refs/heads/main", command("symbolic-ref", "HEAD"));
        assertEquals("", command("status", "--porcelain", "--untracked-files=no"));
        assertEquals("unchecked\n", Files.readString(repo.resolve("shared.txt")));
        assertTrue(store.list().getFirst().held());
    }

    @Test
    void descendantAdvanceWithHeadDetachedElsewhereStaysDetached() throws Exception {
        branch("feature", "feature.txt", "reviewed\n");
        train.enqueue("feature", "main", false, null);
        Path hooks = Files.createDirectories(repo.resolve("test-hooks"));
        command("config", "core.hooksPath", hooks.toString());
        Path hook = hooks.resolve("post-merge");
        // main ends at a content-changing descendant, but the detached HEAD sits on a later commit.
        Files.writeString(hook, "#!/bin/sh\n"
                + "test \"$(git symbolic-ref -q HEAD)\" != refs/heads/main || {\n"
                + "echo unchecked > shared.txt\n"
                + "git -c user.name=hook -c user.email=hook@localhost commit -q -a "
                + "--no-gpg-sign --no-verify -m unchecked\n"
                + "git rev-parse HEAD > \"$(git rev-parse --git-dir)/descendant-sha\"\n"
                + "echo later > shared.txt\n"
                + "git -c user.name=hook -c user.email=hook@localhost commit -q -a "
                + "--no-gpg-sign --no-verify -m later\n"
                + "git rev-parse HEAD > \"$(git rev-parse --git-dir)/detached-sha\"\n"
                + "git checkout -q --detach\n"
                + "git update-ref refs/heads/main \"$(cat \"$(git rev-parse --git-dir)/descendant-sha\")\"\n}\n");
        assertTrue(hook.toFile().setExecutable(true));

        var result = train.runNext();
        assertEquals(HELD_GIT_ERROR, result.status(), result.message());
        String descendant = Files.readString(repo.resolve(".git/descendant-sha")).strip();
        String detached = Files.readString(repo.resolve(".git/detached-sha")).strip();
        assertTrue(result.message().contains("with content changes (now " + descendant.substring(0, 7) + ")"),
                result.message());
        assertEquals(descendant, command("rev-parse", "refs/heads/main"));
        assertEquals("HEAD", command("rev-parse", "--symbolic-full-name", "HEAD"));
        assertEquals(detached, command("rev-parse", "HEAD"));
        assertEquals("later\n", Files.readString(repo.resolve("shared.txt")));
        assertTrue(store.list().getFirst().held());
    }

    private void assertAdvancedPastVerified(String message, String descendant) {
        assertTrue(message.contains("advanced past verified head"), message);
        assertTrue(message.contains("with content changes (now " + descendant.substring(0, 7) + ")"), message);
        assertFalse(message.contains("unrelated commit"), message);
        assertFalse(message.contains("tracked modifications"), message);
    }

    @Test
    void postMergeHookTrackedEditWithoutCommitIsHeldAndPreserved() throws Exception {
        branch("feature", "feature.txt", "reviewed\n");
        train.enqueue("feature", "main", false, null);
        Path hooks = Files.createDirectories(repo.resolve("test-hooks"));
        command("config", "core.hooksPath", hooks.toString());
        Path hook = hooks.resolve("post-merge");
        // Leave an uncommitted edit to a tracked file after the fast-forward.
        Files.writeString(hook, "#!/bin/sh\n"
                + "test \"$(git symbolic-ref -q HEAD)\" != refs/heads/main || "
                + "echo hook-edit > shared.txt\n");
        assertTrue(hook.toFile().setExecutable(true));

        var result = train.runNext();
        assertEquals(HELD_GIT_ERROR, result.status(), result.message());
        assertTrue(result.message().contains("Verified head " + result.verifiedHeadSha().substring(0, 7)
                + " is already on refs/heads/main, but the base worktree has unexpected tracked modifications"
                + " after merge"), result.message());
        assertEquals(result.verifiedHeadSha(), command("rev-parse", "refs/heads/main"));
        assertEquals("hook-edit\n", Files.readString(repo.resolve("shared.txt")));
        assertEquals(List.of("feature"), store.list().stream().map(MergeQueueItem::id).toList());
    }

    @Test
    void concurrentTrackedEditInBaseWorktreeIsPreservedOnRollback() throws Exception {
        branch("feature", "feature.txt", "reviewed\n");
        train.enqueue("feature", "main", false, null);
        String base = command("rev-parse", "main");
        Path hooks = Files.createDirectories(repo.resolve("test-hooks"));
        command("config", "core.hooksPath", hooks.toString());
        Path hook = hooks.resolve("post-merge");
        // Rewind the base ref and leave a concurrent edit to a tracked file in the base worktree.
        Files.writeString(hook, "#!/bin/sh\n"
                + "test \"$(git symbolic-ref -q HEAD)\" != refs/heads/main || {\n"
                + "git update-ref refs/heads/main ORIG_HEAD\n"
                + "echo concurrent > shared.txt\n}\n");
        assertTrue(hook.toFile().setExecutable(true));

        var result = train.runNext();
        assertEquals(HELD_GIT_ERROR, result.status(), result.message());
        assertTrue(result.message().contains("unexpected tracked modifications"), result.message());
        assertEquals(base, command("rev-parse", "refs/heads/main"));
        assertEquals("concurrent\n", Files.readString(repo.resolve("shared.txt")));
        assertEquals(List.of("feature"), store.list().stream().map(MergeQueueItem::id).toList());
    }

    @Test
    void untrackedFileAtBaseTrackedPathIsPreservedOnRollback() throws Exception {
        String base = commit("old.txt", "tracked\n");
        command("switch", "-c", "feature");
        command("rm", "-q", "--", "old.txt");
        command("commit", "--no-gpg-sign", "-m", "delete old.txt");
        command("switch", "main");
        train.enqueue("feature", "main", false, null);
        Path hooks = Files.createDirectories(repo.resolve("test-hooks"));
        command("config", "core.hooksPath", hooks.toString());
        Path hook = hooks.resolve("post-merge");
        // Detach HEAD and recreate the deleted path as an untracked file that reset --hard would overwrite.
        Files.writeString(hook, "#!/bin/sh\n"
                + "test \"$(git symbolic-ref -q HEAD)\" != refs/heads/main || {\n"
                + "git checkout -q --detach\n"
                + "echo untracked > old.txt\n}\n");
        assertTrue(hook.toFile().setExecutable(true));

        var result = train.runNext();
        assertEquals(HELD_GIT_ERROR, result.status(), result.message());
        assertTrue(result.message().contains("conflicting untracked or ignored path 'old.txt'"), result.message());
        assertTrue(result.message().contains("inspect HEAD and the base worktree"), result.message());
        assertEquals(base, command("rev-parse", "refs/heads/main"));
        assertEquals("refs/heads/main", command("symbolic-ref", "HEAD"));
        assertEquals("old.txt", command("ls-files", "--others", "--", "old.txt"));
        assertEquals("untracked\n", Files.readString(repo.resolve("old.txt")));
        assertEquals(List.of("feature"), store.list().stream().map(MergeQueueItem::id).toList());
    }

    @Test
    void ignoredFileAtBaseTrackedPathIsPreservedOnRollback() throws Exception {
        String path = "config/generated.json";
        Files.createDirectories(repo.resolve("config"));
        commit(path, "{\"tracked\":true}\n");
        String base = commit(".gitignore", "/" + path + "\n");
        command("switch", "-c", "feature");
        command("rm", "-q", "--", path);
        command("commit", "--no-gpg-sign", "-m", "delete generated config");
        command("switch", "main");
        train.enqueue("feature", "main", false, null);
        Path hooks = Files.createDirectories(repo.resolve("test-hooks"));
        command("config", "core.hooksPath", hooks.toString());
        Path hook = hooks.resolve("post-merge");
        Files.writeString(hook, "#!/bin/sh\n"
                + "test \"$(git symbolic-ref -q HEAD)\" != refs/heads/main || {\n"
                + "git checkout -q --detach && mkdir -p config && "
                + "echo '{\"generated\":true}' > config/generated.json\n}\n");
        assertTrue(hook.toFile().setExecutable(true));

        var result = train.runNext();
        assertEquals(HELD_GIT_ERROR, result.status(), result.message());
        assertTrue(result.message().contains("conflicting untracked or ignored path '" + path + "'"), result.message());
        assertTrue(result.message().contains("inspect HEAD and the base worktree"), result.message());
        assertEquals(base, command("rev-parse", "refs/heads/main"));
        assertEquals("refs/heads/main", command("symbolic-ref", "HEAD"));
        assertEquals(path, command("ls-files", "--others", "--ignored", "--exclude-standard", "--", path));
        assertEquals("{\"generated\":true}\n", Files.readString(repo.resolve(path)));
        assertEquals(List.of("feature"), store.list().stream().map(MergeQueueItem::id).toList());
    }

    private void assertBaseWorktreeRestored(String base) throws Exception {
        assertEquals("refs/heads/main", command("symbolic-ref", "HEAD"));
        assertEquals(base, command("rev-parse", "refs/heads/main"));
        assertEquals("", command("status", "--porcelain", "--untracked-files=no"));
        assertFalse(Files.exists(repo.resolve("feature.txt")));
    }

    @Test
    void successfulGitMergeDequeuesWhenBaseAdvancesToDescendantOfVerifiedHead() throws Exception {
        branch("feature", "feature.txt", "reviewed\n");
        train.enqueue("feature", "main", false, null);
        Path hooks = Files.createDirectories(repo.resolve("test-hooks"));
        command("config", "core.hooksPath", hooks.toString());
        Path hook = hooks.resolve("post-merge");
        // Emulate a benign concurrent advance on top of the fast-forwarded head.
        Files.writeString(hook, "#!/bin/sh\n"
                + "test \"$(git symbolic-ref -q HEAD)\" != refs/heads/main || "
                + "git -c user.name=hook -c user.email=hook@localhost commit -q --allow-empty "
                + "--no-gpg-sign --no-verify -m descendant\n");
        assertTrue(hook.toFile().setExecutable(true));

        var result = train.runNext();
        assertEquals(MERGED, result.status(), result.message());
        String main = command("rev-parse", "main");
        assertNotEquals(result.verifiedHeadSha(), main);
        assertEquals(result.verifiedHeadSha(), command("rev-parse", "main~1"));
        assertEquals("refs/heads/main", command("symbolic-ref", "HEAD"));
        assertTrue(store.list().isEmpty());
    }

    @Test
    void integrationAcceptsFullBaseRefForCheckedOutBase(@TempDir Path verifiedDir) throws Exception {
        branch("feature", "feature.txt", "reviewed\n");
        String head = command("rev-parse", "feature");
        String base = command("rev-parse", "main");
        Path verifiedPath = verifiedDir.resolve("verified");
        command("worktree", "add", verifiedPath.toString(), "feature");
        var handle = new WorktreeManager.WorktreeHandle(verifiedPath, "feature", base);

        var result = git.integrateQueueHead(repo, "feature", head, "refs/heads/main", base, handle, head);

        assertTrue(result.merged(), result.message());
        assertEquals(head, command("rev-parse", "main"));
        assertEquals("refs/heads/main", command("symbolic-ref", "HEAD"));
    }

    @Test
    void conflictIsHeldInPlaceAndDoesNotBlockLaterItems() throws Exception {
        branch("conflict", "shared.txt", "from feature\n");
        branch("second", "second.txt", "second\n");
        branch("third", "third.txt", "third\n");
        var first = train.enqueue("conflict", "main", false, null);
        train.enqueue("second", "main", false, null);
        train.enqueue("third", "main", false, null);
        commit("shared.txt", "from base\n");

        var conflict = train.runNext();
        assertEquals(HELD_CONFLICT, conflict.status(), conflict.message());
        assertEquals(List.of("conflict", "second", "third"), store.list().stream().map(MergeQueueItem::id).toList());
        assertTrue(store.list().getFirst().holdReason().contains("shared.txt"));
        var rest = train.runAll();
        assertEquals(List.of("second", "third"), rest.stream().map(MergeTrainExecutor.Result::id).toList());
        assertEquals(List.of(MERGED, MERGED), rest.stream().map(MergeTrainExecutor.Result::status).toList());
        assertTrue(git.isAncestor(repo, rest.getFirst().verifiedHeadSha(), rest.getLast().verifiedHeadSha()));
        assertEquals("from base\n", Files.readString(repo.resolve("shared.txt")));
        assertEquals(first.reviewedHeadSha(), command("rev-parse", "conflict"));
        assertEquals(EMPTY, train.runNext().status());
    }

    @Test
    void cleanRefreshThatChangesPatchIsHeld() throws Exception {
        branch("feature", "feature.txt", "same independently added content\n");
        train.enqueue("feature", "main", false, null);
        commit("base.txt", "separate base change\n");
        String base = commit("feature.txt", "same independently added content\n");

        var result = train.runNext();
        assertEquals(HELD_PATCH_CHANGED, result.status(), result.message());
        assertTrue(result.message().contains("after refresh"));
        assertEquals(base, command("rev-parse", "main"));
        assertTrue(store.list().getFirst().held());
    }

    @Test
    void checkFailureDoesNotMergeAndReportsCommandAndOutput() throws Exception {
        branch("feature", "feature.txt", "reviewed\n");
        train.enqueue("feature", "main", false, null);
        String base = command("rev-parse", "main");
        checks(List.of("git", "ls-files", "--error-unmatch", "missing.txt"));

        var result = train.runNext();
        assertEquals(HELD_CHECKS_FAILED, result.status(), result.message());
        assertTrue(result.message().contains("--error-unmatch"));
        assertTrue(result.message().contains("did not match any file"));
        assertEquals(result.message(), store.list().getFirst().holdReason());
        assertEquals(base, command("rev-parse", "main"));
        assertFalse(Files.exists(repo.resolve("feature.txt")));
    }

    @Test
    void timedOutCheckHoldsTheItem() throws Exception {
        branch("feature", "feature.txt", "reviewed\n");
        train.enqueue("feature", "main", false, null);
        checks(List.of("sleep", "30"));
        train = new MergeTrainExecutor(git.detectContext(repo).orElseThrow(), git, store, Duration.ofMillis(100));
        var result = train.runNext();
        assertEquals(HELD_CHECKS_FAILED, result.status(), result.message());
        assertTrue(result.message().contains("timed out"));
    }

    @Test
    void reviewedHeadDriftIsHeldBeforeChecks() throws Exception {
        branch("feature", "feature.txt", "reviewed\n");
        train.enqueue("feature", "main", false, null);
        String base = commit("base.txt", "another commit\n");
        command("branch", "-f", "feature", base);
        checks(List.of("does-not-exist"));

        assertEquals(HELD_HEAD_MOVED, train.runNext().status());
        assertEquals("head moved since review", store.list().getFirst().holdReason());
    }

    @Test
    void verifiesSourceRefAgainAfterChecksAndDoesNotMergeOnDrift() throws Exception {
        branch("feature", "feature.txt", "reviewed\n");
        train.enqueue("feature", "main", false, null);
        String base = command("rev-parse", "main");
        checks(List.of("git", "update-ref", "refs/heads/feature", base));

        assertEquals(HELD_HEAD_MOVED, train.runNext().status());
        assertEquals(base, command("rev-parse", "main"));
        assertFalse(Files.exists(repo.resolve("feature.txt")));
    }

    @Test
    void doesNotMergeAnUncheckedResultIfBaseMovesDuringChecks() throws Exception {
        branch("feature", "feature.txt", "reviewed\n");
        branch("other", "other.txt", "another independent commit\n");
        train.enqueue("feature", "main", false, null);
        command("switch", "-c", "integration");
        String other = command("rev-parse", "other");
        checks(List.of("git", "update-ref", "refs/heads/main", other));

        var result = train.runNext();
        assertEquals(HELD_GIT_ERROR, result.status(), result.message());
        assertTrue(result.message().contains("base moved during verification"));
        assertEquals(other, command("rev-parse", "main"));
    }

    @Test
    void checkArgumentsArePassedLiterallyAndUncheckedOutBaseIsUpdated() throws Exception {
        branch("feature", "feature.txt", "reviewed\n");
        var item = train.enqueue("feature", "main", false, null);
        command("switch", "-c", "integration");
        Path marker = repo.resolve("should-not-exist");
        // Substitution and separators in an argument must not execute anything.
        checks(List.of("printf", "%s", "$(touch " + marker + "); touch " + marker));

        var result = train.runNext();
        assertEquals(MERGED, result.status(), result.message());
        assertFalse(result.refreshEquivalent());
        assertFalse(Files.exists(marker));
        assertEquals(item.reviewedHeadSha(), command("rev-parse", "main"));
        assertFalse(Files.exists(repo.resolve("feature.txt")));
    }

    @Test
    void rejectsMalformedCheckCommands() throws Exception {
        Path file = repo.resolve(".steam/checks.json");
        Files.createDirectories(file.getParent());
        for (String config : List.of("{\"checks\":[\"git status\"]}", "[[]]", "[[\"  \"]]",
                "[[1]]", "[[\"/bin/sh\",\"-c\",\"true\"]]", "[] []")) {
            Files.writeString(file, config);
            assertThrows(IOException.class, () -> MergeChecksConfig.load(repo), config);
        }
        Files.writeString(file, "[[\"printf\", \"%s\", \"a ; b\"]]");
        assertEquals(List.of(List.of("printf", "%s", "a ; b")), MergeChecksConfig.load(repo));
    }

    @SafeVarargs
    private final void checks(List<String>... argv) throws IOException {
        Path file = repo.resolve(".steam/checks.json");
        Files.createDirectories(file.getParent());
        new ObjectMapper().writeValue(file.toFile(), Map.of("checks", List.of(argv)));
    }

    private void branch(String name, String file, String content) throws Exception {
        command("switch", "-c", name);
        commit(file, content);
        command("switch", "main");
    }

    private String commit(String file, String text) throws Exception {
        Files.writeString(repo.resolve(file), text);
        command("add", "--", file);
        command("commit", "--no-gpg-sign", "-m", file);
        return command("rev-parse", "HEAD");
    }

    private String command(String... args) throws Exception {
        var argv = new ArrayList<>(List.of("git"));
        argv.addAll(List.of(args));
        var process = new ProcessBuilder(argv).directory(repo.toFile()).redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertEquals(0, process.waitFor(), output);
        return output.strip();
    }
}

package io.speedle.steam.git;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class WorktreeRemoteOperationsTest {

    @TempDir
    Path tmp;

    private final WorktreeManager manager = new WorktreeManager();

    private static String git(Path dir, String... args) throws Exception {
        List<String> cmd = new ArrayList<>(List.of("git", "-c", "user.name=t", "-c", "user.email=t@t",
                "-c", "commit.gpgsign=false", "-c", "init.defaultBranch=main"));
        cmd.addAll(List.of(args));
        Process p = new ProcessBuilder(cmd).directory(dir.toFile()).redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes());
        if (p.waitFor() != 0) {
            throw new IllegalStateException(String.join(" ", cmd) + " failed: " + out);
        }
        return out.trim();
    }

    private Path initRepo(String name) throws Exception {
        Path repo = Files.createDirectories(tmp.resolve(name));
        git(repo, "init", "-q", "-b", "main");
        Files.writeString(repo.resolve("a.txt"), "one\n");
        git(repo, "add", "-A");
        git(repo, "commit", "-q", "-m", "init");
        return repo;
    }

    private Path bare(String name) throws Exception {
        Path bare = Files.createDirectories(tmp.resolve(name));
        git(bare, "init", "-q", "--bare", "-b", "main");
        return bare;
    }

    @Test
    void detectRemoteEmptyWhenNoneAndPrefersOrigin() throws Exception {
        Path repo = initRepo("repo");
        assertThat(manager.detectRemote(repo)).isEmpty();

        Path first = bare("a.git");
        Path origin = bare("o.git");
        git(repo, "remote", "add", "aaa", first.toString());
        assertThat(manager.detectRemote(repo)).hasValueSatisfying(r -> assertThat(r.name()).isEqualTo("aaa"));
        git(repo, "remote", "add", "origin", origin.toString());
        assertThat(manager.detectRemote(repo)).hasValueSatisfying(r -> {
            assertThat(r.name()).isEqualTo("origin");
            assertThat(r.url()).isEqualTo(origin.toString());
        });
    }

    @Test
    void pushBranchPushesHeadAndReportsFailure() throws Exception {
        Path repo = initRepo("repo");
        Path remote = bare("o.git");
        git(repo, "remote", "add", "origin", remote.toString());
        Files.writeString(repo.resolve("b.txt"), "two\n");
        git(repo, "add", "-A");
        git(repo, "commit", "-q", "-m", "second");
        String head = git(repo, "rev-parse", "HEAD");

        WorktreeManager.PushResult ok = manager.pushBranch(repo, "origin", "steam/feature");
        assertThat(ok.pushed()).isTrue();
        assertThat(ok.headSha()).isEqualTo(head);
        assertThat(git(remote, "rev-parse", "refs/heads/steam/feature")).isEqualTo(head);

        WorktreeManager.PushResult bad = manager.pushBranch(repo, "missing", "x");
        assertThat(bad.pushed()).isFalse();
        assertThat(bad.headSha()).isEqualTo(head);
        assertThat(bad.message()).isNotBlank();
    }

    @Test
    void isCleanWorkingTreeDetectsChanges() throws Exception {
        Path repo = initRepo("repo");
        assertThat(manager.isCleanWorkingTree(repo)).isTrue();
        Files.writeString(repo.resolve("a.txt"), "dirty\n");
        assertThat(manager.isCleanWorkingTree(repo)).isFalse();
    }

    @Test
    void syncFastForwardsAndRefusesDirtyTree() throws Exception {
        Path repo = initRepo("repo");
        Path remote = bare("o.git");
        git(repo, "remote", "add", "origin", remote.toString());
        git(repo, "push", "-q", "-u", "origin", "main");

        Path other = tmp.resolve("other");
        git(tmp, "clone", "-q", remote.toString(), "other");
        Files.writeString(other.resolve("c.txt"), "remote\n");
        git(other, "add", "-A");
        git(other, "commit", "-q", "-m", "remote change");
        git(other, "push", "-q", "origin", "main");
        String remoteHead = git(other, "rev-parse", "HEAD");

        Files.writeString(repo.resolve("a.txt"), "dirty\n");
        WorktreeManager.SyncResult refused = manager.syncBranchFromRemote(repo, "origin", "main");
        assertThat(refused.synced()).isFalse();
        assertThat(Files.readString(repo.resolve("a.txt"))).isEqualTo("dirty\n");
        assertThat(git(repo, "rev-parse", "HEAD")).isNotEqualTo(remoteHead);

        git(repo, "checkout", "--", "a.txt");
        WorktreeManager.SyncResult synced = manager.syncBranchFromRemote(repo, "origin", "main");
        assertThat(synced.synced()).isTrue();
        assertThat(synced.headSha()).isEqualTo(remoteHead);
        assertThat(Files.exists(repo.resolve("c.txt"))).isTrue();

        assertThat(manager.syncBranchFromRemote(repo, "origin", "HEAD").synced()).isFalse();
    }
}

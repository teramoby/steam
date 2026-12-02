package io.speedle.steam.pr;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class PrProgressStoreTest {
    @TempDir Path temp;
    private Path repo;
    private PrProgressStore store;

    @BeforeEach
    void setUp() throws Exception {
        repo = Files.createDirectory(temp.resolve("repo"));
        git(repo, "init", "-b", "main");
        Files.writeString(repo.resolve("README"), "x\n");
        git(repo, "add", ".");
        git(repo, "commit", "-m", "init");
        store = new PrProgressStore(repo);
    }

    @Test
    void keysByIssueAndPrNotSharedTaskNameAndSavesAtomically() throws Exception {
        var alpha = new PrProgressStore.Progress(
                "implement", 16, 26, "https://example/pull/26", "steam/run-a/implement", "abc",
                3, "Review round 3 revised", "detail", "2026-01-01T00:00:00Z", "alpha", "fp-a");
        var beta = new PrProgressStore.Progress(
                "implement", 16, 27, "https://example/pull/27", "steam/run-b/implement", "def",
                1, "PR published", "other", "2026-01-01T00:00:01Z", "beta", "fp-b");
        store.save(alpha);
        store.save(beta);

        assertThat(store.load(16, 26, null)).contains(alpha);
        assertThat(store.load(16, 27, null)).contains(beta);
        assertThat(store.findResumable(16, "implement", "steam/run-b/implement")).contains(beta);
        assertThat(store.root().resolve("issue-16-pr-26.json")).exists();
        assertThat(store.root().resolve("issue-16-pr-27.json")).exists();
        try (var stream = Files.list(store.root())) {
            assertThat(stream.filter(path -> path.getFileName().toString().endsWith(".tmp")).count()).isZero();
        }
    }

    private static void git(Path dir, String... args) throws Exception {
        List<String> command = new ArrayList<>();
        command.add("git");
        command.addAll(List.of(args));
        var builder = new ProcessBuilder(command).directory(dir.toFile()).redirectErrorStream(true);
        builder.environment().put("GIT_AUTHOR_NAME", "Steam test");
        builder.environment().put("GIT_AUTHOR_EMAIL", "steam@localhost");
        builder.environment().put("GIT_COMMITTER_NAME", "Steam test");
        builder.environment().put("GIT_COMMITTER_EMAIL", "steam@localhost");
        Process process = builder.start();
        String output = new String(process.getInputStream().readAllBytes());
        if (process.waitFor() != 0) {
            throw new IllegalStateException(output);
        }
    }
}

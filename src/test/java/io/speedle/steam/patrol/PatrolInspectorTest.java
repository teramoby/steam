package io.speedle.steam.patrol;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import io.speedle.steam.agent.CooldownStore;
import io.speedle.steam.merge.MergeQueueItem;
import io.speedle.steam.merge.MergeQueueStore;
import io.speedle.steam.model.FailureKind;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class PatrolInspectorTest {
    @TempDir Path repo;
    private static final Instant NOW = Instant.now();
    private static final Duration THRESHOLD = Duration.ofHours(1);
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);

    @Test
    void cleanRepositoryHasNoFindingsAndDoesNotCreateSteamFiles() throws Exception {
        initGit();
        var before = snapshot();
        var report = inspector().inspect(false);
        assertThat(report.findings()).isEmpty();
        assertThat(report.checkedAtUtc()).isEqualTo(NOW);
        assertThat(snapshot()).isEqualTo(before);
    }

    @Test
    void reportsLocalFindingsWithoutCreatingLocksOrChangingAnyFiles() throws Exception {
        initGit();
        Path linked = repo.resolve("linked");
        git("worktree", "add", "--detach", linked.toString());
        Path repoTree = Files.createDirectories(repo.resolve(".steam/worktrees/old\nworker"));
        Path commonTree = Files.createDirectories(repo.resolve(".git/steam-worktrees/old-common"));
        Path runs = Files.createDirectories(repo.resolve(".steam/runs"));
        Path orphanLog = Files.writeString(runs.resolve("orphan.log"), "not included in findings");
        Path completed = Files.writeString(runs.resolve("completed.log"), "just a log");
        Files.writeString(runs.resolve("completed.last.md"), "READY");
        for (Path path : List.of(repoTree, commonTree, orphanLog, completed)) {
            Files.setLastModifiedTime(path, FileTime.from(NOW.minus(Duration.ofHours(2))));
        }
        Files.writeString(runs.resolve("live.log"), "still active");
        Files.createDirectories(linked.resolve(".steam"));
        // Point a scoped check at a linked worktree below as well, proving git-common-dir is followed.
        String sha = git("rev-parse", "HEAD").strip();
        long now = NOW.getEpochSecond();
        var held = new MergeQueueItem("held", "held", "main", sha, null,
                false, true, "review\u001b[1m\nneeded", now, null);
        var ready = new MergeQueueItem("ready", "main", "main", sha, null,
                false, false, null, now, null);
        git("branch", "priority");
        var oldHead = new MergeQueueItem("old-priority", "priority", "main", sha, null,
                true, false, null, now - 7200, null);
        // Publish a snapshot without setting up any of the store's lock files.
        new ObjectMapper().writeValue(repo.resolve(".steam/merge-queue.json").toFile(),
                List.of(held, ready, oldHead));
        cooldowns().record("worker", FailureKind.RATE_LIMITED, 120, "private reason");
        var before = snapshot();

        var findings = inspector().inspect(false).findings();
        assertThat(findings).anySatisfy(f -> {
            assertThat(f.category()).isEqualTo("worktree");
            assertThat(f.subject()).endsWith("old\\nworker");
        }).anyMatch(f -> f.subject().endsWith("old-common"))
                .anyMatch(f -> f.subject().endsWith("orphan.log") && f.severity() == PatrolFinding.Severity.WARN)
                .anyMatch(f -> f.subject().endsWith("completed.log") && f.severity() == PatrolFinding.Severity.INFO)
                .anyMatch(f -> f.subject().endsWith("live.log") && f.severity() == PatrolFinding.Severity.INFO)
                .anySatisfy(f -> {
                    assertThat(f.category()).isEqualTo("cooldown");
                    assertThat(f.message()).containsPattern("cooldown resets in \\d+s").doesNotContain("private reason");
                }).anySatisfy(f -> {
                    assertThat(f.subject()).isEqualTo("held");
                    assertThat(f.message()).isEqualTo("Held: review\\u{1B}[1m\\nneeded");
                }).anyMatch(f -> f.subject().equals("ready") && f.message().startsWith("Ready"))
                .anyMatch(f -> f.subject().equals("old-priority") && f.message().startsWith("Stale queue head"));
        assertThat(new PatrolInspector(linked, cooldowns(), THRESHOLD, CLOCK).inspect(false).findings())
                .anyMatch(f -> f.subject().endsWith("old-common"));
        assertThat(snapshot()).isEqualTo(before);
    }

    @Test
    void detectsPrunableWorktreeAndMismatchedQueueHead() throws Exception {
        initGit();
        Path missing = repo.resolve("missing");
        git("worktree", "add", "-b", "missing-branch", missing.toString());
        Files.delete(missing.resolve(".git"));
        Files.delete(missing);
        var store = new MergeQueueStore(repo);
        store.add(new MergeQueueItem("moved", "main", "main", "wrong-sha", null,
                false, false, null, NOW.getEpochSecond(), null));
        var findings = inspector().inspect(false).findings();
        assertThat(findings.getFirst().severity()).isEqualTo(PatrolFinding.Severity.CRITICAL);
        assertThat(findings.getFirst().message()).contains("no longer matches");
        assertThat(findings).anyMatch(f -> f.subject().endsWith("/missing") && f.message().contains("prunable"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void headVerificationFailureDoesNotHideOtherQueueItems(boolean interrupted) throws Exception {
        var store = new MergeQueueStore(repo);
        long now = NOW.getEpochSecond();
        store.add(new MergeQueueItem("head", "head", "main", "sha", null, false, false, null, now, null));
        store.add(new MergeQueueItem("held", "held", "main", "sha", null, false, true, null, now, null));
        store.add(new MergeQueueItem("ready", "ready", "main", "sha", null, false, false, null, now, null));
        var before = snapshot();
        var inspector = new PatrolInspector(repo, cooldowns(), THRESHOLD, CLOCK, (cwd, timeout, argv) ->
                switch (argv.get(2)) {
                    case "rev-parse" -> argv.getLast().equals("--show-toplevel")
                            ? repo.toString() : repo.resolve(".git").toString();
                    case "worktree" -> "";
                    case "for-each-ref" -> {
                        if (interrupted) throw new InterruptedException();
                        throw new IOException("branch lookup failed");
                    }
                    default -> throw new AssertionError(argv);
                });
        PatrolReport report;
        try {
            report = inspector.inspect(false);
            assertThat(Thread.currentThread().isInterrupted()).isEqualTo(interrupted);
        } finally {
            Thread.interrupted();
        }
        assertThat(report.findings()).allMatch(f -> f.severity() == PatrolFinding.Severity.WARN)
                .extracting(PatrolFinding::message).containsExactly(
                        "Could not verify the queue head against its reviewed branch", "Held", "Ready and waiting to run");
        assertThat(snapshot()).isEqualTo(before);
    }

    @Test
    void githubIsOptInAndUsesOnlyBoundedReadCommand() throws Exception {
        var commands = new java.util.ArrayList<List<String>>();
        var inspector = new PatrolInspector(repo, cooldowns(), THRESHOLD, CLOCK, (cwd, timeout, argv) -> {
            if (argv.getFirst().equals("git")) return argv.get(2).equals("rev-parse") ? repo.toString() : "";
            commands.add(argv);
            assertThat(cwd).isEqualTo(repo);
            assertThat(timeout).isEqualTo(Duration.ofSeconds(10));
            return """
                    [{"number":42,"title":"unsafe\\u001Btitle","mergeable":"CONFLICTING","isDraft":false,
                      "statusCheckRollup":[{"state":"FAILURE"}]}]
                    """;
        });
        assertThat(inspector.inspect(false).findings()).isEmpty();
        assertThat(commands).isEmpty();
        assertThat(inspector.inspect(true).findings()).extracting(PatrolFinding::message)
                .containsExactly("Merge conflicts", "Failing checks");
        assertThat(commands).containsExactly(List.of("gh", "pr", "list", "--state", "open",
                "--limit", "101",
                "--json", "number,title,headRefName,mergeable,isDraft,statusCheckRollup"));
    }

    @ParameterizedTest
    @ValueSource(ints = {100, 101})
    void warnsWhenOpenPrsExceedInspectionLimit(int count) throws Exception {
        var prs = new ObjectMapper().createArrayNode();
        for (int number = 1; number <= count; number++) {
            prs.addObject().put("number", number).put("title", "PR " + number)
                    .put("mergeable", "MERGEABLE").put("isDraft", false).putArray("statusCheckRollup");
        }
        var inspector = new PatrolInspector(repo, cooldowns(), THRESHOLD, CLOCK, (cwd, timeout, argv) -> {
            if (argv.getFirst().equals("git")) return argv.get(2).equals("rev-parse") ? repo.toString() : "";
            return prs.toString();
        });

        var findings = inspector.inspect(true).findings();
        if (count == 100) {
            assertThat(findings).isEmpty();
        } else {
            assertThat(findings).containsExactly(new PatrolFinding(PatrolFinding.Severity.WARN,
                    "github", "Open PR coverage",
                    "GitHub PR inspection was truncated at 100 open PRs. Additional open PRs were not checked.",
                    "Use gh pr list --state open with a larger --limit to inspect remaining PRs"));
        }
    }

    @Test
    void missingGithubCliDegradesWithoutPrintingRawErrors() throws Exception {
        var inspector = new PatrolInspector(repo, cooldowns(), THRESHOLD, CLOCK,
                (cwd, timeout, argv) -> {
                    if (!argv.getFirst().equals("git")) throw new IOException("raw diagnostic");
                    return argv.get(2).equals("rev-parse") ? repo.toString() : "";
                });
        assertThat(inspector.inspect(true).findings()).singleElement().satisfies(f -> {
            assertThat(f.severity()).isEqualTo(PatrolFinding.Severity.WARN);
            assertThat(f.message()).isEqualTo("Open PR check unavailable");
        });
    }

    @Test
    void readCommandDrainsOutputThatClosesJustAfterTheProcessExits() throws Exception {
        // The shell exits immediately but a background child keeps stdout open past the command
        // deadline; the post-exit grace window must still deliver the buffered output.
        String output = PatrolInspector.runReadCommand(repo, Duration.ofMillis(200),
                List.of("/bin/sh", "-c", "printf hello; ( sleep 0.3 ) &"));
        assertThat(output).isEqualTo("hello");
    }

    @Test
    void readCommandStillFailsAndKillsACommandThatOutlivesItsTimeout() {
        long started = System.nanoTime();
        assertThatThrownBy(() -> PatrolInspector.runReadCommand(repo, Duration.ofMillis(150),
                List.of("/bin/sh", "-c", "sleep 5")))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("failed or timed out");
        assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(3));
    }

    @Test
    void githubTitlesLoseBidiAndZeroWidthCharactersInReportAndJson() throws Exception {
        var inspector = new PatrolInspector(repo, cooldowns(), THRESHOLD, CLOCK, (cwd, timeout, argv) -> {
            if (argv.getFirst().equals("git")) return argv.get(2).equals("rev-parse") ? repo.toString() : "";
            return """
                    [{"number":7,"title":"evil\\u202Etitle\\u200B\\uFEFFx","mergeable":"CONFLICTING",
                      "isDraft":false,"statusCheckRollup":[]}]
                    """;
        });
        var report = inspector.inspect(true);
        assertThat(report.findings()).singleElement().satisfies(finding ->
                assertThat(finding.subject()).isEqualTo("#7 eviltitlex"));
        String json = new ObjectMapper().registerModule(new JavaTimeModule())
                .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
                .writeValueAsString(report);
        assertThat(json).contains("#7 eviltitlex")
                .doesNotContain(new String(Character.toChars(0x202E)),
                        new String(Character.toChars(0x200B)),
                        new String(Character.toChars(0xFEFF)));
    }

    @Test
    void findingFieldsAreLengthCappedWithoutSplittingSurrogatePairs() {
        PatrolFinding ascii = new PatrolFinding(PatrolFinding.Severity.WARN, "github",
                "#1 " + "a".repeat(400), "message", "action");
        assertThat(ascii.subject()).hasSize(160).endsWith("...");

        String emoji = new String(Character.toChars(0x1F600)).repeat(400);
        PatrolFinding unicode = new PatrolFinding(PatrolFinding.Severity.WARN, "github", emoji, "message", "action");
        assertThat(unicode.subject().codePointCount(0, unicode.subject().length())).isEqualTo(160);
        assertThat(unicode.subject()).endsWith("...");
    }

    @Test
    void agentPromptContainsOnlyFixedFindingLabelsAndSuggestions() {
        var report = new PatrolReport(NOW, List.of(new PatrolFinding(PatrolFinding.Severity.WARN,
                "merge-queue", "sensitive-branch", "untrusted hold reason", "Review the hold")), Map.of());
        assertThat(PatrolSummarizer.prompt(report)).contains("WARN merge-queue: Review the hold")
                .doesNotContain("sensitive-branch", "untrusted hold reason", NOW.toString());
    }

    private PatrolInspector inspector() {
        return new PatrolInspector(repo, cooldowns(), THRESHOLD, CLOCK);
    }

    private CooldownStore cooldowns() {
        return new CooldownStore(repo.resolve("cooldowns.json"));
    }

    private void initGit() throws Exception {
        git("init", "-b", "main");
        git("-c", "user.name=Test", "-c", "user.email=test@example.com", "commit", "--allow-empty", "-m", "initial");
    }

    private String git(String... args) throws Exception {
        var argv = new java.util.ArrayList<>(List.of("git"));
        argv.addAll(List.of(args));
        var process = new ProcessBuilder(argv).directory(repo.toFile()).redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(process.waitFor()).as(output).isZero();
        return output;
    }

    private Map<Path, FileSnapshot> snapshot() throws IOException {
        Map<Path, FileSnapshot> snapshot = new HashMap<>();
        try (var paths = Files.walk(repo)) {
            for (Path path : paths.toList()) {
                String bytes = Files.isRegularFile(path) ? java.util.HexFormat.of().formatHex(Files.readAllBytes(path)) : "";
                snapshot.put(path, new FileSnapshot(Files.getLastModifiedTime(path), bytes));
            }
        }
        return snapshot;
    }

    private record FileSnapshot(FileTime time, String bytes) {}
}

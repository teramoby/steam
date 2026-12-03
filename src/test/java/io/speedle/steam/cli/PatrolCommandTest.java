package io.speedle.steam.cli;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.speedle.steam.agent.AgentRegistry;
import io.speedle.steam.agent.CooldownStore;
import io.speedle.steam.agent.TeamConfigStore.EffectiveTeam;
import io.speedle.steam.model.FailureKind;
import io.speedle.steam.model.TeamConfig;
import io.speedle.steam.patrol.PatrolFinding;
import io.speedle.steam.patrol.PatrolReport;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import picocli.CommandLine;

class PatrolCommandTest {
    @TempDir Path workspace;
    private static final Instant NOW = Instant.parse("2030-01-01T00:00:00Z");
    private final StringWriter out = new StringWriter();

    @Test
    void rootWiresPatrolAndHealthyTextIsExact() throws Exception {
        var root = new CommandLine(new SteamCommand());
        assertThat(root.getSubcommands()).containsKey("patrol");
        initGit();
        // A young unfinished run is INFO only and must not change healthy text.
        Path runs = Files.createDirectories(workspace.resolve(".steam/runs"));
        Files.writeString(runs.resolve("live.log"), "");
        assertThat(execute(new PatrolCommand(store(), Clock.systemUTC()))).isZero();
        assertThat(out.toString().strip()).isEqualTo("patrol: nothing to do");
    }

    @Test
    void unresolvedGitWarnsAndStillScansLocalArtifactsAndCooldowns() throws Exception {
        Path runs = Files.createDirectories(workspace.resolve(".steam/runs"));
        Files.writeString(runs.resolve("old.log"), "");
        var store = store();
        store.record("worker", FailureKind.RATE_LIMITED, 120, "private reason");
        assertThat(execute(new PatrolCommand(store, Clock.offset(Clock.systemUTC(), Duration.ofSeconds(2))),
                "--stale-minutes", "0")).isZero();
        assertThat(out.toString()).contains(
                "WARN [repo] " + workspace + ": Could not resolve Git repository state",
                "Check that git is installed and the checkout is a Git repository",
                "WARN [run]", "WARN [cooldown]").doesNotContain("patrol: nothing to do");
        // The degraded scope is its own footer, not a suffix on the first sorted (cooldown) finding.
        List<String> lines = out.toString().lines().toList();
        assertThat(lines).hasSize(4).last().isEqualTo(PatrolCommand.GIT_SCOPE_FOOTER);
        assertThat(lines.getFirst()).startsWith("WARN [cooldown]");
        assertThat(lines.subList(0, 3)).noneMatch(line -> line.contains("Git checks skipped"));
    }

    @Test
    void degradedGitFooterStaysWithinLineCap() throws Exception {
        Path runs = Files.createDirectories(workspace.resolve(".steam/runs"));
        for (int i = 0; i < 3; i++) Files.writeString(runs.resolve("old-" + i + ".log"), "");
        var store = store();
        store.record("worker", FailureKind.RATE_LIMITED, 120, "private reason");
        var clock = Clock.offset(Clock.systemUTC(), Duration.ofSeconds(2));
        assertThat(execute(new PatrolCommand(store, clock), "--stale-minutes", "0", "--max-lines", "2")).isZero();
        List<String> lines = out.toString().lines().toList();
        assertThat(lines).hasSize(2).last().isEqualTo(PatrolCommand.GIT_SCOPE_FOOTER);
        assertThat(lines.getFirst()).startsWith("WARN [cooldown]");

        // At cap 1 the degraded scope notice still wins the only line over the first sorted finding.
        out.getBuffer().setLength(0);
        assertThat(execute(new PatrolCommand(store, clock), "--stale-minutes", "0", "--max-lines", "1")).isZero();
        assertThat(out.toString().lines().toList()).containsExactly(PatrolCommand.GIT_SCOPE_FOOTER);

        out.getBuffer().setLength(0);
        assertThat(execute(new PatrolCommand(store, clock), "--stale-minutes", "0", "--max-lines", "1",
                "--watch", "1", "--max-iterations", "1")).isZero();
        assertThat(out.toString().lines().toList()).singleElement().asString()
                .startsWith("[").endsWith("] " + PatrolCommand.GIT_SCOPE_FOOTER);

        out.getBuffer().setLength(0);
        assertThat(execute(new PatrolCommand(store, clock), "--stale-minutes", "0", "--json")).isZero();
        assertThat(out.toString()).doesNotContain(PatrolCommand.GIT_SCOPE_FOOTER);
        assertThat(new ObjectMapper().readTree(out.toString()).at("/summary/gitResolved").asBoolean(true)).isFalse();
    }

    @Test
    void textCapsLinesAndSortsBySeverity() throws Exception {
        Path runs = Files.createDirectories(workspace.resolve(".steam/runs"));
        for (int i = 0; i < 18; i++) Files.writeString(runs.resolve("run-" + i + "\n.log"), "");
        initGit();
        Files.writeString(workspace.resolve(".steam/merge-queue.json"), """
                [{"id":"head","branch":"missing","baseBranch":"main","reviewedHeadSha":"old"}]
                """);
        assertThat(execute(new PatrolCommand(store(), Clock.fixed(NOW, ZoneOffset.UTC)))).isZero();
        List<String> lines = out.toString().lines().toList();
        assertThat(lines).hasSize(15).first().asString().startsWith("CRITICAL [merge-queue]");
        assertThat(lines.subList(1, 15)).allMatch(line -> line.startsWith("WARN [run]") && line.contains("\\n.log"));
    }

    @Test
    void jsonIsASingleStructuredReportEvenWithTextLineLimit() throws Exception {
        initGit();
        var store = store();
        store.record("worker\u001B", FailureKind.RATE_LIMITED, 120, "omit me");
        assertThat(execute(new PatrolCommand(store, Clock.systemUTC()), "--json", "--max-lines", "1")).isZero();
        var json = new ObjectMapper().readTree(out.toString());
        assertThat(out.toString().lines()).hasSize(1);
        assertThat(Instant.parse(json.path("checkedAtUtc").asText())).isBeforeOrEqualTo(Instant.now());
        assertThat(json.path("summary").path("warn").asInt()).isOne();
        assertThat(json.path("findings").get(0).path("subject").asText()).isEqualTo("worker\\u{1B}");
        assertThat(out.toString()).doesNotContain("omit me");
    }

    @Test
    void watchEmitsTwoTimestampedJsonSnapshotsAndStops() throws Exception {
        initGit();
        assertThat(execute(new PatrolCommand(store(), Clock.systemUTC()),
                "--json", "--watch", "1", "--max-iterations", "2")).isZero();
        List<String> lines = out.toString().lines().toList();
        assertThat(lines).hasSize(2);
        var mapper = new ObjectMapper();
        Instant first = Instant.parse(mapper.readTree(lines.getFirst()).path("checkedAtUtc").asText());
        Instant second = Instant.parse(mapper.readTree(lines.getLast()).path("checkedAtUtc").asText());
        assertThat(second).isAfter(first);
    }

    @Test
    void watchSummarizesOnceWhenOnlyFindingMessagesChange() throws Exception {
        initGit();
        var store = store();
        store.record("worker", FailureKind.RATE_LIMITED, 120, "private reason");
        List<PatrolReport> summarized = new ArrayList<>();
        var command = new PatrolCommand(store, Clock.systemUTC(), report -> {
            summarized.add(report);
            return "advice";
        });
        assertThat(execute(command, "--summarize", "--json", "--watch", "1", "--max-iterations", "2")).isZero();
        var mapper = new ObjectMapper();
        var lines = out.toString().lines().toList();
        assertThat(lines).hasSize(2);
        assertThat(mapper.readTree(lines.get(0)).at("/findings/0/message").asText())
                .isNotEqualTo(mapper.readTree(lines.get(1)).at("/findings/0/message").asText());
        assertThat(summarized).hasSize(1);
    }

    @Test
    void watchSummarizesAgainWhenActionableSubjectsChange() throws Exception {
        initGit();
        var store = store();
        store.record("worker", FailureKind.RATE_LIMITED, 120, "private reason");
        List<PatrolReport> summarized = new ArrayList<>();
        var command = new PatrolCommand(store, Clock.systemUTC(), report -> {
            if (summarized.isEmpty()) store.record("another", FailureKind.RATE_LIMITED, 120, "private reason");
            summarized.add(report);
            return "advice";
        });
        assertThat(execute(command, "--summarize", "--watch", "1", "--max-iterations", "2")).isZero();
        assertThat(summarized).hasSize(2);
        assertThat(summarized.getFirst().findings()).extracting(PatrolFinding::subject).containsExactly("worker");
        assertThat(summarized.getLast().findings()).extracting(PatrolFinding::subject)
                .containsExactly("another", "worker");
    }

    @Test
    void workerStallFlagIsOptInAndReachesEngineOptions() {
        var root = new CommandLine(new SteamCommand());
        var registry = new AgentRegistry(store(), List.of(), List.of());
        var team = new EffectiveTeam(TeamConfig.autoDefaults(), registry);
        var run = (SteamCommand.RunSubcommand) root.getSubcommands().get("run").getCommand();
        run.common.cwd = workspace;
        assertThat(run.common.toEngineOptions(team, 2, true).stallTimeout()).isNull();
        root.parseArgs("run", "--stall-timeout", "17", "goal");
        assertThat(run.common.toEngineOptions(team, 2, true).stallTimeout()).isEqualTo(Duration.ofSeconds(17));
    }

    private CooldownStore store() {
        return new CooldownStore(workspace.resolve("cooldowns.json"));
    }

    private void initGit() throws Exception {
        var git = new ProcessBuilder("git", "init", "-b", "main").directory(workspace.toFile()).start();
        assertThat(git.waitFor()).isZero();
    }

    private int execute(PatrolCommand command, String... args) {
        var argv = new java.util.ArrayList<>(List.of("-C", workspace.toString()));
        argv.addAll(List.of(args));
        return new CommandLine(command).setOut(new PrintWriter(out, true))
                .setErr(new PrintWriter(new StringWriter(), true)).execute(argv.toArray(String[]::new));
    }
}

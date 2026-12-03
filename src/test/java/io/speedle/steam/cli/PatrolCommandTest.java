package io.speedle.steam.cli;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.speedle.steam.agent.AgentRegistry;
import io.speedle.steam.agent.CooldownStore;
import io.speedle.steam.model.FailureKind;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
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
        // A young unfinished run is INFO only and must not change healthy text.
        Path runs = Files.createDirectories(workspace.resolve(".steam/runs"));
        Files.writeString(runs.resolve("live.log"), "");
        assertThat(execute(new PatrolCommand(store(), Clock.systemUTC()))).isZero();
        assertThat(out.toString().strip()).isEqualTo("patrol: nothing to do");
    }

    @Test
    void textCapsLinesAndSortsBySeverity() throws Exception {
        Path runs = Files.createDirectories(workspace.resolve(".steam/runs"));
        for (int i = 0; i < 18; i++) Files.writeString(runs.resolve("run-" + i + "\n.log"), "");
        var git = new ProcessBuilder("git", "init", "-b", "main").directory(workspace.toFile()).start();
        assertThat(git.waitFor()).isZero();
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
    void workerStallFlagIsOptInAndReachesEngineOptions() {
        var root = new CommandLine(new SteamCommand());
        var registry = new AgentRegistry(store(), List.of(), List.of());
        var run = (SteamCommand.RunSubcommand) root.getSubcommands().get("run").getCommand();
        run.common.cwd = workspace;
        assertThat(run.common.toEngineOptions(registry, 2, true).stallTimeout()).isNull();
        root.parseArgs("run", "--stall-timeout", "17", "goal");
        assertThat(run.common.toEngineOptions(registry, 2, true).stallTimeout()).isEqualTo(Duration.ofSeconds(17));
    }

    private CooldownStore store() {
        return new CooldownStore(workspace.resolve("cooldowns.json"));
    }

    private int execute(PatrolCommand command, String... args) {
        var argv = new java.util.ArrayList<>(List.of("-C", workspace.toString()));
        argv.addAll(List.of(args));
        return new CommandLine(command).setOut(new PrintWriter(out, true))
                .setErr(new PrintWriter(new StringWriter(), true)).execute(argv.toArray(String[]::new));
    }
}

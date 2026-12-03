package io.speedle.steam.cli;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.speedle.steam.agent.AgentRegistry;
import io.speedle.steam.agent.CooldownStore;
import io.speedle.steam.model.ModelOptions;
import io.speedle.steam.model.TeamConfig;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import picocli.CommandLine;

/**
 * Black-box Picocli tests for per-role model and effort flags on {@link SteamCommand}.
 * Uses isolated {@link TempDir} workspaces and local read-only {@code inspectFast()} paths
 * without launching any live agents or modifying user home files.
 */
class TeamModelOptionsCommandTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    @TempDir
    Path tempDir;

    private Path workspace;
    private Path isolatedHome;
    private String originalUserHome;

    @BeforeEach
    void setUp() throws Exception {
        workspace = Files.createDirectories(tempDir.resolve("workspace"));
        isolatedHome = Files.createDirectories(tempDir.resolve("home"));
        originalUserHome = System.getProperty("user.home");
        System.setProperty("user.home", isolatedHome.toString());
    }

    @AfterEach
    void tearDown() {
        if (originalUserHome != null) {
            System.setProperty("user.home", originalUserHome);
        } else {
            System.clearProperty("user.home");
        }
    }

    @Test
    void teamJsonSupportsRepeatedFlagsDistinctRolesPerAgentAndPersistedRoundtrip() throws Exception {
        CliResult saveResult = execute(
                "team",
                "-C", workspace.toString(),
                "--set-coordinator", "agy",
                "--set-workers", "kiro-cli,codex",
                "--set-backups", "codex",
                "--coordinator-model", "agy=agy-coord-sample",
                "--coordinator-model", "codex=codex-coord-sample",
                "--coordinator-effort", "codex=high",
                "--worker-model", "kiro-cli=kiro-worker-sample",
                "--worker-effort", "kiro-cli=high",
                "--worker-model", "codex=codex-worker-sample",
                "--worker-effort", "codex=medium",
                "--json"
        );

        assertThat(saveResult.exitCode())
                .as("stderr: %s", saveResult.stderr())
                .isZero();

        JsonNode savedJson = JSON.readTree(saveResult.stdout());
        assertThat(savedJson.path("coordinator").asText()).isEqualTo("agy");
        assertThat(savedJson.path("workerOptions").has("kiro-cli")).isFalse();

        JsonNode agyCoord = findRow(savedJson.path("coordinators"), "agy");
        assertThat(agyCoord.path("effectiveModel").asText()).isEqualTo("agy-coord-sample");
        assertThat(agyCoord.path("effectiveEffort").isMissingNode()
                || agyCoord.path("effectiveEffort").isNull()).isTrue();
        JsonNode codexBackup = findRow(savedJson.path("coordinators"), "codex");
        assertThat(codexBackup.path("effectiveModel").asText()).isEqualTo("codex-coord-sample");
        assertThat(codexBackup.path("effectiveEffort").asText()).isEqualTo("high");

        JsonNode kiroWorker = findRow(savedJson.path("workers"), "kiro");
        assertThat(kiroWorker.path("effectiveModel").asText()).isEqualTo("kiro-worker-sample");
        assertThat(kiroWorker.path("effectiveEffort").asText()).isEqualTo("high");
        JsonNode codexWorker = findRow(savedJson.path("workers"), "codex");
        assertThat(codexWorker.path("effectiveModel").asText()).isEqualTo("codex-worker-sample");
        assertThat(codexWorker.path("effectiveEffort").asText()).isEqualTo("medium");

        Path projectFile = workspace.resolve(".steam/team.json");
        assertThat(projectFile).isRegularFile();
        JsonNode persisted = JSON.readTree(Files.readString(projectFile));
        assertThat(persisted.path("coordinatorOptions").path("codex").path("model").asText())
                .isEqualTo("codex-coord-sample");
        assertThat(persisted.path("workerOptions").path("codex").path("model").asText())
                .isEqualTo("codex-worker-sample");
        assertThat(persisted.path("workerOptions").path("kiro").path("effort").asText())
                .isEqualTo("high");

        CliResult roundtrip = execute("team", "-C", workspace.toString(), "--json");
        assertThat(roundtrip.exitCode())
                .as("stderr: %s", roundtrip.stderr())
                .isZero();
        JsonNode reloaded = JSON.readTree(roundtrip.stdout());
        assertThat(reloaded.path("coordinatorOptions")).isEqualTo(savedJson.path("coordinatorOptions"));
        assertThat(reloaded.path("workerOptions")).isEqualTo(savedJson.path("workerOptions"));

        CliResult readable = execute("team", "-C", workspace.toString());
        assertThat(readable.exitCode())
                .as("stderr: %s", readable.stderr())
                .isZero();
        assertThat(readable.stdout())
                .contains("agy-coord-sample", "codex-coord-sample", "codex-worker-sample", "kiro-worker-sample")
                .contains("high", "medium");
    }

    @Test
    void teamJsonCanonicalizesCursorAgentAliasModel() throws Exception {
        CliResult result = execute(
                "team",
                "-C", workspace.toString(),
                "--set-workers", "cursor-agent",
                "--worker-model", "cursor-agent=cursor-worker-sample",
                "--json"
        );

        assertThat(result.exitCode())
                .as("stderr: %s", result.stderr())
                .isZero();

        JsonNode json = JSON.readTree(result.stdout());
        assertThat(json.path("workerOptions").path("cursor").path("model").asText())
                .isEqualTo("cursor-worker-sample");
        assertThat(json.path("workerOptions").has("cursor-agent")).isFalse();

        JsonNode persisted = JSON.readTree(Files.readString(workspace.resolve(".steam/team.json")));
        assertThat(persisted.path("workerOptions").path("cursor").path("model").asText())
                .isEqualTo("cursor-worker-sample");
    }

    @Test
    void invalidArgsFailBeforeWritingAndPreserveExistingTeamFile() throws Exception {
        CliResult initial = execute(
                "team",
                "-C", workspace.toString(),
                "--set-coordinator", "agy",
                "--set-workers", "kiro",
                "--worker-model", "kiro=kiro-initial-sample",
                "--json"
        );
        assertThat(initial.exitCode()).isZero();

        Path projectFile = workspace.resolve(".steam/team.json");
        String before = Files.readString(projectFile);

        CliResult unknownAgent = execute(
                "team", "-C", workspace.toString(),
                "--worker-model", "not-a-real-agent=model-x", "--json"
        );
        assertThat(unknownAgent.exitCode()).isNotZero();
        assertThat(Files.readString(projectFile)).isEqualTo(before);

        CliResult autoKey = execute(
                "team", "-C", workspace.toString(),
                "--coordinator-model", "auto=model-x", "--json"
        );
        assertThat(autoKey.exitCode()).isNotZero();
        assertThat(Files.readString(projectFile)).isEqualTo(before);

        CliResult aliasConflict = execute(
                "team", "-C", workspace.toString(),
                "--worker-model", "kiro=model-a",
                "--worker-model", "kiro-cli=model-b",
                "--json"
        );
        assertThat(aliasConflict.exitCode()).isNotZero();
        assertThat(Files.readString(projectFile)).isEqualTo(before);

        CliResult blankValue = execute(
                "team", "-C", workspace.toString(),
                "--worker-model", "kiro=   ",
                "--json"
        );
        assertThat(blankValue.exitCode()).isNotZero();
        assertThat(Files.readString(projectFile)).isEqualTo(before);

        CliResult trailingNewlineValue = execute(
                "team", "-C", workspace.toString(),
                "--worker-model", "kiro=model-a\n",
                "--json"
        );
        assertThat(trailingNewlineValue.exitCode()).isNotZero();
        assertThat(Files.readString(projectFile)).isEqualTo(before);

        CliResult trailingTabValue = execute(
                "team", "-C", workspace.toString(),
                "--worker-effort", "kiro=high\t",
                "--json"
        );
        assertThat(trailingTabValue.exitCode()).isNotZero();
        assertThat(Files.readString(projectFile)).isEqualTo(before);

        CliResult controlInKey = execute(
                "team", "-C", workspace.toString(),
                "--worker-model", "kiro\t=model-a",
                "--json"
        );
        assertThat(controlInKey.exitCode()).isNotZero();
        assertThat(Files.readString(projectFile)).isEqualTo(before);
    }

    @Test
    void rootAndChildRoleOptionsMergeOnTeamAndRejectCrossPositionDuplicates() throws Exception {
        CliResult merged = execute(
                "--worker-model", "kiro-cli=kiro-root-model",
                "--coordinator-effort", "codex=high",
                "team",
                "-C", workspace.toString(),
                "--worker-effort", "kiro=high",
                "--coordinator-model", "codex=codex-child-model",
                "--json"
        );
        assertThat(merged.exitCode())
                .as("stderr: %s", merged.stderr())
                .isZero();

        JsonNode mergedJson = JSON.readTree(merged.stdout());
        assertThat(mergedJson.path("workerOptions").path("kiro").path("model").asText())
                .isEqualTo("kiro-root-model");
        assertThat(mergedJson.path("workerOptions").path("kiro").path("effort").asText())
                .isEqualTo("high");
        assertThat(mergedJson.path("coordinatorOptions").path("codex").path("model").asText())
                .isEqualTo("codex-child-model");
        assertThat(mergedJson.path("coordinatorOptions").path("codex").path("effort").asText())
                .isEqualTo("high");

        Path projectFile = workspace.resolve(".steam/team.json");
        String beforeDup = Files.readString(projectFile);

        CliResult duplicateAcrossPositions = execute(
                "--worker-model", "kiro-cli=kiro-root-model",
                "team",
                "-C", workspace.toString(),
                "--worker-model", "kiro=kiro-child-model",
                "--json"
        );
        assertThat(duplicateAcrossPositions.exitCode()).isNotZero();
        assertThat(Files.readString(projectFile)).isEqualTo(beforeDup);

        CliResult pureChild = execute(
                "team",
                "-C", workspace.toString(),
                "--worker-model", "cursor-agent=cursor-child-only",
                "--json"
        );
        assertThat(pureChild.exitCode())
                .as("stderr: %s", pureChild.stderr())
                .isZero();
        JsonNode pureChildJson = JSON.readTree(pureChild.stdout());
        assertThat(pureChildJson.path("workerOptions").path("cursor").path("model").asText())
                .isEqualTo("cursor-child-only");
    }

    @Test
    void rootAndChildRoleOptionsMergeOnRunSubcommandNormalizedTeamAndRejectDuplicates() {
        AgentRegistry registry = new AgentRegistry(new CooldownStore(), workspace);

        CommandLine cmd = new CommandLine(new SteamCommand());
        CommandLine.ParseResult parsed = cmd.parseArgs(
                "--worker-model", "kiro-cli=kiro-root-model",
                "--coordinator-effort", "codex=high",
                "run",
                "-C", workspace.toString(),
                "--worker-effort", "kiro=medium",
                "--coordinator-model", "codex=codex-child-model",
                "implement feature"
        );
        assertThat(parsed.hasSubcommand()).isTrue();
        SteamCommand.RunSubcommand runSub = parsed.subcommand().commandSpec().commandLine().getCommand();
        TeamConfig team = runSub.common.normalizedTeam(registry);
        assertThat(team.workerOptions().get("kiro")).isEqualTo(new ModelOptions("kiro-root-model", "medium"));
        assertThat(team.coordinatorOptions().get("codex")).isEqualTo(new ModelOptions("codex-child-model", "high"));

        CommandLine dupCmd = new CommandLine(new SteamCommand());
        CommandLine.ParseResult dupParsed = dupCmd.parseArgs(
                "--worker-model", "kiro-cli=kiro-root-model",
                "run",
                "-C", workspace.toString(),
                "--worker-model", "kiro=kiro-child-model",
                "implement feature"
        );
        SteamCommand.RunSubcommand dupRun = dupParsed.subcommand().commandSpec().commandLine().getCommand();
        assertThatThrownBy(() -> dupRun.common.normalizedTeam(registry))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Duplicate --worker-model");
    }

    @Test
    void oneShotFlagsParseOnRootAndExecutionSubcommandsWithoutWritingTeamFile() {
        CommandLine rootCmd = new CommandLine(new SteamCommand());
        CommandLine.ParseResult rootParsed = rootCmd.parseArgs(
                "-C", workspace.toString(),
                "--coordinator-model", "agy=agy-sample",
                "--coordinator-model", "codex=codex-coord-sample",
                "--coordinator-effort", "codex=high",
                "--worker-model", "kiro-cli=kiro-sample",
                "--worker-model", "codex=codex-worker-sample",
                "--worker-effort", "codex=medium",
                "implement feature"
        );
        assertThat(rootParsed.errors()).isEmpty();

        for (String subcommand : new String[] {"run", "plan", "ask", "race"}) {
            CommandLine.ParseResult parsed = new CommandLine(new SteamCommand()).parseArgs(
                    subcommand,
                    "-C", workspace.toString(),
                    "--coordinator-model", "codex=codex-coord-sample",
                    "--coordinator-effort", "codex=high",
                    "--worker-model", "kiro-cli=kiro-sample",
                    "task prompt"
            );
            assertThat(parsed.hasSubcommand()).isTrue();
            assertThat(parsed.subcommand().commandSpec().name()).isEqualTo(subcommand);
        }

        CommandLine.ParseResult reviewParsed = new CommandLine(new SteamCommand()).parseArgs(
                "review",
                "-C", workspace.toString(),
                "--coordinator-model", "agy=agy-sample",
                "--worker-model", "kiro-cli=kiro-sample"
        );
        assertThat(reviewParsed.hasSubcommand()).isTrue();
        assertThat(reviewParsed.subcommand().commandSpec().name()).isEqualTo("review");

        assertThat(workspace.resolve(".steam/team.json")).doesNotExist();
    }

    @Test
    void workerLimitAndFallbackModelFlagsPersistAndDisplay() throws Exception {
        CliResult saved = execute(
                "team", "-C", workspace.toString(),
                "--set-workers", "kiro-cli,codex",
                "--worker-limit", "kiro-cli=1",
                "--worker-limit", "codex=2",
                "--worker-model", "codex=codex-main",
                "--worker-fallback-models", "codex=codex-b, codex-c",
                "--json");
        assertThat(saved.exitCode()).as(saved.stderr()).isZero();
        JsonNode json = JSON.readTree(saved.stdout());
        assertThat(json.path("workerLimits").path("kiro").asInt()).isEqualTo(1);
        assertThat(json.path("workerLimits").path("codex").asInt()).isEqualTo(2);
        assertThat(findRow(json.path("workers"), "kiro").path("maxConcurrent").asInt()).isEqualTo(1);
        assertThat(findRow(json.path("workers"), "codex").path("fallbackModels").get(1).asText())
                .isEqualTo("codex-c");
        assertThat(json.path("demotedWorkers")).isEmpty();

        String stored = Files.readString(workspace.resolve(".steam/team.json"));
        assertThat(stored).contains("workerLimits").contains("fallbackModels");

        // A later partial update keeps previously saved limits and fallbacks.
        CliResult updated = execute("team", "-C", workspace.toString(), "--worker-limit", "kiro=3", "--json");
        JsonNode after = JSON.readTree(updated.stdout());
        assertThat(after.path("workerLimits").path("kiro").asInt()).isEqualTo(3);
        assertThat(after.path("workerLimits").path("codex").asInt()).isEqualTo(2);
        assertThat(findRow(after.path("workers"), "codex").path("fallbackModels")).hasSize(2);

        CliResult readable = execute("team", "-C", workspace.toString());
        assertThat(readable.stdout()).contains("workerLimits: ").contains("max-concurrent=3")
                .contains("fallback-models=codex-b,codex-c");
    }

    @Test
    void invalidWorkerLimitsAreRejectedWithoutChangingTheSavedFile() throws Exception {
        for (String bad : new String[] {"kiro=0", "kiro=-1", "kiro=abc", "kiro", "=1", "auto=1", "nope=1"}) {
            CliResult result = execute("team", "-C", workspace.toString(), "--worker-limit", bad);
            assertThat(result.exitCode()).as(bad).isNotZero();
        }
        assertThat(Files.exists(workspace.resolve(".steam/team.json"))).isFalse();
        CliResult dup = execute("team", "-C", workspace.toString(),
                "--worker-limit", "kiro=1", "--worker-limit", "kiro-cli=2");
        assertThat(dup.exitCode()).isNotZero();
        CliResult badFallback = execute("team", "-C", workspace.toString(),
                "--worker-fallback-models", "codex=a,,b");
        assertThat(badFallback.exitCode()).isNotZero();
        assertThat(Files.exists(workspace.resolve(".steam/team.json"))).isFalse();
    }

    @Test
    void teamShowsActiveDemotion() throws Exception {
        Path config = Files.createDirectories(isolatedHome.resolve(".config/steam"));
        long until = java.time.Instant.now().getEpochSecond() + 300;
        Files.writeString(config.resolve("worker-failures.json"),
                "{\"kiro\":{\"recent\":[],\"demotedUntilEpochSec\":" + until + ",\"demotionFailures\":3}}");
        CliResult json = execute("team", "-C", workspace.toString(), "--json");
        JsonNode rows = JSON.readTree(json.stdout()).path("demotedWorkers");
        if (System.getenv("XDG_CONFIG_HOME") == null || System.getenv("XDG_CONFIG_HOME").isBlank()) {
            assertThat(rows).hasSize(1);
            assertThat(rows.get(0).path("id").asText()).isEqualTo("kiro");
            assertThat(rows.get(0).path("failures").asInt()).isEqualTo(3);
        }
    }

    private static CliResult execute(String... args) {
        ByteArrayOutputStream outBuf = new ByteArrayOutputStream();
        ByteArrayOutputStream errBuf = new ByteArrayOutputStream();
        PrintStream origOut = System.out;
        PrintStream origErr = System.err;
        try {
            System.setOut(new PrintStream(outBuf, true, StandardCharsets.UTF_8));
            System.setErr(new PrintStream(errBuf, true, StandardCharsets.UTF_8));
            int exitCode = new CommandLine(new SteamCommand()).execute(args);
            return new CliResult(
                    exitCode,
                    outBuf.toString(StandardCharsets.UTF_8),
                    errBuf.toString(StandardCharsets.UTF_8)
            );
        } finally {
            System.setOut(origOut);
            System.setErr(origErr);
        }
    }

    private static JsonNode findRow(JsonNode array, String id) {
        for (JsonNode row : array) {
            if (id.equals(row.path("id").asText())) {
                return row;
            }
        }
        throw new AssertionError("Missing row for id=" + id + " in " + array);
    }

    private record CliResult(int exitCode, String stdout, String stderr) {}
}

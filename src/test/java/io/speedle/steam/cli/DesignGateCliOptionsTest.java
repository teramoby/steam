package io.speedle.steam.cli;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.speedle.steam.agent.AgentRegistry;
import io.speedle.steam.agent.CooldownStore;
import io.speedle.steam.orchestrator.OrchestratorEngine;
import io.speedle.steam.orchestrator.OrchestratorEngine.DesignGateMode;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import picocli.CommandLine;

class DesignGateCliOptionsTest {

    @TempDir
    Path tempDir;

    @Test
    void requireAndSkipDesignFlagsWireIntoOrchestrationOptions() {
        CooldownStore store = new CooldownStore(tempDir.resolve("cli-cd.json"));
        AgentRegistry registry = new AgentRegistry(store, List.of(), List.of(tempDir));

        SteamCommand.CommonOptions require = new SteamCommand.CommonOptions();
        require.cwd = tempDir;
        require.requireDesign = true;
        require.stallTimeoutSeconds = 60L;
        OrchestratorEngine.OrchestrationOptions requireOpts = require.toEngineOptions(require.loadTeam(registry), 2, true);
        assertThat(requireOpts.designGateMode()).isEqualTo(DesignGateMode.REQUIRE);
        assertThat(requireOpts.maxDesignRounds()).isEqualTo(3);
        assertThat(requireOpts.stallTimeout()).isEqualTo(Duration.ofSeconds(60));

        SteamCommand.CommonOptions skip = new SteamCommand.CommonOptions();
        skip.cwd = tempDir;
        skip.skipDesign = true;
        skip.maxDesignRounds = 5;
        OrchestratorEngine.OrchestrationOptions skipOpts = skip.toEngineOptions(skip.loadTeam(registry), 2, true);
        assertThat(skipOpts.designGateMode()).isEqualTo(DesignGateMode.SKIP);
        assertThat(skipOpts.maxDesignRounds()).isEqualTo(5);

        SteamCommand.CommonOptions both = new SteamCommand.CommonOptions();
        both.cwd = tempDir;
        both.requireDesign = true;
        both.skipDesign = true;
        assertThatThrownBy(() -> both.toEngineOptions(both.loadTeam(registry), 2, true))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("mutually exclusive");
        assertThatThrownBy(both::resolvedDesignGateMode)
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("mutually exclusive");
    }

    @Test
    void picocliRegistersDesignFlags() {
        CommandLine cmd = new CommandLine(new SteamCommand());
        assertThat(cmd.getCommandSpec().findOption("--require-design")).isNotNull();
        assertThat(cmd.getCommandSpec().findOption("--skip-design")).isNotNull();
        assertThat(cmd.getCommandSpec().findOption("--max-design-rounds")).isNotNull();

        SteamCommand root = new SteamCommand();
        new CommandLine(root).parseArgs("--require-design", "--max-design-rounds=4");
        assertThat(root.common.requireDesign).isTrue();
        assertThat(root.common.skipDesign).isFalse();
        assertThat(root.common.maxDesignRounds).isEqualTo(4);
        assertThat(root.common.resolvedDesignGateMode()).isEqualTo(DesignGateMode.REQUIRE);
        assertThat(root.common.resolvedMaxDesignRounds()).isEqualTo(4);
    }

    @Test
    void replSubcommandParsesDesignFlagsAndMutualExclusion() {
        SteamCommand.ReplSubcommand repl = new SteamCommand.ReplSubcommand();
        new CommandLine(repl).parseArgs("--require-design", "--max-design-rounds=6");
        assertThat(repl.common.requireDesign).isTrue();
        assertThat(repl.common.resolvedDesignGateMode()).isEqualTo(DesignGateMode.REQUIRE);
        assertThat(repl.common.resolvedMaxDesignRounds()).isEqualTo(6);

        SteamCommand.ReplSubcommand both = new SteamCommand.ReplSubcommand();
        new CommandLine(both).parseArgs("--require-design", "--skip-design");
        assertThatThrownBy(both.common::resolvedDesignGateMode)
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("mutually exclusive");
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("conflictingDesignFlagEntrypoints")
    void conflictingDesignFlagsAreCleanUsageErrors(String label, List<String> args) {
        CliResult result = execute(withWorkspace(args));

        assertThat(result.exitCode()).as(label).isEqualTo(CommandLine.ExitCode.USAGE);
        assertThat(result.err()).as(label)
                .contains("--require-design and --skip-design are mutually exclusive")
                .contains("Usage:")
                .doesNotContain("IllegalArgumentException", "Exception in", "\tat ");
        assertThat(result.out()).as(label).isEmpty();
    }

    static Stream<Arguments> conflictingDesignFlagEntrypoints() {
        return Stream.of(
                Arguments.of("root", List.of("--require-design", "--skip-design")),
                Arguments.of("root goal", List.of("--require-design", "--skip-design", "do it")),
                Arguments.of("repl", List.of("repl", "--require-design", "--skip-design")),
                Arguments.of("chat alias", List.of("chat", "--skip-design", "--require-design")),
                Arguments.of("run", List.of("run", "--require-design", "--skip-design", "do it")),
                Arguments.of("root require + run skip", List.of("--require-design", "run", "--skip-design", "do it")),
                Arguments.of("root skip + run require", List.of("--skip-design", "run", "--require-design", "do it")),
                Arguments.of("root require + repl skip", List.of("--require-design", "repl", "--skip-design")),
                Arguments.of("root skip + chat require", List.of("--skip-design", "chat", "--require-design")),
                Arguments.of("root both + run", List.of("--require-design", "--skip-design", "run", "do it")),
                Arguments.of("root both + repl", List.of("--require-design", "--skip-design", "repl")));
    }

    @Test
    void rootDesignFlagsBeforeRunAreResolvedWithSubcommandFlags() {
        assertThat(runCommon("--require-design", "--max-design-rounds=5", "run", "goal").resolvedDesignSettings())
                .isEqualTo(new SteamCommand.CommonOptions.DesignSettings(DesignGateMode.REQUIRE, 5));
        assertThat(runCommon("--skip-design", "run", "goal").resolvedDesignSettings())
                .isEqualTo(new SteamCommand.CommonOptions.DesignSettings(DesignGateMode.SKIP, 3));
        assertThat(runCommon("--max-design-rounds=5", "run", "--require-design", "goal").resolvedDesignSettings())
                .isEqualTo(new SteamCommand.CommonOptions.DesignSettings(DesignGateMode.REQUIRE, 5));
        // Explicit subcommand value wins, even when it equals the default.
        assertThat(runCommon("--max-design-rounds=5", "run", "--max-design-rounds=3", "goal").resolvedMaxDesignRounds())
                .isEqualTo(3);
        assertThat(runCommon("--max-design-rounds=5", "run", "--max-design-rounds=7", "goal").resolvedMaxDesignRounds())
                .isEqualTo(7);
        // Redundant same flag on both levels is not a conflict.
        assertThat(runCommon("--require-design", "run", "--require-design", "goal").resolvedDesignGateMode())
                .isEqualTo(DesignGateMode.REQUIRE);
        assertThat(runCommon("run", "goal").resolvedDesignSettings())
                .isEqualTo(new SteamCommand.CommonOptions.DesignSettings(DesignGateMode.AUTO, 3));

        SteamCommand.CommonOptions split = runCommon("--require-design", "run", "--skip-design", "goal");
        assertThatThrownBy(split::resolvedDesignSettings)
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("mutually exclusive");
        assertThatThrownBy(split::validateDesignGateFlags)
                .isInstanceOf(CommandLine.ParameterException.class)
                .hasMessageContaining("mutually exclusive");
    }

    @Test
    void rootDesignFlagsBeforeRunReachEngineOptions() {
        CooldownStore store = new CooldownStore(tempDir.resolve("cli-cd.json"));
        AgentRegistry registry = new AgentRegistry(store, List.of(), List.of(tempDir));
        SteamCommand.CommonOptions common = runCommon(
                "--skip-design", "--max-design-rounds=4", "run", "-C", tempDir.toString(), "goal");
        assertThat(common.validateDesignGateFlags())
                .isEqualTo(new SteamCommand.CommonOptions.DesignSettings(DesignGateMode.SKIP, 4));
        OrchestratorEngine.OrchestrationOptions opts = common.toEngineOptions(common.loadTeam(registry), 2, true);
        assertThat(opts.designGateMode()).isEqualTo(DesignGateMode.SKIP);
        assertThat(opts.maxDesignRounds()).isEqualTo(4);
    }

    @Test
    void rootDesignFlagsBeforeReplAndChatAreResolvedWithSubcommandFlags() {
        assertThat(replCommon("--skip-design", "repl").resolvedDesignSettings())
                .isEqualTo(new SteamCommand.CommonOptions.DesignSettings(DesignGateMode.SKIP, 3));
        assertThat(replCommon("--max-design-rounds=4", "chat", "--require-design").resolvedDesignSettings())
                .isEqualTo(new SteamCommand.CommonOptions.DesignSettings(DesignGateMode.REQUIRE, 4));
        assertThat(replCommon("--require-design", "--max-design-rounds=6", "repl", "--max-design-rounds=3")
                .validateDesignGateFlags())
                .isEqualTo(new SteamCommand.CommonOptions.DesignSettings(DesignGateMode.REQUIRE, 3));
        assertThat(replCommon("repl", "--max-design-rounds=2").resolvedMaxDesignRounds()).isEqualTo(2);

        SteamCommand.CommonOptions split = replCommon("--skip-design", "chat", "--require-design");
        assertThatThrownBy(split::validateDesignGateFlags)
                .isInstanceOf(CommandLine.ParameterException.class)
                .hasMessageContaining("mutually exclusive");
    }

    private static SteamCommand.CommonOptions runCommon(String... args) {
        Object leaf = parseLeaf(args);
        assertThat(leaf).isInstanceOf(SteamCommand.RunSubcommand.class);
        return ((SteamCommand.RunSubcommand) leaf).common;
    }

    private static SteamCommand.CommonOptions replCommon(String... args) {
        Object leaf = parseLeaf(args);
        assertThat(leaf).isInstanceOf(SteamCommand.ReplSubcommand.class);
        return ((SteamCommand.ReplSubcommand) leaf).common;
    }

    private static Object parseLeaf(String... args) {
        CommandLine.ParseResult parsed = new CommandLine(new SteamCommand()).parseArgs(args);
        assertThat(parsed.errors()).as(String.join(" ", args)).isEmpty();
        while (parsed.hasSubcommand()) {
            parsed = parsed.subcommand();
        }
        return parsed.commandSpec().userObject();
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("unsupportedDesignFlagEntrypoints")
    void designFlagsAreRejectedWhereNoDesignPhaseRuns(String label, List<String> args) {
        CliResult result = execute(withWorkspace(args));

        assertThat(result.exitCode()).as(label).isEqualTo(CommandLine.ExitCode.USAGE);
        assertThat(result.err()).as(label)
                .contains("apply only to task execution")
                .contains("does not run a DESIGN phase")
                .doesNotContain("Exception in", "\tat ");
        assertThat(result.out()).as(label).isEmpty();
        assertThat(tempDir.resolve(".steam")).as(label).doesNotExist();
    }

    static Stream<Arguments> unsupportedDesignFlagEntrypoints() {
        return Stream.of(
                Arguments.of("ask --require-design", List.of("ask", "--require-design", "question")),
                Arguments.of("ask --max-design-rounds", List.of("ask", "--max-design-rounds=3", "question")),
                Arguments.of("plan --skip-design", List.of("plan", "--skip-design", "goal")),
                Arguments.of("plan --max-design-rounds", List.of("plan", "--max-design-rounds", "5", "goal")),
                Arguments.of("review --require-design", List.of("review", "--require-design")),
                Arguments.of("race --skip-design", List.of("race", "--skip-design", "goal")),
                Arguments.of("root flag before ask", List.of("--require-design", "ask", "question")),
                Arguments.of("root flag before plan", List.of("--max-design-rounds=2", "plan", "goal")),
                Arguments.of("root flag before review", List.of("--skip-design", "review")),
                Arguments.of("root default-valued rounds before race",
                        List.of("--max-design-rounds=3", "race", "goal")));
    }

    @Test
    void designFlagsStillParseOnExecutionEntrypoints() {
        for (String[] args : List.of(
                new String[] {"--require-design", "--max-design-rounds=4", "goal"},
                new String[] {"run", "--skip-design", "--max-design-rounds=2", "goal"},
                new String[] {"repl", "--require-design"},
                new String[] {"chat", "--skip-design"})) {
            CommandLine.ParseResult parsed = new CommandLine(new SteamCommand()).parseArgs(args);
            assertThat(parsed.errors()).as(String.join(" ", args)).isEmpty();
            CommandLine.ParseResult leaf = parsed;
            while (leaf.hasSubcommand()) {
                leaf = leaf.subcommand();
            }
            assertThat(leaf.hasMatchedOption("--require-design") || leaf.hasMatchedOption("--skip-design"))
                    .as(String.join(" ", args)).isTrue();
        }
    }

    private String[] withWorkspace(List<String> args) {
        List<String> full = new ArrayList<>();
        int insertAt = 0;
        for (int i = 0; i < args.size(); i++) {
            if (SUBCOMMANDS.contains(args.get(i))) {
                // Give the workspace to the subcommand so it never touches the process cwd.
                insertAt = i + 1;
                break;
            }
        }
        full.addAll(args);
        full.add(insertAt, tempDir.toString());
        full.add(insertAt, "-C");
        return full.toArray(String[]::new);
    }

    private static final List<String> SUBCOMMANDS = List.of("ask", "plan", "review", "race", "run", "repl", "chat");

    private record CliResult(int exitCode, String out, String err) {}

    private static CliResult execute(String... args) {
        StringWriter out = new StringWriter();
        StringWriter err = new StringWriter();
        PrintStream origOut = System.out;
        ByteArrayOutputStream stdout = new ByteArrayOutputStream();
        try {
            System.setOut(new PrintStream(stdout, true, StandardCharsets.UTF_8));
            CommandLine cmd = new CommandLine(new SteamCommand());
            cmd.setOut(new PrintWriter(out, true));
            cmd.setErr(new PrintWriter(err, true));
            int exitCode = cmd.execute(args);
            return new CliResult(exitCode, out + stdout.toString(StandardCharsets.UTF_8), err.toString());
        } finally {
            System.setOut(origOut);
        }
    }
}

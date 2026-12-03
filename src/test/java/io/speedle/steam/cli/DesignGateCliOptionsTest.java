package io.speedle.steam.cli;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.speedle.steam.agent.AgentRegistry;
import io.speedle.steam.agent.CooldownStore;
import io.speedle.steam.orchestrator.OrchestratorEngine;
import io.speedle.steam.orchestrator.OrchestratorEngine.DesignGateMode;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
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
}

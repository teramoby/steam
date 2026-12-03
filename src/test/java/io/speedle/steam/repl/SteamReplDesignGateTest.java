package io.speedle.steam.repl;

import static org.assertj.core.api.Assertions.assertThat;

import io.speedle.steam.model.TeamConfig;
import io.speedle.steam.orchestrator.OrchestratorEngine;
import io.speedle.steam.orchestrator.OrchestratorEngine.DesignGateMode;
import io.speedle.steam.util.ConsoleUi;
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.io.StringReader;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SteamReplDesignGateTest {

    @TempDir
    Path tempDir;

    @Test
    void steamReplPropagatesDesignGateIntoOrchestrationOptions() {
        AtomicReference<OrchestratorEngine.OrchestrationOptions> captured = new AtomicReference<>();
        ConsoleUi ui = new ConsoleUi(new PrintStream(new ByteArrayOutputStream()), false, false, false);
        SteamRepl repl = new SteamRepl(
                tempDir,
                null,
                null,
                null,
                ui,
                Set.of(),
                null,
                true,
                Duration.ofSeconds(5),
                TeamConfig.autoDefaults(),
                null,
                (goal, history, opts) -> {
                    captured.set(opts);
                    return new OrchestratorEngine.RunOutcome(
                            "EXECUTE", "claude", "finished", List.of(), true);
                },
                DesignGateMode.REQUIRE,
                7
        );

        repl.runLines(new BufferedReader(new StringReader("/run ship it\ny\n")), new ArrayList<>());

        assertThat(captured.get()).isNotNull();
        assertThat(captured.get().designGateMode()).isEqualTo(DesignGateMode.REQUIRE);
        assertThat(captured.get().maxDesignRounds()).isEqualTo(7);
    }

    @Test
    void legacyConstructorsDefaultDesignGateToAuto() {
        AtomicReference<OrchestratorEngine.OrchestrationOptions> captured = new AtomicReference<>();
        ConsoleUi ui = new ConsoleUi(new PrintStream(new ByteArrayOutputStream()), false, false, false);
        SteamRepl repl = new SteamRepl(
                tempDir,
                null,
                null,
                null,
                ui,
                Set.of(),
                null,
                true,
                Duration.ofSeconds(5),
                TeamConfig.autoDefaults(),
                null,
                (goal, history, opts) -> {
                    captured.set(opts);
                    return new OrchestratorEngine.RunOutcome(
                            "EXECUTE", "claude", "finished", List.of(), true);
                }
        );

        repl.runLines(new BufferedReader(new StringReader("/run ship it\ny\n")), new ArrayList<>());

        assertThat(captured.get()).isNotNull();
        assertThat(captured.get().designGateMode()).isEqualTo(DesignGateMode.AUTO);
        assertThat(captured.get().maxDesignRounds()).isEqualTo(3);
    }
}

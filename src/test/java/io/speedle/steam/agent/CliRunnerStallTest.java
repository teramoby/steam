package io.speedle.steam.agent;

import static org.assertj.core.api.Assertions.assertThat;

import io.speedle.steam.model.AgentSpec;
import io.speedle.steam.model.ExecutionResult;
import io.speedle.steam.model.FailureKind;
import io.speedle.steam.model.TaskPhase;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class CliRunnerStallTest {
    @TempDir Path workspace;

    @Test
    void silentProcessAndItsChildDoNotLastUntilHardTimeout() {
        var result = run("sleep 30 & wait", Duration.ofSeconds(10), Duration.ofMillis(300));
        assertThat(result.failureKind()).isEqualTo(FailureKind.TIMEOUT);
        assertThat(result.stderr()).contains("stalled (no output for 300 ms)");
        assertThat(result.durationMs()).isBetween(300L, 1800L);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", ">&2"})
    void chunksWithoutNewlinesFromEitherStreamResetIdleTimer(String redirect) {
        var result = run("for i in 1 2 3 4 5 6 7; do printf x " + redirect + "; sleep .1; done",
                Duration.ofSeconds(10), Duration.ofMillis(400));
        assertThat(result.isSuccess()).isTrue();
        assertThat(result.durationMs()).isGreaterThan(400);
        assertThat(redirect.isEmpty() ? result.stdout() : result.stderr()).isEqualTo("xxxxxxx\n");
    }

    @Test
    void activeOutputDoesNotExtendHardTimeout() {
        var result = run("while :; do echo working; sleep .1; done", Duration.ofSeconds(1), Duration.ofMillis(400));
        assertThat(result.failureKind()).isEqualTo(FailureKind.TIMEOUT);
        assertThat(result.stderr()).doesNotContain("stalled");
        assertThat(result.stdout()).contains("working");
    }

    @Test
    void nonpositiveTimeoutDisablesStallMonitoring() {
        assertThat(run("sleep .1; echo done", Duration.ofSeconds(2), Duration.ZERO).isSuccess()).isTrue();
        assertThat(run("sleep .1; echo done", Duration.ofSeconds(2), Duration.ofSeconds(-1)).isSuccess()).isTrue();
    }

    private ExecutionResult run(String script, Duration timeout, Duration stall) {
        var agent = new AgentSpec("shell", "Shell", "local", "/bin/sh",
                List.of("-c", script), List.of(), List.of(), null, null, Map.of(), List.of(), true);
        var registry = new AgentRegistry(new CooldownStore(workspace.resolve("cooldowns.json")), List.of(agent),
                List.of());
        return new CliRunner(registry).execute(agent, TaskPhase.EXPLORE, null, workspace, false, null,
                timeout, stall, null);
    }
}

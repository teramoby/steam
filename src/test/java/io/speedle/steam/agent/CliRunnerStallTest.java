package io.speedle.steam.agent;

import static org.assertj.core.api.Assertions.assertThat;

import io.speedle.steam.model.AgentSpec;
import io.speedle.steam.model.ExecutionResult;
import io.speedle.steam.model.FailureKind;
import io.speedle.steam.model.TaskPhase;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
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

    @Test
    void interruptWhileStillRunningReturnsCancelledAndPreservesInterruptFlag() throws Exception {
        var agent = new AgentSpec("shell", "Shell", "local", "/bin/sh",
                List.of("-c", "echo $$ > \"$PWD/interrupt.pid\"; while :; do sleep 0.05; done"),
                List.of(), List.of(), null, null, Map.of(), List.of(), true);
        var registry = new AgentRegistry(new CooldownStore(workspace.resolve("cooldowns.json")),
                List.of(agent), List.of());
        var result = new AtomicReference<ExecutionResult>();
        var interruptedAfterReturn = new AtomicBoolean();
        Thread thread = Thread.ofVirtual().start(() -> {
            result.set(new CliRunner(registry).execute(agent, TaskPhase.EXPLORE, null, workspace,
                    false, null, Duration.ofSeconds(30), null, null));
            interruptedAfterReturn.set(Thread.currentThread().isInterrupted());
        });

        long pid = awaitPid(workspace.resolve("interrupt.pid"));
        thread.interrupt();
        thread.join(Duration.ofSeconds(10));

        assertThat(thread.isAlive()).isFalse();
        ExecutionResult cancelled = result.get();
        assertThat(cancelled.failureKind()).isEqualTo(FailureKind.CANCELLED);
        assertThat(cancelled.failureKind().isFailoverEligible()).isFalse();
        assertThat(cancelled.failureKind().isCooldownEligible()).isFalse();
        assertThat(cancelled.failureKind().defaultCooldownSeconds()).isZero();
        assertThat(cancelled.suggestedCooldownSec()).isZero();
        assertThat(cancelled.exitCode()).isEqualTo(130);
        assertThat(interruptedAfterReturn).isTrue();
        awaitProcessGone(pid);
    }

    @Test
    void exitZeroResultIsPreservedWhenInterruptedDuringPipeDrain() throws Exception {
        // Shell exits 0 after writing output, but a background child keeps stdout open so
        // awaitReader blocks in the teardown window where a late interrupt can arrive.
        var agent = new AgentSpec("shell", "Shell", "local", "/bin/sh",
                List.of("-c", """
                        echo done
                        echo $$ > "$PWD/exit0.pid"
                        touch "$PWD/exit0.marker"
                        sleep 30 &
                        echo $! > "$PWD/exit0.child.pid"
                        exit 0
                        """),
                List.of(), List.of(), null, null, Map.of(), List.of(), true);
        var registry = new AgentRegistry(new CooldownStore(workspace.resolve("cooldowns-exit0.json")),
                List.of(agent), List.of());
        var result = new AtomicReference<ExecutionResult>();
        var interruptedAfterReturn = new AtomicBoolean();
        Thread thread = Thread.ofVirtual().start(() -> {
            result.set(new CliRunner(registry).execute(agent, TaskPhase.EXPLORE, null, workspace,
                    false, null, Duration.ofSeconds(30), null, null));
            interruptedAfterReturn.set(Thread.currentThread().isInterrupted());
        });

        awaitMarker(workspace.resolve("exit0.marker"));
        long pid = awaitPid(workspace.resolve("exit0.pid"));
        awaitProcessGone(pid);
        // Shell has exited 0; interrupt during the bounded pipe-drain join (child holds stdout).
        thread.interrupt();
        thread.join(Duration.ofSeconds(10));

        assertThat(thread.isAlive()).isFalse();
        ExecutionResult completed = result.get();
        // Pipe drain may return empty buffers when interrupted mid-join; the important contract is
        // that an already-completed exit-0 process is not rewritten as CANCELLED.
        assertThat(completed.exitCode()).isZero();
        assertThat(completed.failureKind()).isNotEqualTo(FailureKind.CANCELLED);
        assertThat(completed.isSuccess()).isTrue();
        assertThat(interruptedAfterReturn).isTrue();
        long childPid = awaitPid(workspace.resolve("exit0.child.pid"));
        ProcessHandle.of(childPid).ifPresent(ProcessHandle::destroyForcibly);
        awaitProcessGone(childPid);
    }

    private static void awaitMarker(Path marker) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime() < deadline) {
            if (Files.exists(marker)) {
                return;
            }
            Thread.sleep(20);
        }
        throw new AssertionError("marker was not created: " + marker);
    }

    private static long awaitPid(Path pidFile) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime() < deadline) {
            try {
                String text = Files.readString(pidFile).strip();
                if (!text.isEmpty()) {
                    return Long.parseLong(text);
                }
            } catch (IOException | NumberFormatException ignored) {
                // The shell has not written its PID yet.
            }
            Thread.sleep(20);
        }
        throw new AssertionError("worker process did not start");
    }

    private static void awaitProcessGone(long pid) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime() < deadline
                && ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false)) {
            Thread.sleep(20);
        }
        assertThat(ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false)).isFalse();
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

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
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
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

    @ParameterizedTest
    @CsvSource({"0, 130, CANCELLED", "1, 1, RATE_LIMITED"})
    void pipeDrainInterruptionCancelsSuccessButKeepsCooldownEligibleProviderFailure(
            int processExitCode, int expectedExitCode, FailureKind kind) throws Exception {
        var agent = new AgentSpec("shell", "Shell", "local", "/bin/sh",
                List.of("-c", """
                        exit_code=%d
                        if [ "$exit_code" -ne 0 ]; then
                            echo 'rate limit exceeded' >&2
                        fi
                        exec 2>&-
                        echo done
                        exit "$exit_code"
                        """.formatted(processExitCode)),
                List.of(), List.of(), null, null, Map.of(), List.of(), true);
        var registry = new AgentRegistry(new CooldownStore(workspace.resolve("cooldowns.json")),
                List.of(agent), List.of());
        var result = new AtomicReference<ExecutionResult>();
        var interruptedAfterReturn = new AtomicBoolean();
        // Hold the stdout reader in teardown while stderr closes with the provider diagnostic.
        var releaseStdout = new CountDownLatch(1);
        Thread thread = Thread.ofVirtual().start(() -> {
            result.set(new CliRunner(registry).execute(agent, TaskPhase.EXPLORE, null, workspace,
                    false, null, Duration.ofSeconds(30), null, line -> {
                        try {
                            releaseStdout.await();
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                    }));
            interruptedAfterReturn.set(Thread.currentThread().isInterrupted());
        });

        try {
            awaitPipeDrain(thread);
            thread.interrupt();
            thread.join(Duration.ofSeconds(10));
        } finally {
            releaseStdout.countDown();
        }

        assertThat(thread.isAlive()).isFalse();
        ExecutionResult completed = result.get();
        assertThat(completed.exitCode()).isEqualTo(expectedExitCode);
        assertThat(completed.failureKind()).isEqualTo(kind);
        assertThat(completed.suggestedCooldownSec()).isEqualTo(kind.defaultCooldownSeconds());
        assertThat(interruptedAfterReturn).isTrue();
    }

    @Test
    void interruptedDrainKeepsStderrDiagnosticsCapturedBeforeEof() throws Exception {
        // Neither reader reaches EOF: both joins must fall back to what has been captured.
        var stdoutReader = new CompletableFuture<String>();
        var stderrReader = new CompletableFuture<String>();
        var stdoutCapture = new CliRunner.StreamCapture();
        var stderrCapture = new CliRunner.StreamCapture();
        stdoutCapture.appendLine("done");
        stderrCapture.appendLine("rate limit exceeded");
        var rawOut = new AtomicReference<String>();
        var rawErr = new AtomicReference<String>();
        var interruptedAfterJoins = new AtomicBoolean();
        Thread thread = Thread.ofVirtual().start(() -> {
            rawOut.set(CliRunner.awaitReader(stdoutReader, stdoutCapture, 15));
            rawErr.set(CliRunner.awaitReader(stderrReader, stderrCapture, 15));
            interruptedAfterJoins.set(Thread.currentThread().isInterrupted());
        });

        awaitPipeDrain(thread);
        thread.interrupt();
        thread.join(Duration.ofSeconds(10));

        assertThat(thread.isAlive()).isFalse();
        assertThat(interruptedAfterJoins).isTrue();
        assertThat(stdoutReader.isCancelled()).isTrue();
        assertThat(stderrReader.isCancelled()).isTrue();
        assertThat(rawOut.get()).isEqualTo("done\n");
        assertThat(rawErr.get()).isEqualTo("rate limit exceeded\n");
        var cls = FailureClassifier.classify(1, rawOut.get(), rawErr.get(), false);
        assertThat(cls.kind()).isEqualTo(FailureKind.RATE_LIMITED);
        assertThat(cls.kind().isCooldownEligible()).isTrue();
    }

    @Test
    void completedReaderValueWinsOverCaptureEvenWhenInterrupted() {
        var capture = new CliRunner.StreamCapture();
        capture.appendLine("partial");
        Thread.currentThread().interrupt();
        try {
            assertThat(CliRunner.awaitReader(CompletableFuture.completedFuture("full\n"), capture, 15))
                    .isEqualTo("full\n");
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void pipeDrainInterruptionKeepsRateLimitWhileStderrIsStillOpen() throws Exception {
        // A background child keeps stderr open after the shell exits, so the stderr reader has
        // captured the provider diagnostic but is still waiting for EOF when the drain is interrupted.
        var agent = new AgentSpec("shell", "Shell", "local", "/bin/sh",
                List.of("-c", """
                        echo 'rate limit exceeded' >&2
                        sleep 30 </dev/null >/dev/null &
                        echo $! > "$PWD/stderr-holder.pid"
                        sleep 0.3
                        echo done
                        exit 1
                        """),
                List.of(), List.of(), null, null, Map.of(), List.of(), true);
        var registry = new AgentRegistry(new CooldownStore(workspace.resolve("cooldowns.json")),
                List.of(agent), List.of());
        var result = new AtomicReference<ExecutionResult>();
        var interruptedAfterReturn = new AtomicBoolean();
        var releaseStdout = new CountDownLatch(1);
        Thread thread = Thread.ofVirtual().start(() -> {
            result.set(new CliRunner(registry).execute(agent, TaskPhase.EXPLORE, null, workspace,
                    false, null, Duration.ofSeconds(30), null, line -> {
                        try {
                            releaseStdout.await();
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                    }));
            interruptedAfterReturn.set(Thread.currentThread().isInterrupted());
        });

        long holderPid = -1;
        try {
            holderPid = awaitPid(workspace.resolve("stderr-holder.pid"));
            awaitPipeDrain(thread);
            thread.interrupt();
            thread.join(Duration.ofSeconds(10));
        } finally {
            releaseStdout.countDown();
            if (holderPid > 0) {
                ProcessHandle.of(holderPid).ifPresent(ProcessHandle::destroyForcibly);
            }
        }

        assertThat(thread.isAlive()).isFalse();
        ExecutionResult completed = result.get();
        assertThat(completed.exitCode()).isEqualTo(1);
        assertThat(completed.failureKind()).isEqualTo(FailureKind.RATE_LIMITED);
        assertThat(completed.stderr()).contains("rate limit exceeded");
        assertThat(completed.suggestedCooldownSec())
                .isEqualTo(FailureKind.RATE_LIMITED.defaultCooldownSeconds());
        assertThat(interruptedAfterReturn).isTrue();
    }

    private static void awaitPipeDrain(Thread thread) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (thread.isAlive() && System.nanoTime() < deadline) {
            if (Arrays.stream(thread.getStackTrace()).anyMatch(frame ->
                    frame.getClassName().equals(CliRunner.class.getName()) && frame.getMethodName().equals("awaitReader"))) {
                return;
            }
            Thread.sleep(20);
        }
        throw new AssertionError("CLI runner did not enter pipe drain");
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

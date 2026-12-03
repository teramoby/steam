package io.speedle.steam.router;

import static org.assertj.core.api.Assertions.assertThat;

import io.speedle.steam.agent.AgentRegistry;
import io.speedle.steam.agent.CliRunner;
import io.speedle.steam.agent.CooldownStore;
import io.speedle.steam.agent.WorkerFailureStore;
import io.speedle.steam.model.AgentSpec;
import io.speedle.steam.model.ExecutionResult;
import io.speedle.steam.model.FailureKind;
import io.speedle.steam.model.ModelOptions;
import io.speedle.steam.model.TaskPhase;
import io.speedle.steam.model.TeamConfig;
import io.speedle.steam.util.ConsoleUi;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class FailoverModelChainAndRetryTest {
    private static final String QUOTA = "RESOURCE_EXHAUSTED (code 429): Individual quota reached. Resets in 15m";

    @TempDir
    Path tempDir;

    @Test
    void quotaOnFirstModelFallsBackToNextModelOnSameCliWithoutCoolingDownIt() throws Exception {
        Fixture f = fixture(modelScript("m1", QUOTA), okScript("b-ok"));
        Map<String, ModelOptions> options = Map.of("a", new ModelOptions("m1", null, List.of("m2")));

        ExecutionResult result = f.run(false, options);

        assertThat(result.isSuccess()).isTrue();
        assertThat(result.agentId()).isEqualTo("a");
        assertThat(result.stdout()).contains("a-m2-ok");
        assertThat(result.failoverTrail()).containsExactly("a/m1:quota_exhausted", "a:ok");
        assertThat(f.calls("a")).containsExactly("m1", "m2");
        long now = Instant.now().getEpochSecond();
        assertThat(f.cooldowns.isModelCoolingDown("a", "m1", now)).isTrue();
        assertThat(f.cooldowns.activeModelCooldown("a", "m1", now).orElseThrow().model()).isEqualTo("m1");
        assertThat(f.cooldowns.isModelCoolingDown("a", "m2", now)).isFalse();
        assertThat(f.cooldowns.activeFor("a", now)).isEmpty();
        assertThat(f.calls("b")).isEmpty();
    }

    @Test
    void subsequentDispatchSkipsCooledModelUntilItExpires() throws Exception {
        Fixture f = fixture(modelScript("m1", QUOTA), okScript("b-ok"));
        Map<String, ModelOptions> options = Map.of("a", new ModelOptions("m1", null, List.of("m2")));
        f.run(false, options);

        ExecutionResult second = f.run(false, options);

        assertThat(second.isSuccess()).isTrue();
        assertThat(second.agentId()).isEqualTo("a");
        assertThat(f.calls("a")).containsExactly("m1", "m2", "m2");
        assertThat(second.failoverTrail()).containsExactly("a/m1:model_cooldown", "a:ok");

        f.cooldowns.clear("a");
        f.run(false, options);
        assertThat(f.calls("a")).containsExactly("m1", "m2", "m2", "m1", "m2");
    }

    @Test
    void failsOverToNextCliOnlyAfterEveryModelIsExhausted() throws Exception {
        Fixture f = fixture(modelScript("m1,m2", QUOTA), okScript("b-ok"));
        Map<String, ModelOptions> options = Map.of("a", new ModelOptions("m1", null, List.of("m2")));

        ExecutionResult result = f.run(false, options);

        assertThat(result.isSuccess()).isTrue();
        assertThat(result.agentId()).isEqualTo("b");
        assertThat(f.calls("a")).containsExactly("m1", "m2");
        assertThat(result.failoverTrail()).containsExactly("a/m1:quota_exhausted", "a/m2:quota_exhausted", "b:ok");
        long now = Instant.now().getEpochSecond();
        assertThat(f.cooldowns.isModelCoolingDown("a", "m1", now)).isTrue();
        assertThat(f.cooldowns.isModelCoolingDown("a", "m2", now)).isTrue();

        ExecutionResult again = f.run(false, options);
        assertThat(again.agentId()).isEqualTo("b");
        assertThat(f.calls("a")).containsExactly("m1", "m2");
    }

    @Test
    void withoutFallbackModelsQuotaStillCoolsDownTheAgent() throws Exception {
        Fixture f = fixture(modelScript("m1", QUOTA), okScript("b-ok"));

        ExecutionResult result = f.run(false, Map.of("a", new ModelOptions("m1", null)));

        assertThat(result.agentId()).isEqualTo("b");
        long now = Instant.now().getEpochSecond();
        assertThat(f.cooldowns.activeFor("a", now)).isPresent();
        assertThat(f.cooldowns.isModelCoolingDown("a", "m1", now)).isFalse();
    }

    @Test
    void authFailureCoolsDownAgentAndFailsOverWithoutTryingFallbackModels() throws Exception {
        Fixture f = fixture(modelScript("m1,m2", "401 Unauthorized"), okScript("b-ok"));

        ExecutionResult result = f.run(false, Map.of("a", new ModelOptions("m1", null, List.of("m2"))));

        assertThat(result.agentId()).isEqualTo("b");
        assertThat(f.calls("a")).containsExactly("m1");
        long now = Instant.now().getEpochSecond();
        assertThat(f.cooldowns.activeFor("a", now)).isPresent();
        assertThat(f.cooldowns.isModelCoolingDown("a", "m1", now)).isFalse();
    }

    @Test
    void transientErrorRetriesOnSameModelAndResumesWorktreeInWriteMode() throws Exception {
        Path counter = tempDir.resolve("a.count");
        Fixture f = fixture("""
                #!/bin/sh
                n=$(cat "%1$s" 2>/dev/null || echo 0)
                n=$((n+1))
                echo $n > "%1$s"
                /bin/cat > "%2$s/a.prompt.$n"
                echo "$2" >> "%2$s/a.calls"
                if [ "$n" -lt 3 ]; then
                    echo 'read ECONNRESET: connection reset by peer' >&2
                    exit 1
                fi
                echo a-ok
                """.formatted(counter, tempDir), okScript("b-ok"));

        ExecutionResult result = f.run(true, Map.of("a", new ModelOptions("m1", null)));

        assertThat(result.isSuccess()).isTrue();
        assertThat(result.agentId()).isEqualTo("a");
        assertThat(f.calls("a")).containsExactly("m1", "m1", "m1");
        assertThat(result.failoverTrail()).containsExactly("a:retry1", "a:retry2", "a:ok");
        String first = Files.readString(tempDir.resolve("a.prompt.1"));
        String second = Files.readString(tempDir.resolve("a.prompt.2"));
        String third = Files.readString(tempDir.resolve("a.prompt.3"));
        assertThat(first).doesNotContain("RESUMED RUN");
        assertThat(second).contains("RESUMED RUN").contains("git status").contains("git log");
        assertThat(third.split("RESUMED RUN", -1)).hasSize(2);
        assertThat(f.calls("b")).isEmpty();
    }

    @Test
    void readOnlyRetryDoesNotAppendResumeText() throws Exception {
        Path counter = tempDir.resolve("ro.count");
        Fixture f = fixture("""
                #!/bin/sh
                n=$(cat "%1$s" 2>/dev/null || echo 0)
                n=$((n+1))
                echo $n > "%1$s"
                /bin/cat > "%2$s/a.prompt.$n"
                if [ "$n" -lt 2 ]; then
                    echo 'unexpected EOF' >&2
                    exit 1
                fi
                echo a-ok
                """.formatted(counter, tempDir), okScript("b-ok"));

        ExecutionResult result = f.run(false, Map.of());

        assertThat(result.agentId()).isEqualTo("a");
        assertThat(Files.readString(tempDir.resolve("a.prompt.2"))).doesNotContain("RESUMED RUN");
    }

    @Test
    void timeoutIsRetriedBoundedThenFailsOver() throws Exception {
        Path counter = tempDir.resolve("to.count");
        Fixture f = fixture("""
                #!/bin/sh
                n=$(cat "%1$s" 2>/dev/null || echo 0)
                echo $((n+1)) > "%1$s"
                /bin/cat >/dev/null
                sleep 5
                """.formatted(counter), okScript("b-ok"), 1, Duration.ofSeconds(1));

        ExecutionResult result = f.run(true, Map.of());

        assertThat(result.agentId()).isEqualTo("b");
        assertThat(Files.readString(counter).trim()).isEqualTo("2");
        assertThat(result.failoverTrail()).containsExactly("a:retry1", "a:timeout", "b:ok");
    }

    @Test
    void persistentTransientErrorStopsAfterMaxRetriesThenFailsOver() throws Exception {
        Fixture f = fixture(modelScript("m1", "socket hang up"), okScript("b-ok"));

        ExecutionResult result = f.run(false, Map.of("a", new ModelOptions("m1", null)));

        assertThat(result.agentId()).isEqualTo("b");
        assertThat(f.calls("a")).hasSize(3);
    }

    @Test
    void nonTransientFailuresAreNeverRetriedOnTheSameModel() throws Exception {
        for (String stderr : List.of("401 Unauthorized", "invalid model: nope", "HTTP 429 rate limit hit",
                "quota exceeded")) {
            Path dir = Files.createDirectories(tempDir.resolve("case-" + Math.abs(stderr.hashCode())));
            Fixture f = new Fixture(dir, modelScript(dir, "m1", stderr), okScript(dir, "b-ok"), 2, Duration.ofSeconds(20));
            ExecutionResult result = f.run(false, Map.of("a", new ModelOptions("m1", null)));
            assertThat(f.calls("a")).as(stderr).containsExactly("m1");
            assertThat(result.agentId()).as(stderr).isEqualTo("b");
        }
    }

    @Test
    void recordsWorkerCodeOutcomesInFailureStore() throws Exception {
        Fixture f = fixture(modelScript("m1", "boom: build failed"), okScript("b-ok"));

        ExecutionResult result = f.run(true, Map.of("a", new ModelOptions("m1", null)));

        assertThat(result.agentId()).isEqualTo("b");
        for (int i = 0; i < 2; i++) {
            f.run(true, Map.of("a", new ModelOptions("m1", null)));
        }
        // a failed 3 times in a row on CODE, so it is demoted and b is tried first afterwards.
        assertThat(f.failures.isDemoted("a")).isTrue();
        assertThat(f.failures.isDemoted("b")).isFalse();
        int callsBefore = f.calls("a").size();
        ExecutionResult next = f.run(true, Map.of("a", new ModelOptions("m1", null)));
        assertThat(next.agentId()).isEqualTo("b");
        assertThat(f.calls("a")).hasSize(callsBefore);
    }

    @Test
    void readOnlyPhasesDoNotAffectWorkerFailureHistory() throws Exception {
        Fixture f = fixture(modelScript("m1", "boom: build failed"), okScript("b-ok"));
        for (int i = 0; i < 4; i++) {
            f.runPhase(TaskPhase.REVIEW, false, Map.of("a", new ModelOptions("m1", null)));
        }
        assertThat(f.failures.isDemoted("a")).isFalse();
    }

    @Test
    void defaultModelCooldownIsHonoredWhenOnlyFallbacksAreConfigured() throws Exception {
        String script = """
                #!/bin/sh
                /bin/cat >/dev/null
                echo "$*" >> "%s/a.calls"
                case "$*" in
                    *--model*) echo "a-fallback-ok";;
                    *) echo '%s' >&2; exit 3;;
                esac
                """.formatted(tempDir, QUOTA);
        Fixture f = fixture(script, okScript("b-ok"));
        Map<String, ModelOptions> options = Map.of("a", new ModelOptions(null, null, List.of("m2")));

        ExecutionResult first = f.run(false, options);
        ExecutionResult second = f.run(false, options);

        assertThat(first.agentId()).isEqualTo("a");
        assertThat(first.failoverTrail()).containsExactly("a/default:quota_exhausted", "a:ok");
        assertThat(f.cooldowns.isModelCoolingDown("a", null, Instant.now().getEpochSecond())).isTrue();
        assertThat(second.isSuccess()).isTrue();
        assertThat(second.failoverTrail()).containsExactly("a/default:model_cooldown", "a:ok");
        List<String> calls = f.calls("a");
        assertThat(calls).hasSize(3);
        assertThat(calls.get(2)).contains("m2");
    }

    @Test
    void failoverOntoCappedWorkerRespectsItsRuntimeLimit() throws Exception {
        Path active = Files.createDirectories(tempDir.resolve("active"));
        String failA = "#!/bin/sh\n/bin/cat >/dev/null\necho 'boom: build failed' >&2\nexit 3\n";
        String slowB = """
                #!/bin/sh
                /bin/cat >/dev/null
                touch "%1$s/$$"
                ls "%1$s" | wc -l >> "%2$s/b.concurrency"
                sleep 0.4
                rm -f "%1$s/$$"
                echo b-ok
                """.formatted(active, tempDir);
        Fixture f = fixture(failA, slowB);
        Map<String, Integer> limits = Map.of("b", 1);
        int tasks = 4;
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(tasks);
        try {
            List<java.util.concurrent.Future<ExecutionResult>> futures = new java.util.ArrayList<>();
            for (int i = 0; i < tasks; i++) {
                futures.add(pool.submit(() -> f.failover.executeWithFailover(
                        new StrengthRouter.RoutingCriteria(TaskPhase.CODE, "", Set.of(), null, null, null),
                        "implement", tempDir, true, Duration.ofSeconds(20), Map.of(), limits)));
            }
            for (var fut : futures) {
                ExecutionResult r = fut.get();
                assertThat(r.isSuccess()).isTrue();
                assertThat(r.agentId()).isEqualTo("b");
            }
        } finally {
            pool.shutdownNow();
        }
        List<String> seen = Files.readAllLines(tempDir.resolve("b.concurrency"));
        assertThat(seen).hasSize(tasks);
        assertThat(seen.stream().map(String::trim).mapToInt(Integer::parseInt).max().orElse(0)).isEqualTo(1);
    }

    @Test
    void singleWorkerAllModelsCoolingReturnsFailedResultWithoutThrowing() throws Exception {
        Fixture f = singleWorkerFixture(modelScript("m1,m2", QUOTA));
        f.cooldowns.recordModel("a", "m1", FailureKind.QUOTA_EXHAUSTED, 600, "quota");
        f.cooldowns.recordModel("a", "m2", FailureKind.RATE_LIMITED, 120, "rate limit");
        Map<String, ModelOptions> options = Map.of("a", new ModelOptions("m1", null, List.of("m2")));

        ExecutionResult result = f.run(true, options);

        assertThat(result.isSuccess()).isFalse();
        assertThat(result.agentId()).isEqualTo("a");
        assertThat(result.failureKind()).isEqualTo(FailureKind.QUOTA_EXHAUSTED);
        assertThat(result.stderr()).contains("a").contains("m1").contains("m2");
        assertThat(result.failoverTrail()).containsExactly("a/m1:model_cooldown", "a/m2:model_cooldown");
        assertThat(f.calls("a")).isEmpty();
    }

    @Test
    void interruptWhileWaitingForWorkerPermitCancelsWithoutStartingSecondCli() throws Exception {
        Path started = tempDir.resolve("a.started");
        Path release = tempDir.resolve("a.release");
        String blockingA = """
                #!/bin/sh
                /bin/cat >/dev/null
                echo "$2" >> "%1$s/a.calls"
                touch "%2$s"
                i=0
                while [ ! -f "%3$s" ] && [ "$i" -lt 100 ]; do
                    sleep 0.05
                    i=$((i+1))
                done
                echo a-ok
                """.formatted(tempDir, started, release);
        Fixture f = fixture(blockingA, okScript("b-ok"));
        Map<String, ModelOptions> options = Map.of("a", new ModelOptions("m1", null, List.of("m2")));
        Map<String, Integer> limits = Map.of("a", 1);

        var firstResult = new java.util.concurrent.atomic.AtomicReference<ExecutionResult>();
        var secondResult = new java.util.concurrent.atomic.AtomicReference<ExecutionResult>();
        var secondInterruptedAfter = new java.util.concurrent.atomic.AtomicBoolean(false);

        Thread first = new Thread(() -> firstResult.set(f.failover.executeWithFailover(
                new StrengthRouter.RoutingCriteria(TaskPhase.CODE, "", Set.of(), null, null, null),
                "task 1", tempDir, true, Duration.ofSeconds(20), options, limits)));
        Thread second = new Thread(() -> {
            ExecutionResult res = f.failover.executeWithFailover(
                    new StrengthRouter.RoutingCriteria(TaskPhase.CODE, "", Set.of(), null, null, null),
                    "task 2", tempDir, true, Duration.ofSeconds(20), options, limits);
            secondResult.set(res);
            secondInterruptedAfter.set(Thread.currentThread().isInterrupted());
        });

        first.start();
        awaitCondition(() -> Files.exists(started), Duration.ofSeconds(5));

        second.start();
        awaitCondition(() -> f.uiOutput().split("路由评分", -1).length - 1 >= 2
                && second.getState() == Thread.State.WAITING, Duration.ofSeconds(5));
        second.interrupt();
        second.join(5_000L);
        assertThat(second.isAlive()).isFalse();

        Files.writeString(release, "go");
        first.join(5_000L);
        assertThat(first.isAlive()).isFalse();

        assertThat(firstResult.get().isSuccess()).isTrue();
        ExecutionResult cancelled = secondResult.get();
        assertThat(cancelled).isNotNull();
        assertThat(cancelled.isSuccess()).isFalse();
        assertThat(cancelled.failureKind()).isEqualTo(FailureKind.CANCELLED);
        assertThat(cancelled.stderr()).contains("worker slot");
        assertThat(cancelled.failoverTrail()).containsExactly("a:cancelled");
        assertThat(secondInterruptedAfter.get()).isTrue();
        assertThat(f.calls("a")).containsExactly("m1");
        assertThat(f.calls("b")).isEmpty();
        assertThat(f.failures.isDemoted("a")).isFalse();
        assertThat(f.cooldowns.activeFor("a", Instant.now().getEpochSecond())).isEmpty();
    }

    @Test
    void interruptDuringRetryBackoffCancelsImmediatelyWithoutFailover() throws Exception {
        Path started = tempDir.resolve("backoff.started");
        String transientA = """
                #!/bin/sh
                /bin/cat >/dev/null
                echo "$2" >> "%1$s/a.calls"
                touch "%2$s"
                echo 'read ECONNRESET: connection reset by peer' >&2
                exit 1
                """.formatted(tempDir, started);
        Fixture f = new Fixture(tempDir, transientA, okScript("b-ok"), 2, 5_000L, Duration.ofSeconds(20), true);
        Map<String, ModelOptions> options = Map.of("a", new ModelOptions("m1", null, List.of("m2")));

        var resultRef = new java.util.concurrent.atomic.AtomicReference<ExecutionResult>();
        var interruptedAfter = new java.util.concurrent.atomic.AtomicBoolean(false);
        Thread worker = new Thread(() -> {
            ExecutionResult res = f.run(true, options);
            resultRef.set(res);
            interruptedAfter.set(Thread.currentThread().isInterrupted());
        });

        worker.start();
        awaitCondition(() -> f.uiOutput().contains("同一 CLI 重试 1/")
                && worker.getState() == Thread.State.TIMED_WAITING, Duration.ofSeconds(5));
        worker.interrupt();
        worker.join(3_000L);
        assertThat(worker.isAlive()).isFalse();

        ExecutionResult res = resultRef.get();
        assertThat(res).isNotNull();
        assertThat(res.isSuccess()).isFalse();
        assertThat(res.failureKind()).isEqualTo(FailureKind.CANCELLED);
        assertThat(res.stderr()).contains("retry backoff");
        assertThat(res.failoverTrail()).containsExactly("a:retry1", "a:cancelled");
        assertThat(interruptedAfter.get()).isTrue();
        assertThat(f.calls("a")).containsExactly("m1");
        assertThat(f.calls("b")).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void interruptDuringPostExitOutputDrainCancels(boolean routeThroughFailover) throws Exception {
        Path descendantPid = tempDir.resolve("sleep.pid");
        Fixture f = fixture("""
                #!/bin/sh
                /bin/cat >/dev/null
                echo "$2" >> "%1$s/a.calls"
                sleep 20 &
                echo "$!" > "%2$s"
                # Give the reader time to enter the pipe read before this process exits.
                sleep 0.2
                exit 0
                """.formatted(tempDir, descendantPid), okScript("b-ok"));
        ModelOptions model = new ModelOptions("m1", null, List.of("m2"));
        var result = new AtomicReference<ExecutionResult>();
        var interruptedAfter = new AtomicBoolean();
        Thread worker = new Thread(() -> {
            ExecutionResult res = routeThroughFailover
                    ? f.run(true, Map.of("a", model))
                    : new CliRunner(f.registry).executeConfigured(f.registry.findSpec("a").orElseThrow(),
                            TaskPhase.CODE, "implement", tempDir, true, model, Duration.ofSeconds(10), null);
            result.set(res);
            interruptedAfter.set(Thread.currentThread().isInterrupted());
        });
        worker.start();
        try {
            awaitCondition(() -> worker.getState() == Thread.State.TIMED_WAITING
                    && java.util.Arrays.stream(worker.getStackTrace()).anyMatch(frame ->
                            frame.getClassName().equals(CliRunner.class.getName())
                                    && frame.getMethodName().equals("awaitReader")), Duration.ofSeconds(5));
            worker.interrupt();
            worker.join(3_000L);

            assertThat(worker.isAlive()).isFalse();
            assertThat(result.get().failureKind()).isEqualTo(FailureKind.CANCELLED);
            assertThat(result.get().isSuccess()).isFalse();
            assertThat(interruptedAfter.get()).isTrue();
            if (routeThroughFailover) {
                assertThat(result.get().failoverTrail()).containsExactly("a:cancelled");
                assertThat(Files.exists(tempDir.resolve("worker-failures.json"))).isFalse();
            }
            assertThat(f.cooldowns.listActive(Instant.now().getEpochSecond())).isEmpty();
            assertThat(f.calls("a")).containsExactly("m1");
            assertThat(f.calls("b")).isEmpty();
        } finally {
            worker.interrupt();
            if (Files.isRegularFile(descendantPid)) {
                long pid = Long.parseLong(Files.readString(descendantPid).trim());
                ProcessHandle.of(pid).ifPresent(ProcessHandle::destroyForcibly);
            }
            worker.join(3_000L);
        }
    }

    @Test
    void mixedCaseAgentIdEnforcesRuntimeWorkerPermitAcrossPrimaryAndFailover() throws Exception {
        Path active = Files.createDirectories(tempDir.resolve("mixed-active"));
        String failA = "#!/bin/sh\n/bin/cat >/dev/null\necho 'boom: build failed' >&2\nexit 3\n";
        String slowMixed = """
                #!/bin/sh
                /bin/cat >/dev/null
                touch "%1$s/$$"
                ls "%1$s" | wc -l >> "%2$s/myagent.concurrency"
                sleep 0.3
                rm -f "%1$s/$$"
                echo myagent-ok
                """.formatted(active, tempDir);
        Fixture f = new Fixture(tempDir, failA, slowMixed, 2, 0L, Duration.ofSeconds(20), true, "MyAgent");
        Map<String, Integer> limits = new TeamConfig(
                null, List.of(), List.of(), 3, Map.of(), Map.of(), Map.of("MyAgent", 1)).workerLimits();
        assertThat(limits).containsExactly(Map.entry("myagent", 1));

        int tasks = 4;
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(tasks);
        try {
            List<java.util.concurrent.Future<ExecutionResult>> futures = new java.util.ArrayList<>();
            for (int i = 0; i < tasks; i++) {
                // Mix direct primary dispatches to MyAgent and failovers from "a" onto MyAgent.
                String preferred = (i % 2 == 0) ? "MyAgent" : null;
                futures.add(pool.submit(() -> f.failover.executeWithFailover(
                        new StrengthRouter.RoutingCriteria(TaskPhase.CODE, "", Set.of(), preferred, null, null),
                        "implement", tempDir, true, Duration.ofSeconds(20), Map.of(), limits)));
            }
            for (var fut : futures) {
                ExecutionResult r = fut.get();
                assertThat(r.isSuccess()).isTrue();
                assertThat(r.agentId()).isEqualTo("MyAgent");
            }
        } finally {
            pool.shutdownNow();
        }
        List<String> seen = Files.readAllLines(tempDir.resolve("myagent.concurrency"));
        assertThat(seen).hasSize(tasks);
        assertThat(seen.stream().map(String::trim).mapToInt(Integer::parseInt).max().orElse(0)).isEqualTo(1);
    }

    @Test
    void queuedTaskSkipsModelCooledByTaskThatHeldTheWorkerSlot() throws Exception {
        Path started = tempDir.resolve("m1.started");
        Path release = tempDir.resolve("m1.release");
        Fixture f = fixture(blockingScript("m1", started, release, QUOTA), okScript("b-ok"));
        Map<String, ModelOptions> options = Map.of("a", new ModelOptions("m1", null, List.of("m2")));

        ExecutionResult[] results = runTwoQueuedTasks(f, options, Map.of("a", 1), started, release);

        assertThat(results[0].isSuccess()).isTrue();
        assertThat(results[0].agentId()).isEqualTo("a");
        assertThat(results[0].failoverTrail()).containsExactly("a/m1:quota_exhausted", "a:ok");
        // The queued task was routed before m1 cooled, but re-checks under the slot and skips it.
        assertThat(results[1].isSuccess()).isTrue();
        assertThat(results[1].agentId()).isEqualTo("a");
        assertThat(results[1].failoverTrail()).containsExactly("a/m1:model_cooldown", "a:ok");
        assertThat(f.calls("a")).containsExactlyInAnyOrder("m1", "m2", "m2");
        assertThat(f.calls("b")).isEmpty();
        long now = Instant.now().getEpochSecond();
        assertThat(f.cooldowns.isModelCoolingDown("a", "m1", now)).isTrue();
        assertThat(f.cooldowns.activeFor("a", now)).isEmpty();
    }

    @Test
    void queuedTaskSkipsCliCooledByAuthFailureOfTaskThatHeldTheWorkerSlot() throws Exception {
        Path started = tempDir.resolve("auth.started");
        Path release = tempDir.resolve("auth.release");
        Fixture f = fixture(blockingScript("m1", started, release,
                "Error: not logged in. Please run kiro-cli login"), okScript("b-ok"));
        Map<String, ModelOptions> options = Map.of("a", new ModelOptions("m1", null));

        long before = Instant.now().getEpochSecond();
        ExecutionResult[] results = runTwoQueuedTasks(f, options, Map.of("a", 1), started, release);

        assertThat(results[0].agentId()).isEqualTo("b");
        assertThat(results[0].failoverTrail()).containsExactly("a:auth_required", "b:ok");
        assertThat(results[1].agentId()).isEqualTo("b");
        assertThat(results[1].failoverTrail()).containsExactly("a:cooldown", "b:ok");
        assertThat(f.calls("a")).containsExactly("m1");
        assertThat(f.calls("b")).hasSize(2);
        var cooldown = f.cooldowns.activeFor("a", Instant.now().getEpochSecond()).orElseThrow();
        assertThat(cooldown.kind()).isEqualTo(FailureKind.AUTH_REQUIRED);
        assertThat(cooldown.triggeredAtEpochSec()).isGreaterThanOrEqualTo(before);
        // Only the executed attempt counts as a worker failure; the skip does not.
        assertThat(f.failures.isDemoted("a")).isFalse();
    }

    private static String blockingScript(String blockingModel, Path started, Path release, String stderr) {
        return """
                #!/bin/sh
                /bin/cat >/dev/null
                echo "$2" >> "%1$s/a.calls"
                if [ "$2" = "%2$s" ]; then
                    touch "%3$s"
                    i=0
                    while [ ! -f "%4$s" ] && [ "$i" -lt 200 ]; do
                        sleep 0.05
                        i=$((i+1))
                    done
                    echo '%5$s' >&2
                    exit 3
                fi
                echo "a-$2-ok"
                """.formatted(started.getParent(), blockingModel, started, release, stderr);
    }

    /**
     * Routes two CODE tasks that share a worker cap of 1: the first holds the slot inside the CLI
     * until released, the second is already routed and queued on the slot before the release.
     */
    private static ExecutionResult[] runTwoQueuedTasks(
            Fixture f, Map<String, ModelOptions> options, Map<String, Integer> limits, Path started, Path release
    ) throws Exception {
        ExecutionResult[] results = new ExecutionResult[2];
        Thread first = new Thread(() -> results[0] = f.failover.executeWithFailover(
                new StrengthRouter.RoutingCriteria(TaskPhase.CODE, "", Set.of(), null, null, null),
                "task 1", f.dir, true, Duration.ofSeconds(20), options, limits));
        Thread second = new Thread(() -> results[1] = f.failover.executeWithFailover(
                new StrengthRouter.RoutingCriteria(TaskPhase.CODE, "", Set.of(), null, null, null),
                "task 2", f.dir, true, Duration.ofSeconds(20), options, limits));
        try {
            first.start();
            awaitCondition(() -> Files.exists(started), Duration.ofSeconds(5));
            second.start();
            awaitCondition(() -> f.uiOutput().split("路由评分", -1).length - 1 >= 2
                    && second.getState() == Thread.State.WAITING, Duration.ofSeconds(5));
            Files.writeString(release, "go");
            first.join(10_000L);
            second.join(10_000L);
            assertThat(first.isAlive()).isFalse();
            assertThat(second.isAlive()).isFalse();
        } finally {
            Files.writeString(release, "go");
            first.interrupt();
            second.interrupt();
        }
        return results;
    }

    @Test
    void bareEofIsNotTransientWhileQualifiedNetworkEofRemainsTransient() throws Exception {
        ExecutionResult parserEof = new ExecutionResult(
                "a", "vendor-a", TaskPhase.CODE, 1, "",
                "SyntaxError: parser reached EOF at line 10", 10L, FailureKind.EXECUTION_ERROR, 0L, List.of());
        ExecutionResult unexpectedEof = new ExecutionResult(
                "a", "vendor-a", TaskPhase.CODE, 1, "",
                "read tcp: unexpected EOF while reading stream", 10L, FailureKind.EXECUTION_ERROR, 0L, List.of());
        ExecutionResult prematureClose = new ExecutionResult(
                "a", "vendor-a", TaskPhase.CODE, 1, "",
                "http2: premature close on response body", 10L, FailureKind.EXECUTION_ERROR, 0L, List.of());
        ExecutionResult prematureEof = new ExecutionResult(
                "a", "vendor-a", TaskPhase.CODE, 1, "",
                "TLS stream hit premature EOF", 10L, FailureKind.EXECUTION_ERROR, 0L, List.of());

        assertThat(FailoverExecutor.isTransient(parserEof)).isFalse();
        assertThat(FailoverExecutor.isTransient(unexpectedEof)).isTrue();
        assertThat(FailoverExecutor.isTransient(prematureClose)).isTrue();
        assertThat(FailoverExecutor.isTransient(prematureEof)).isTrue();

        Fixture f = fixture(modelScript("m1", "SyntaxError: parser reached EOF at line 10"), okScript("b-ok"));
        ExecutionResult result = f.run(false, Map.of("a", new ModelOptions("m1", null)));
        assertThat(result.isSuccess()).isTrue();
        assertThat(result.agentId()).isEqualTo("b");
        assertThat(f.calls("a")).containsExactly("m1");
        assertThat(result.failoverTrail()).containsExactly("a:execution_error", "b:ok");
    }

    private static void awaitCondition(java.util.function.BooleanSupplier condition, Duration timeout)
            throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("Timed out waiting for condition");
            }
            Thread.sleep(10L);
        }
    }

    // --- fixtures --------------------------------------------------------------------------

    private Fixture fixture(String scriptA, String scriptB) throws Exception {
        return fixture(scriptA, scriptB, 2, Duration.ofSeconds(20));
    }

    private Fixture fixture(String scriptA, String scriptB, int retries, Duration timeout) throws Exception {
        return new Fixture(tempDir, scriptA, scriptB, retries, 0L, timeout, true);
    }

    private Fixture singleWorkerFixture(String scriptA) throws Exception {
        return new Fixture(tempDir, scriptA, null, 2, 0L, Duration.ofSeconds(20), false);
    }

    private String modelScript(String failingModels, String stderr) {
        return modelScript(tempDir, failingModels, stderr);
    }

    private static String modelScript(Path dir, String failingModels, String stderr) {
        return """
                #!/bin/sh
                /bin/cat >/dev/null
                echo "$2" >> "%s/a.calls"
                case ",%s," in
                    *",$2,"*) echo '%s' >&2; exit 3;;
                esac
                echo "a-$2-ok"
                """.formatted(dir, failingModels, stderr);
    }

    private String okScript(String out) {
        return okScript(tempDir, out);
    }

    private static String okScript(Path dir, String out) {
        return """
                #!/bin/sh
                /bin/cat >/dev/null
                echo "$2" >> "%s/b.calls"
                echo '%s'
                """.formatted(dir, out);
    }

    private static final class Fixture {
        final Path dir;
        final CooldownStore cooldowns;
        final WorkerFailureStore failures;
        final AgentRegistry registry;
        final FailoverExecutor failover;
        final ByteArrayOutputStream uiOut = new ByteArrayOutputStream();

        Fixture(Path dir, String scriptA, String scriptB, int retries, Duration timeout) throws Exception {
            this(dir, scriptA, scriptB, retries, 0L, timeout, true);
        }

        Fixture(
                Path dir,
                String scriptA,
                String scriptB,
                int retries,
                long backoffMs,
                Duration timeout,
                boolean includeB
        ) throws Exception {
            this(dir, scriptA, scriptB, retries, backoffMs, timeout, includeB, "b");
        }

        Fixture(
                Path dir,
                String scriptA,
                String scriptB,
                int retries,
                long backoffMs,
                Duration timeout,
                boolean includeB,
                String secondAgentId
        ) throws Exception {
            this.dir = dir;
            Path binA = write(dir.resolve("a-cli"), scriptA);
            AgentSpec a = spec("a", "vendor-a", binA, 100);
            List<AgentSpec> specs = new java.util.ArrayList<>();
            specs.add(a);
            if (includeB) {
                Path binB = write(dir.resolve("b-cli"), scriptB);
                specs.add(spec(secondAgentId, "vendor-b", binB, 40));
            }
            this.cooldowns = new CooldownStore(dir.resolve("cooldowns.json"));
            this.failures = new WorkerFailureStore(dir.resolve("worker-failures.json"), 5, 3, 600,
                    () -> Instant.now().getEpochSecond());
            this.registry = new AgentRegistry(cooldowns, specs, List.of(dir));
            this.failover = new FailoverExecutor(
                    new StrengthRouter(registry, failures),
                    new CliRunner(registry),
                    cooldowns,
                    new ConsoleUi(new PrintStream(uiOut, true, StandardCharsets.UTF_8),
                            false, false, false),
                    failures,
                    retries,
                    backoffMs);
            this.timeout = timeout;
        }

        String uiOutput() {
            return uiOut.toString(StandardCharsets.UTF_8);
        }

        private final Duration timeout;

        ExecutionResult run(boolean write, Map<String, ModelOptions> options) {
            return runPhase(TaskPhase.CODE, write, options);
        }

        ExecutionResult runPhase(TaskPhase phase, boolean write, Map<String, ModelOptions> options) {
            return failover.executeWithFailover(
                    new StrengthRouter.RoutingCriteria(phase, "", Set.of(), null, null, null),
                    "implement the change", dir, write, timeout, options);
        }

        List<String> calls(String agent) throws Exception {
            Path log = dir.resolve(agent + ".calls");
            return Files.isRegularFile(log) ? Files.readAllLines(log) : List.of();
        }

        private static AgentSpec spec(String id, String vendor, Path bin, int codeStrength) {
            return new AgentSpec(id, id, vendor, bin.toAbsolutePath().toString(), List.of(), List.of(),
                    List.of("--version"), "--model", null, Map.of(TaskPhase.CODE, codeStrength,
                    TaskPhase.REVIEW, codeStrength), List.of(), true);
        }

        private static Path write(Path path, String script) throws Exception {
            Files.writeString(path, script.endsWith("\n") ? script : script + "\n");
            Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rwxr-xr-x"));
            return path;
        }
    }
}

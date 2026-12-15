package io.speedle.steam.router;

import static org.assertj.core.api.Assertions.assertThat;

import io.speedle.steam.agent.AgentRegistry;
import io.speedle.steam.agent.CliRunner;
import io.speedle.steam.agent.CooldownStore;
import io.speedle.steam.model.AgentSpec;
import io.speedle.steam.model.ExecutionResult;
import io.speedle.steam.model.FailureKind;
import io.speedle.steam.model.ModelOptions;
import io.speedle.steam.model.TaskPhase;
import io.speedle.steam.util.ConsoleUi;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class FailoverInteractiveBudgetTest {
    private static final String STALL = """
            #!/bin/sh
            /bin/cat >/dev/null
            echo x >> "%s/a.calls"
            echo "partial progress: reading files"
            exec sleep 30
            """;

    @TempDir
    Path dir;

    @Test
    void timeoutAfterPartialProgressFailsOverWithoutRestartingTimedOutCli() throws Exception {
        FailoverExecutor ex = executor(STALL.formatted(dir), okScript(), true);

        long t0 = System.nanoTime();
        ExecutionResult res = ask(ex, Duration.ofSeconds(1), Duration.ofSeconds(20));

        assertThat(res.isSuccess()).isTrue();
        assertThat(res.agentId()).isEqualTo("b");
        assertThat(calls("a")).hasSize(1);
        assertThat(res.failoverTrail()).containsExactly("a:timeout", "b:ok");
        assertThat(Duration.ofNanos(System.nanoTime() - t0)).isLessThan(Duration.ofSeconds(15));
    }

    @Test
    void timeoutWithoutFallbackReturnsPromptlyAfterSingleAttempt() throws Exception {
        FailoverExecutor ex = executor(STALL.formatted(dir), null, false);

        long t0 = System.nanoTime();
        ExecutionResult res = ask(ex, Duration.ofSeconds(1), Duration.ofSeconds(20));

        assertThat(res.isSuccess()).isFalse();
        assertThat(res.failureKind()).isEqualTo(FailureKind.TIMEOUT);
        assertThat(calls("a")).hasSize(1);
        assertThat(Duration.ofNanos(System.nanoTime() - t0)).isLessThan(Duration.ofSeconds(10));
    }

    @Test
    void totalBudgetClampsAttemptTimeoutAndStopsFurtherCandidates() throws Exception {
        FailoverExecutor ex = executor(STALL.formatted(dir), okScript(), true);

        long t0 = System.nanoTime();
        ExecutionResult res = ask(ex, Duration.ofSeconds(60), Duration.ofSeconds(2));

        assertThat(res.isSuccess()).isFalse();
        assertThat(res.failureKind()).isEqualTo(FailureKind.TIMEOUT);
        assertThat(calls("a")).hasSize(1);
        assertThat(calls("b")).isEmpty();
        assertThat(Duration.ofNanos(System.nanoTime() - t0)).isLessThan(Duration.ofSeconds(15));
    }

    @Test
    void fastTransportRetryStillHappensInInteractivePath() throws Exception {
        String flaky = """
                #!/bin/sh
                /bin/cat >/dev/null
                echo x >> "%s/a.calls"
                if [ "$(wc -l < "%s/a.calls")" -lt 2 ]; then echo 'read: ECONNRESET' >&2; exit 1; fi
                echo a-ok
                """.formatted(dir, dir);
        FailoverExecutor ex = executor(flaky, okScript(), true);

        ExecutionResult res = ask(ex, Duration.ofSeconds(10), Duration.ofSeconds(20));

        assertThat(res.isSuccess()).isTrue();
        assertThat(res.agentId()).isEqualTo("a");
        assertThat(calls("a")).hasSize(2);
        assertThat(calls("b")).isEmpty();
    }

    @Test
    void hugeBudgetDoesNotOverflowAndStillRuns() throws Exception {
        FailoverExecutor ex = executor(STALL.formatted(dir), okScript(), true);

        ExecutionResult res = ask(ex, Duration.ofSeconds(1), Duration.ofSeconds(Long.MAX_VALUE));

        assertThat(res.isSuccess()).isTrue();
        assertThat(res.agentId()).isEqualTo("b");
    }

    @Test
    void backoffConsumingBudgetReturnsGenuineFailureWithoutFurtherLaunch() throws Exception {
        String flaky = """
                #!/bin/sh
                /bin/cat >/dev/null
                echo x >> "%s/a.calls"
                echo 'read: ECONNRESET' >&2
                exit 1
                """.formatted(dir);
        FailoverExecutor ex = executor(flaky, okScript(), true, 60_000L);

        long t0 = System.nanoTime();
        ExecutionResult res = ask(ex, Duration.ofSeconds(10), Duration.ofSeconds(3));

        assertThat(res.isSuccess()).isFalse();
        assertThat(res.failureKind()).isEqualTo(FailureKind.EXECUTION_ERROR);
        assertThat(res.agentId()).isEqualTo("a");
        assertThat(res.stderr()).contains("ECONNRESET");
        assertThat(res.failoverTrail()).contains("a:retry1").doesNotContain("b:ok");
        assertThat(calls("a")).hasSize(1);
        assertThat(calls("b")).isEmpty();
        assertThat(Duration.ofNanos(System.nanoTime() - t0)).isLessThan(Duration.ofSeconds(15));
    }

    @Test
    void modelChainQuotaConsumingBudgetReturnsGenuine429WithoutFabricatedTimeout() throws Exception {
        List<String> launched = java.util.Collections.synchronizedList(new ArrayList<>());
        CooldownStore cooldowns = new CooldownStore(dir.resolve("cooldowns.json"));
        List<AgentSpec> specs = List.of(
                spec("a", "vendor-a", write(dir.resolve("a-cli"), okScript()), 100),
                spec("b", "vendor-b", write(dir.resolve("b-cli"), okScript()), 40));
        AgentRegistry registry = new AgentRegistry(cooldowns, specs, List.of(dir));
        // Slow stub that ignores the clamped timeout: the 429 arrives only after the budget is spent.
        CliRunner slow429 = new CliRunner(registry) {
            @Override
            public ExecutionResult executeConfigured(
                    AgentSpec spec, TaskPhase phase, String prompt, Path workingDirectory, boolean allowWrite,
                    ModelOptions options, Duration timeout, Duration stallTimeout,
                    java.util.function.Consumer<String> liveLineListener
            ) {
                launched.add(spec.id() + "/" + options.model());
                try {
                    Thread.sleep(1_500L);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return new ExecutionResult(spec.id(), spec.vendor(), phase, 1, "",
                        "HTTP 429 Too Many Requests: rate limit for " + options.model(), 1_500L,
                        FailureKind.RATE_LIMITED, 60L, List.of());
            }
        };
        FailoverExecutor ex = new FailoverExecutor(
                new StrengthRouter(registry, null), slow429, cooldowns,
                new ConsoleUi(new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8),
                        false, false, false),
                null, 2, 0L);

        ExecutionResult res = ex.executeInteractive(
                new StrengthRouter.RoutingCriteria(TaskPhase.EXPLORE, "", Set.of(), null, null, null),
                "question", dir, Duration.ofSeconds(10), Duration.ofSeconds(1),
                Map.of("a", new ModelOptions("m1", null, List.of("m2"))));

        assertThat(launched).containsExactly("a/m1");
        assertThat(res.isSuccess()).isFalse();
        assertThat(res.failureKind()).isEqualTo(FailureKind.RATE_LIMITED);
        assertThat(res.agentId()).isEqualTo("a");
        assertThat(res.stderr()).contains("429").contains("m1");
        assertThat(res.failoverTrail()).containsExactly("a/m1:rate_limited", "a:budget_exhausted");
        long now = java.time.Instant.now().getEpochSecond();
        assertThat(cooldowns.activeModelCooldown("a", "m1", now)).isPresent();
        assertThat(cooldowns.activeModelCooldown("a", "m2", now)).isEmpty();
    }

    private ExecutionResult ask(FailoverExecutor ex, Duration attempt, Duration budget) {
        return ex.executeInteractive(
                new StrengthRouter.RoutingCriteria(TaskPhase.EXPLORE, "", Set.of(), null, null, null),
                "question", dir, attempt, budget, Map.of());
    }

    private List<String> calls(String agent) throws Exception {
        Path log = dir.resolve(agent + ".calls");
        return Files.isRegularFile(log) ? Files.readAllLines(log) : List.of();
    }

    private String okScript() {
        return """
                #!/bin/sh
                /bin/cat >/dev/null
                echo x >> "%s/b.calls"
                echo b-answer
                """.formatted(dir);
    }

    private FailoverExecutor executor(String scriptA, String scriptB, boolean includeB) throws Exception {
        return executor(scriptA, scriptB, includeB, 0L);
    }

    private FailoverExecutor executor(String scriptA, String scriptB, boolean includeB, long backoffMillis)
            throws Exception {
        List<AgentSpec> specs = new ArrayList<>();
        specs.add(spec("a", "vendor-a", write(dir.resolve("a-cli"), scriptA), 100));
        if (includeB) {
            specs.add(spec("b", "vendor-b", write(dir.resolve("b-cli"), scriptB), 40));
        }
        CooldownStore cooldowns = new CooldownStore(dir.resolve("cooldowns.json"));
        AgentRegistry registry = new AgentRegistry(cooldowns, specs, List.of(dir));
        return new FailoverExecutor(
                new StrengthRouter(registry, null),
                new CliRunner(registry),
                cooldowns,
                new ConsoleUi(new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8),
                        false, false, false),
                null, 2, backoffMillis);
    }

    private static AgentSpec spec(String id, String vendor, Path bin, int strength) {
        return new AgentSpec(id, id, vendor, bin.toAbsolutePath().toString(), List.of(), List.of(),
                List.of("--version"), "--model", null,
                Map.of(TaskPhase.EXPLORE, strength), List.of(), true);
    }

    private static Path write(Path path, String script) throws Exception {
        Files.writeString(path, script);
        Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rwxr-xr-x"));
        return path;
    }
}

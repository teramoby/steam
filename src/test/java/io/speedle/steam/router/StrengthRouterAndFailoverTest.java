package io.speedle.steam.router;

import static org.assertj.core.api.Assertions.assertThat;

import io.speedle.steam.agent.AgentRegistry;
import io.speedle.steam.agent.CliRunner;
import io.speedle.steam.agent.CooldownStore;
import io.speedle.steam.model.AgentSpec;
import io.speedle.steam.model.CooldownEntry;
import io.speedle.steam.model.ExecutionResult;
import io.speedle.steam.model.FailureKind;
import io.speedle.steam.model.ModelOptions;
import io.speedle.steam.model.TaskPhase;
import io.speedle.steam.util.ConsoleUi;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class StrengthRouterAndFailoverTest {

    private static final Set<PosixFilePermission> EXECUTABLE =
            PosixFilePermissions.fromString("rwxr-xr-x");

    @TempDir
    Path tempDir;

    @Test
    void ranksByPhaseStrengthAndSpecialtyKeywordBoost() throws Exception {
        Path bin = writeExecutable(tempDir.resolve("noop-cli"), "#!/bin/sh\nexit 0\n");
        AgentSpec algorithms = agent(
                "algo", "vendor-algo", bin,
                Map.of(TaskPhase.PLAN, 40, TaskPhase.CODE, 70),
                List.of("java", "algorithms"));
        AgentSpec docs = agent(
                "docs", "vendor-docs", bin,
                Map.of(TaskPhase.PLAN, 95, TaskPhase.CODE, 84),
                List.of("docs"));
        StrengthRouter router = router(List.of(algorithms, docs));

        List<StrengthRouter.ScoredAgent> byStrength = router.rankCandidates(
                StrengthRouter.RoutingCriteria.simple(TaskPhase.CODE, "rename the module"));
        assertThat(byStrength).extracting(s -> s.spec().id()).containsExactly("docs", "algo");
        assertThat(byStrength.getFirst().score()).isEqualTo(84);
        assertThat(byStrength.get(1).score()).isEqualTo(70);

        List<StrengthRouter.ScoredAgent> boosted = router.rankCandidates(
                StrengthRouter.RoutingCriteria.simple(TaskPhase.CODE, "Implement java algorithms for the parser"));
        assertThat(boosted).extracting(s -> s.spec().id()).containsExactly("algo", "docs");
        assertThat(boosted.getFirst().score()).isEqualTo(70 + 8 + 8);
        assertThat(boosted.get(1).score()).isEqualTo(84);

        List<StrengthRouter.ScoredAgent> planPhase = router.rankCandidates(
                StrengthRouter.RoutingCriteria.simple(TaskPhase.PLAN, "Implement java algorithms for the parser"));
        assertThat(planPhase).extracting(s -> s.spec().id()).containsExactly("docs", "algo");
        assertThat(planPhase.getFirst().score()).isEqualTo(95);
        assertThat(planPhase.get(1).score()).isEqualTo(40 + 8 + 8);
    }

    @Test
    void addsHeterogeneousCrossVendorBonusOnlyForReviewAndJudge() throws Exception {
        Path bin = writeExecutable(tempDir.resolve("noop-cli"), "#!/bin/sh\nexit 0\n");
        AgentSpec author = agent("author", "vendor-a", bin, Map.of(TaskPhase.REVIEW, 80, TaskPhase.JUDGE, 80, TaskPhase.CODE, 80), List.of());
        AgentSpec sameVendor = agent("sibling", "vendor-a", bin, Map.of(TaskPhase.REVIEW, 80, TaskPhase.JUDGE, 80, TaskPhase.CODE, 80), List.of());
        AgentSpec otherVendor = agent("other", "vendor-b", bin, Map.of(TaskPhase.REVIEW, 80, TaskPhase.JUDGE, 80, TaskPhase.CODE, 80), List.of());
        StrengthRouter router = router(List.of(author, sameVendor, otherVendor));

        for (TaskPhase phase : List.of(TaskPhase.REVIEW, TaskPhase.JUDGE)) {
            List<StrengthRouter.ScoredAgent> ranked = router.rankCandidates(new StrengthRouter.RoutingCriteria(
                    phase, "cross review", Set.of(), null, "author", "vendor-a"));
            assertThat(ranked).extracting(s -> s.spec().id()).containsExactly("other", "sibling", "author");
            assertThat(scoreOf(ranked, "other")).isEqualTo(80 + 50);
            assertThat(scoreOf(ranked, "sibling")).isEqualTo(80 + 30);
            assertThat(scoreOf(ranked, "author")).isEqualTo(80);
            assertThat(ranked.getFirst().reason()).contains("independent-cli", "heterogeneous-vendor");
        }

        List<StrengthRouter.ScoredAgent> codePhase = router.rankCandidates(new StrengthRouter.RoutingCriteria(
                TaskPhase.CODE, "cross review", Set.of(), null, "author", "vendor-a"));
        assertThat(scoreOf(codePhase, "other")).isEqualTo(80);
        assertThat(scoreOf(codePhase, "sibling")).isEqualTo(80);
        assertThat(scoreOf(codePhase, "author")).isEqualTo(80);
    }

    @Test
    void failsOverOnQuotaExhaustionAndRecordsCooldown() throws Exception {
        Path firstBin = writeExecutable(tempDir.resolve("first-cli"), """
                #!/bin/sh
                /bin/cat >/dev/null
                echo 'RESOURCE_EXHAUSTED (code 429): Individual quota reached. Resets in 15m' >&2
                exit 3
                """);
        Path secondBin = writeExecutable(tempDir.resolve("second-cli"), """
                #!/bin/sh
                /bin/cat >/dev/null
                echo 'second-ok'
                exit 0
                """);
        AgentSpec first = agent("first", "vendor-a", firstBin, Map.of(TaskPhase.CODE, 100), List.of("java"));
        AgentSpec second = agent("second", "vendor-b", secondBin, Map.of(TaskPhase.CODE, 40), List.of("docs"));
        CooldownStore store = new CooldownStore(tempDir.resolve("cooldowns.json"));
        AgentRegistry registry = new AgentRegistry(store, List.of(first, second), List.of(tempDir));
        ByteArrayOutputStream uiOut = new ByteArrayOutputStream();
        FailoverExecutor failover = new FailoverExecutor(
                new StrengthRouter(registry),
                new CliRunner(registry),
                store,
                new ConsoleUi(new PrintStream(uiOut, true, StandardCharsets.UTF_8), false, false, false)
        );

        ExecutionResult result = failover.executeWithFailover(
                StrengthRouter.RoutingCriteria.simple(TaskPhase.CODE, "java quota failover"),
                "implement the change",
                tempDir,
                false,
                Duration.ofSeconds(20)
        );

        assertThat(result.isSuccess()).isTrue();
        assertThat(result.exitCode()).isZero();
        assertThat(result.agentId()).isEqualTo("second");
        assertThat(result.stdout()).contains("second-ok");
        assertThat(result.failoverTrail()).containsExactly("first:quota_exhausted", "second:ok");

        String uiText = uiOut.toString(StandardCharsets.UTF_8);
        assertThat(uiText)
                .contains("▸ [first:code]", "⚡ [first:code]", "▸ [second:code]")
                .doesNotContain("⚡ [first]", "✖ [first]");

        long now = Instant.now().getEpochSecond();
        CooldownEntry cooled = store.activeFor("first", now).orElseThrow();
        assertThat(cooled.kind()).isEqualTo(FailureKind.QUOTA_EXHAUSTED);
        assertThat(cooled.untilEpochSec() - cooled.triggeredAtEpochSec()).isEqualTo(900L);
        assertThat(store.activeFor("second", now)).isEmpty();
    }

    @Test
    void failsOverOnUnsupportedModelEffortWithoutCoolingDownProvider() throws Exception {
        String rawMarker = "PRIVATE_RAW_EFFORT_MARKER_9481";
        String prompt = "SECRET_PROMPT_PAYLOAD_7321";
        Path firstBin = writeExecutable(tempDir.resolve("first-effort-cli"), """
                #!/bin/sh
                /bin/cat >/dev/null
                if [ "$2:$4" = "tiny:high" ]; then
                    echo 'PRIVATE_RAW_STDOUT_MARKER_9481'
                    echo 'model tiny does not support reasoning effort high PRIVATE_RAW_EFFORT_MARKER_9481' >&2
                    exit 1
                fi
                echo 'first-ok'
                exit 0
                """);
        Path backupBin = writeExecutable(tempDir.resolve("backup-effort-cli"), """
                #!/bin/sh
                /bin/cat >/dev/null
                echo 'backup-ok'
                exit 0
                """);
        AgentSpec first = new AgentSpec(
                "first",
                "first",
                "vendor-a",
                firstBin.toAbsolutePath().toString(),
                List.of(),
                List.of(),
                List.of("--version"),
                "--model",
                "tiny",
                Map.of(TaskPhase.CODE, 100),
                List.of("java"),
                true,
                new AgentSpec.EffortSpec(AgentSpec.EffortSpec.Syntax.FLAG, "--effort", List.of("high", "low"))
        );
        AgentSpec backup = agent("backup", "vendor-b", backupBin, Map.of(TaskPhase.CODE, 40), List.of("docs"));
        CooldownStore store = new CooldownStore(tempDir.resolve("effort-cooldowns.json"));
        AgentRegistry registry = new AgentRegistry(store, List.of(first, backup), List.of(tempDir));
        ByteArrayOutputStream uiOut = new ByteArrayOutputStream();
        FailoverExecutor failover = new FailoverExecutor(
                new StrengthRouter(registry),
                new CliRunner(registry),
                store,
                new ConsoleUi(new PrintStream(uiOut, true, StandardCharsets.UTF_8), false, false, false)
        );

        ExecutionResult result = failover.executeWithFailover(
                StrengthRouter.RoutingCriteria.simple(TaskPhase.CODE, "java effort failover"),
                prompt,
                tempDir,
                false,
                Duration.ofSeconds(20),
                Map.of("first", new ModelOptions("tiny", "high"))
        );

        assertThat(result.isSuccess()).isTrue();
        assertThat(result.exitCode()).isZero();
        assertThat(result.agentId()).isEqualTo("backup");
        assertThat(result.stdout()).contains("backup-ok");
        assertThat(result.failoverTrail()).containsExactly("first:model_unavailable", "backup:ok");

        String uiText = uiOut.toString(StandardCharsets.UTF_8);
        assertThat(uiText)
                .contains("▸ [first:code]", "⚡ [first:code]", "▸ [backup:code]", "model=tiny", "effort=high", "steam team")
                .doesNotContain(rawMarker)
                .doesNotContain(prompt)
                .doesNotContain("⚡ [first]");

        long now = Instant.now().getEpochSecond();
        assertThat(store.activeFor("first", now)).isEmpty();
        assertThat(store.activeFor("backup", now)).isEmpty();

        StrengthRouter.RoutingCriteria firstOnly = new StrengthRouter.RoutingCriteria(
                TaskPhase.CODE, "java effort failover", Set.of("first"), null, null, null);

        ExecutionResult allFail = failover.executeWithFailover(
                firstOnly,
                prompt,
                tempDir,
                false,
                Duration.ofSeconds(20),
                Map.of("first", new ModelOptions("tiny", "high"))
        );
        assertThat(allFail.isSuccess()).isFalse();
        assertThat(allFail.stdout()).isEmpty();
        assertThat(allFail.stderr())
                .contains("first", "model=tiny", "effort=high")
                .doesNotContain(rawMarker)
                .doesNotContain(prompt);
        assertThat(store.activeFor("first", Instant.now().getEpochSecond())).isEmpty();

        ExecutionResult retryLow = failover.executeWithFailover(
                firstOnly,
                prompt,
                tempDir,
                false,
                Duration.ofSeconds(20),
                Map.of("first", new ModelOptions("tiny", "low"))
        );
        assertThat(retryLow.isSuccess()).isTrue();
        assertThat(retryLow.exitCode()).isZero();
        assertThat(retryLow.agentId()).isEqualTo("first");
        assertThat(retryLow.stdout()).contains("first-ok");
    }

    @Test
    void rateLimitedResultRecordsCooldownThenStopsWhenThreadInterrupted() throws Exception {
        Path bin = writeExecutable(tempDir.resolve("noop-rate-cli"), "#!/bin/sh\nexit 0\n");
        AgentSpec first = agent("first", "vendor-a", bin, Map.of(TaskPhase.CODE, 100), List.of("java"));
        AgentSpec second = agent("second", "vendor-b", bin, Map.of(TaskPhase.CODE, 40), List.of("docs"));
        CooldownStore store = new CooldownStore(tempDir.resolve("rate-interrupt-cooldowns.json"));
        AgentRegistry registry = new AgentRegistry(store, List.of(first, second), List.of(tempDir));
        var calls = new AtomicInteger();
        CliRunner runner = new CliRunner(registry) {
            @Override
            public ExecutionResult executeConfigured(
                    AgentSpec spec, TaskPhase phase, String prompt, Path workingDir, boolean allowWrite,
                    ModelOptions options, Duration timeout, Duration stallTimeout,
                    Consumer<String> liveLineListener
            ) {
                if (calls.incrementAndGet() > 1) {
                    throw new AssertionError("second candidate must not run after interrupt");
                }
                Thread.currentThread().interrupt();
                return new ExecutionResult(
                        spec.id(),
                        spec.vendor(),
                        phase,
                        1,
                        "",
                        "rate limit exceeded, too many requests",
                        5L,
                        FailureKind.RATE_LIMITED,
                        FailureKind.RATE_LIMITED.defaultCooldownSeconds(),
                        List.of()
                );
            }
        };
        ByteArrayOutputStream uiOut = new ByteArrayOutputStream();
        FailoverExecutor failover = new FailoverExecutor(
                new StrengthRouter(registry),
                runner,
                store,
                new ConsoleUi(new PrintStream(uiOut, true, StandardCharsets.UTF_8), false, false, false)
        );

        ExecutionResult failed = failover.executeWithFailover(
                StrengthRouter.RoutingCriteria.simple(TaskPhase.CODE, "java rate interrupt"),
                "implement the change",
                tempDir,
                false,
                Duration.ofSeconds(30)
        );

        assertThat(Thread.interrupted()).isTrue();
        assertThat(failed.failureKind()).isEqualTo(FailureKind.RATE_LIMITED);
        assertThat(failed.agentId()).isEqualTo("first");
        assertThat(failed.failoverTrail()).containsExactly("first:rate_limited");
        assertThat(calls.get()).isEqualTo(1);

        String uiText = uiOut.toString(StandardCharsets.UTF_8);
        assertThat(uiText)
                .contains("执行已取消，停止后续自动切换")
                .doesNotContain("自动切换至", "[second]", "熔断冷却");

        long now = Instant.now().getEpochSecond();
        CooldownEntry cooled = store.activeFor("first", now).orElseThrow();
        assertThat(cooled.kind()).isEqualTo(FailureKind.RATE_LIMITED);
        assertThat(store.activeFor("second", now)).isEmpty();
    }

    @Test
    void interruptStopsFailoverWithoutCooldownsOrFurtherCandidates() throws Exception {
        Path firstBin = writeExecutable(tempDir.resolve("first-interrupt-cli"), """
                #!/bin/sh
                /bin/cat >/dev/null
                echo $$ > "$PWD/interrupt-first.pid"
                while :; do sleep 0.05; done
                """);
        Path secondBin = writeExecutable(tempDir.resolve("second-interrupt-cli"), """
                #!/bin/sh
                /bin/cat >/dev/null
                touch "$PWD/second-ran"
                echo 'second-ok'
                exit 0
                """);
        AgentSpec first = agent("first", "vendor-a", firstBin, Map.of(TaskPhase.CODE, 100), List.of("java"));
        AgentSpec second = agent("second", "vendor-b", secondBin, Map.of(TaskPhase.CODE, 40), List.of("docs"));
        CooldownStore store = new CooldownStore(tempDir.resolve("interrupt-cooldowns.json"));
        AgentRegistry registry = new AgentRegistry(store, List.of(first, second), List.of(tempDir));
        FailoverExecutor failover = new FailoverExecutor(
                new StrengthRouter(registry),
                new CliRunner(registry),
                store,
                new ConsoleUi(new PrintStream(OutputStream.nullOutputStream(), true, StandardCharsets.UTF_8),
                        false, false, false)
        );
        var result = new AtomicReference<ExecutionResult>();
        Thread thread = Thread.ofVirtual().start(() -> result.set(failover.executeWithFailover(
                StrengthRouter.RoutingCriteria.simple(TaskPhase.CODE, "java interrupt"),
                "implement the change",
                tempDir,
                false,
                Duration.ofSeconds(30)
        )));

        long pid = awaitPid(tempDir.resolve("interrupt-first.pid"));
        thread.interrupt();
        thread.join(Duration.ofSeconds(15));

        assertThat(thread.isAlive()).isFalse();
        ExecutionResult cancelled = result.get();
        assertThat(cancelled.failureKind()).isEqualTo(FailureKind.CANCELLED);
        assertThat(cancelled.agentId()).isEqualTo("first");
        assertThat(cancelled.exitCode()).isEqualTo(130);
        assertThat(cancelled.failoverTrail()).containsExactly("first:cancelled");
        assertThat(tempDir.resolve("second-ran")).doesNotExist();
        assertThat(store.listActive(Instant.now().getEpochSecond())).isEmpty();
        awaitProcessGone(pid);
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
        throw new AssertionError("primary candidate did not start");
    }

    private static void awaitProcessGone(long pid) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime() < deadline
                && ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false)) {
            Thread.sleep(20);
        }
        assertThat(ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false)).isFalse();
    }

    private StrengthRouter router(List<AgentSpec> specs) {
        CooldownStore store = new CooldownStore(tempDir.resolve("rank-cooldowns.json"));
        return new StrengthRouter(new AgentRegistry(store, specs, List.of(tempDir)));
    }

    private static int scoreOf(List<StrengthRouter.ScoredAgent> ranked, String id) {
        return ranked.stream()
                .filter(s -> s.spec().id().equals(id))
                .findFirst()
                .orElseThrow()
                .score();
    }

    private static AgentSpec agent(
            String id,
            String vendor,
            Path executable,
            Map<TaskPhase, Integer> strengths,
            List<String> specialties
    ) {
        return new AgentSpec(
                id,
                id,
                vendor,
                executable.toAbsolutePath().toString(),
                List.of(),
                List.of(),
                List.of("--version"),
                null,
                null,
                strengths,
                specialties,
                true
        );
    }

    private static Path writeExecutable(Path path, String script) throws Exception {
        String body = script.startsWith("#!") ? script : script.stripIndent();
        if (!body.endsWith("\n")) {
            body = body + "\n";
        }
        Files.writeString(path, body);
        Files.setPosixFilePermissions(path, EXECUTABLE);
        return path;
    }
}

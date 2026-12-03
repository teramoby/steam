package io.speedle.steam.agent;

import static org.assertj.core.api.Assertions.assertThat;

import io.speedle.steam.model.AgentSpec;
import io.speedle.steam.model.TaskPhase;
import io.speedle.steam.router.StrengthRouter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class WorkerFailureStoreTest {
    @TempDir
    Path tempDir;

    private final AtomicLong now = new AtomicLong(1_000_000L);

    private WorkerFailureStore store(Path file) {
        return new WorkerFailureStore(file, 5, 3, 600, now::get);
    }

    @Test
    void demotesAfterThresholdFailuresWithinWindowAndPersistsAcrossInstances() {
        Path file = tempDir.resolve("cfg/steam/worker-failures.json");
        WorkerFailureStore s = store(file);
        s.recordOutcome("kiro", false);
        s.recordOutcome("kiro", true);
        s.recordOutcome("kiro", false);
        assertThat(s.isDemoted("kiro")).isFalse();
        s.recordOutcome("kiro", false);

        assertThat(s.isDemoted("kiro")).isTrue();
        assertThat(Files.isRegularFile(file)).isTrue();
        // A new instance (another session) sees the same demotion.
        WorkerFailureStore other = store(file);
        WorkerFailureStore.Demotion d = other.activeDemotion("kiro").orElseThrow();
        assertThat(d.untilEpochSec()).isEqualTo(now.get() + 600);
        assertThat(d.failures()).isEqualTo(3);
        assertThat(d.remainingSeconds(now.get() + 100)).isEqualTo(500);
        assertThat(other.listActive()).extracting(WorkerFailureStore.Demotion::agentId).containsExactly("kiro");
        assertThat(other.isDemoted("codex")).isFalse();
    }

    @Test
    void failuresOutsideTheRollingWindowDoNotCount() {
        WorkerFailureStore s = store(tempDir.resolve("w.json"));
        s.recordOutcome("kiro", false);
        s.recordOutcome("kiro", false);
        for (int i = 0; i < 4; i++) {
            s.recordOutcome("kiro", true);
        }
        // Window of 5 now holds: ok ok ok ok -> older failures dropped; two more failures stay below 3.
        s.recordOutcome("kiro", false);
        s.recordOutcome("kiro", false);
        assertThat(s.isDemoted("kiro")).isFalse();
    }

    @Test
    void demotionExpiresAndStartsWithFreshWindow() {
        Path file = tempDir.resolve("w.json");
        WorkerFailureStore s = store(file);
        for (int i = 0; i < 3; i++) {
            s.recordOutcome("kiro", false);
        }
        assertThat(s.isDemoted("kiro")).isTrue();

        now.addAndGet(599);
        assertThat(s.isDemoted("kiro")).isTrue();
        now.addAndGet(1);
        assertThat(s.isDemoted("kiro")).isFalse();
        assertThat(store(file).listActive()).isEmpty();

        // One failure after recovery is not enough to demote again.
        s.recordOutcome("kiro", false);
        assertThat(s.isDemoted("kiro")).isFalse();
    }

    @Test
    void successfulRunEndsDemotionEarly() {
        WorkerFailureStore s = store(tempDir.resolve("w.json"));
        for (int i = 0; i < 3; i++) {
            s.recordOutcome("kiro", false);
        }
        assertThat(s.isDemoted("kiro")).isTrue();
        s.recordOutcome("kiro", true);
        assertThat(s.isDemoted("kiro")).isFalse();
    }

    @Test
    void clearRemovesStateAndPersistenceLeavesNoTempFiles() throws Exception {
        Path file = tempDir.resolve("w.json");
        WorkerFailureStore s = store(file);
        for (int i = 0; i < 3; i++) {
            s.recordOutcome("kiro", false);
        }
        s.clear("kiro");
        assertThat(s.isDemoted("kiro")).isFalse();
        s.recordOutcome("codex", false);
        s.clearAll();
        assertThat(store(file).listActive()).isEmpty();
        try (var files = Files.list(tempDir)) {
            assertThat(files.map(p -> p.getFileName().toString()))
                    .noneMatch(name -> name.contains(".tmp."));
        }
    }

    @Test
    void corruptFileIsTreatedAsEmptyAndRecoversOnNextWrite() throws Exception {
        Path file = tempDir.resolve("w.json");
        Files.writeString(file, "{not json");
        WorkerFailureStore s = store(file);
        assertThat(s.listActive()).isEmpty();
        s.recordOutcome("kiro", false);
        assertThat(Files.readString(file)).contains("kiro");
    }

    @Test
    void nullRecentOutcomesAreIgnoredWithoutLosingValidHistory() throws Exception {
        Path file = tempDir.resolve("w.json");
        Files.writeString(file, """
                {"kiro":{"recent":[false,null,false]},"codex":{"recent":[null]}}
                """);
        WorkerFailureStore s = store(file);
        s.recordOutcome("kiro", false);
        s.recordOutcome("codex", false);

        assertThat(s.isDemoted("kiro")).isTrue();
        assertThat(s.isDemoted("codex")).isFalse();
    }

    @Test
    void defaultsMatchDocumentedValues() {
        WorkerFailureStore s = new WorkerFailureStore(tempDir.resolve("d.json"), 5, 3, 600, null);
        assertThat(WorkerFailureStore.DEFAULT_WINDOW).isEqualTo(5);
        assertThat(WorkerFailureStore.DEFAULT_THRESHOLD).isEqualTo(3);
        assertThat(WorkerFailureStore.DEFAULT_DEMOTION_SECONDS).isEqualTo(600L);
        assertThat(s.window()).isEqualTo(5);
        assertThat(WorkerFailureStore.defaultStorePath().getFileName().toString()).isEqualTo("worker-failures.json");
    }

    @Test
    void strengthRouterDeprioritizesDemotedWorkersButKeepsThemAsLastResort() throws Exception {
        Path bin = tempDir.resolve("noop");
        Files.writeString(bin, "#!/bin/sh\nexit 0\n");
        Files.setPosixFilePermissions(bin, PosixFilePermissions.fromString("rwxr-xr-x"));
        AgentSpec strong = spec("strong", bin, 95);
        AgentSpec weak = spec("weak", bin, 60);
        CooldownStore cooldowns = new CooldownStore(tempDir.resolve("cd.json"));
        AgentRegistry registry = new AgentRegistry(cooldowns, List.of(strong, weak), List.of(tempDir));
        WorkerFailureStore failures = store(tempDir.resolve("w.json"));
        StrengthRouter router = new StrengthRouter(registry, failures);
        StrengthRouter.RoutingCriteria code = StrengthRouter.RoutingCriteria.simple(TaskPhase.CODE, "");

        assertThat(router.rankCandidates(code)).extracting(s -> s.spec().id()).containsExactly("strong", "weak");

        for (int i = 0; i < 3; i++) {
            failures.recordOutcome("strong", false);
        }
        List<StrengthRouter.ScoredAgent> ranked = router.rankCandidates(code);
        assertThat(ranked).extracting(s -> s.spec().id()).containsExactly("weak", "strong");
        assertThat(ranked.get(1).demoted()).isTrue();
        assertThat(ranked.get(1).reason()).contains("demoted");

        // Only worker left: still eligible.
        StrengthRouter.RoutingCriteria onlyStrong = new StrengthRouter.RoutingCriteria(
                TaskPhase.CODE, "", Set.of("strong"), null, null, null);
        assertThat(router.rankCandidates(onlyStrong)).extracting(s -> s.spec().id()).containsExactly("strong");

        // A pinned preference chain does not outrank a healthy worker.
        StrengthRouter.RoutingCriteria chained = new StrengthRouter.RoutingCriteria(
                TaskPhase.CODE, "", Set.of(), "strong", null, null, List.of("strong", "weak"));
        assertThat(router.rankCandidates(chained)).extracting(s -> s.spec().id()).containsExactly("weak", "strong");

        // Planning and review are not affected by CODE demotion.
        assertThat(router.rankCandidates(StrengthRouter.RoutingCriteria.simple(TaskPhase.PLAN, "")))
                .extracting(s -> s.spec().id()).startsWith("strong");

        // Recovery after the window expires restores the original order.
        now.addAndGet(601);
        assertThat(router.rankCandidates(code)).extracting(s -> s.spec().id()).containsExactly("strong", "weak");
    }

    @Test
    void concurrentInstancesSharingFileDoNotThrowOverlappingFileLockException() throws Exception {
        Path sub = Files.createDirectories(tempDir.resolve("sub"));
        Path canonical = tempDir.resolve("shared.json");
        Path dotDot = sub.resolve("../shared.json");
        int threads = 4;
        var pool = java.util.concurrent.Executors.newFixedThreadPool(threads);
        var start = new java.util.concurrent.CountDownLatch(1);
        try {
            List<java.util.concurrent.Future<?>> futures = new java.util.ArrayList<>();
            for (int t = 0; t < threads; t++) {
                final int idx = t;
                WorkerFailureStore instance = store(idx % 2 == 0 ? canonical : dotDot);
                futures.add(pool.submit(() -> {
                    start.await();
                    for (int i = 0; i < 15; i++) {
                        instance.recordOutcome("worker-" + idx, false);
                    }
                    return null;
                }));
            }
            start.countDown();
            for (var fut : futures) {
                fut.get();
            }
        } finally {
            pool.shutdownNow();
        }
        WorkerFailureStore reader = store(canonical);
        for (int t = 0; t < threads; t++) {
            assertThat(reader.isDemoted("worker-" + t)).isTrue();
        }
    }

    private static AgentSpec spec(String id, Path bin, int strength) {
        return new AgentSpec(id, id, "vendor-" + id, bin.toAbsolutePath().toString(), List.of(), List.of(),
                List.of("--version"), null, null,
                Map.of(TaskPhase.CODE, strength, TaskPhase.PLAN, strength), List.of(), true);
    }
}

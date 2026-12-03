package io.speedle.steam.orchestrator;

import static org.assertj.core.api.Assertions.assertThat;

import io.speedle.steam.model.TaskNode;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class WaveSchedulingLimitsTest {

    @Test
    void neverExceedsGlobalMaxParallel() {
        List<TaskNode> ready = tasks(6);
        List<OrchestratorEngine.WaveSlot> slots =
                OrchestratorEngine.selectWaveBatch(ready, 3, Map.of(), (t, i) -> "kiro");
        assertThat(slots).hasSize(3);
    }

    @Test
    void neverExceedsPerWorkerLimitAndDefersRemainingTasks() {
        List<TaskNode> ready = tasks(5);
        Map<String, Integer> limits = Map.of("kiro", 1, "cursor", 2);
        // Round-robin kiro, cursor, kiro, cursor, codex.
        List<String> assignment = List.of("kiro", "cursor", "kiro", "cursor", "codex");
        Map<String, String> byTask = new HashMap<>();
        for (int i = 0; i < ready.size(); i++) {
            byTask.put(ready.get(i).id(), assignment.get(i));
        }

        List<OrchestratorEngine.WaveSlot> slots = OrchestratorEngine.selectWaveBatch(
                ready, 4, limits, (t, i) -> byTask.get(t.id()));

        assertThat(slots).extracting(s -> s.node().id()).containsExactly("t0", "t1", "t3", "t4");
        assertThat(count(slots, "kiro")).isEqualTo(1);
        assertThat(count(slots, "cursor")).isEqualTo(2);
        assertThat(slots.size()).isLessThanOrEqualTo(4);
    }

    @Test
    void globalCapStillAppliesWhenWorkerLimitsAreLarger() {
        List<OrchestratorEngine.WaveSlot> slots = OrchestratorEngine.selectWaveBatch(
                tasks(5), 2, Map.of("kiro", 10), (t, i) -> "kiro");
        assertThat(slots).hasSize(2);
    }

    @Test
    void singleCappedWorkerSerializesTasksAcrossWaves() {
        List<TaskNode> remaining = new ArrayList<>(tasks(3));
        int waves = 0;
        while (!remaining.isEmpty()) {
            List<OrchestratorEngine.WaveSlot> slots = OrchestratorEngine.selectWaveBatch(
                    remaining, 3, Map.of("kiro", 1), (t, i) -> "kiro");
            assertThat(slots).hasSize(1);
            remaining.remove(slots.getFirst().node());
            waves++;
        }
        assertThat(waves).isEqualTo(3);
    }

    @Test
    void conflictingTargetFilesAndUnassignedWorkersKeepExistingBehavior() {
        TaskNode a = new TaskNode("a", "a", "", "", List.of(), List.of("A.java"), null);
        TaskNode b = new TaskNode("b", "b", "", "", List.of(), List.of("A.java"), null);
        TaskNode c = new TaskNode("c", "c", "", "", List.of(), List.of("C.java"), null);
        TaskNode noFiles = new TaskNode("d", "d", "", "", List.of(), List.of(), null);

        List<OrchestratorEngine.WaveSlot> slots = OrchestratorEngine.selectWaveBatch(
                List.of(a, b, c, noFiles), 4, Map.of("kiro", 1), (t, i) -> null);

        assertThat(slots).extracting(s -> s.node().id()).containsExactly("a", "c");
    }

    @Test
    void limitLookupIsCaseInsensitiveOnAssignedWorker() {
        List<OrchestratorEngine.WaveSlot> slots = OrchestratorEngine.selectWaveBatch(
                tasks(3), 3, Map.of("kiro", 1), (t, i) -> "Kiro");
        assertThat(slots).hasSize(1);
    }

    @Test
    void optionsKeepBackwardCompatibleConstructorsAndCarryLimits() {
        assertThat(OrchestratorEngine.OrchestrationOptions.defaults().workerLimits()).isEmpty();
        OrchestratorEngine.OrchestrationOptions opts = new OrchestratorEngine.OrchestrationOptions(
                java.util.Set.of(), null, true, true, false, 3, 2, 2, true, java.time.Duration.ofSeconds(5),
                null, java.util.Set.of(), List.of(), Map.of(), Map.of(), Map.of("kiro", 1));
        assertThat(opts.workerLimits()).containsEntry("kiro", 1);
    }

    @Test
    void nonPositiveWorkerLimitIsUnlimitedForOptionsAndDirectWaveSelection() {
        Map<String, Integer> limits = Map.of("kiro", 0, "codex", -1, "cursor", 2);
        OrchestratorEngine.OrchestrationOptions opts = new OrchestratorEngine.OrchestrationOptions(
                java.util.Set.of(), null, true, true, false, 3, 2, 2, true, java.time.Duration.ofSeconds(5),
                null, java.util.Set.of(), List.of(), Map.of(), Map.of(), limits);
        assertThat(opts.workerLimits()).containsExactly(Map.entry("cursor", 2));

        List<TaskNode> ready = tasks(3);
        for (Map<String, Integer> waveLimits : List.of(limits, opts.workerLimits())) {
            assertThat(OrchestratorEngine.selectWaveBatch(ready, 3, waveLimits, (task, slot) -> "kiro"))
                    .extracting(OrchestratorEngine.WaveSlot::node).containsExactlyElementsOf(ready);
        }
    }

    private static long count(List<OrchestratorEngine.WaveSlot> slots, String worker) {
        return slots.stream().filter(s -> worker.equals(s.worker())).count();
    }

    private static List<TaskNode> tasks(int n) {
        List<TaskNode> out = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            out.add(new TaskNode("t" + i, "t" + i, "", "", List.of(), List.of("F" + i + ".java"), null));
        }
        return out;
    }
}

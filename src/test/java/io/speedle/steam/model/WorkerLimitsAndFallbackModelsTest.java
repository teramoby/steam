package io.speedle.steam.model;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.speedle.steam.agent.AgentRegistry;
import io.speedle.steam.agent.TeamConfigStore;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class WorkerLimitsAndFallbackModelsTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    @TempDir
    Path tempDir;

    @Test
    void workerLimitsDefaultToEmptyAndNormalizeKeys() {
        assertThat(new TeamConfig("claude", List.of(), List.of(), 3).workerLimits()).isEmpty();
        assertThat(new TeamConfig("claude", List.of(), List.of(), 3, null, null, null).workerLimits()).isEmpty();
        assertThat(TeamConfig.autoDefaults().workerLimits()).isEmpty();

        TeamConfig cfg = new TeamConfig(null, List.of(), List.of(), 3, Map.of(), Map.of(),
                Map.of(" Kiro ", 1));
        assertThat(cfg.workerLimits()).containsExactly(Map.entry("kiro", 1));
    }

    @Test
    void workerLimitsRejectNonPositiveBlankAndDuplicateEntries() {
        assertThatThrownBy(() -> limits(Map.of("kiro", 0))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> limits(Map.of("kiro", -2))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> limits(Map.of("auto", 1))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> limits(Map.of(" ", 1))).isInstanceOf(IllegalArgumentException.class);
        Map<String, Integer> dup = new LinkedHashMap<>();
        dup.put("kiro", 1);
        dup.put("KIRO", 2);
        assertThatThrownBy(() -> limits(dup)).hasMessageContaining("Duplicate");
        Map<String, Integer> nullValue = new LinkedHashMap<>();
        nullValue.put("kiro", null);
        assertThatThrownBy(() -> limits(nullValue)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void oldTeamJsonWithoutLimitsStillLoadsAndLimitsRoundTrip() throws Exception {
        TeamConfig old = JSON.readValue("{\"coordinator\":\"claude\",\"workers\":[\"kiro\"]}", TeamConfig.class);
        assertThat(old.workerLimits()).isEmpty();
        assertThat(JSON.writeValueAsString(old)).doesNotContain("workerLimits");

        TeamConfig limited = JSON.readValue(
                "{\"workers\":[\"kiro\"],\"workerLimits\":{\"Kiro\":1,\"cursor\":2}}", TeamConfig.class);
        assertThat(limited.workerLimits()).containsEntry("kiro", 1).containsEntry("cursor", 2);
        assertThatThrownBy(() -> JSON.readValue("{\"workerLimits\":{\"kiro\":0}}", TeamConfig.class))
                .hasRootCauseInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void storePersistsCanonicalizesAndLayersWorkerLimits() throws Exception {
        Path workspace = Files.createDirectories(tempDir.resolve("ws"));
        TeamConfigStore store = new TeamConfigStore(tempDir.resolve("cfg"));
        store.saveGlobal(new TeamConfig(null, List.of(), List.of(), 3, Map.of(), Map.of(),
                Map.of("kiro-cli", 2, "codex", 3)));
        assertThat(store.loadGlobal().orElseThrow().workerLimits())
                .containsEntry("kiro", 2).containsEntry("codex", 3);

        store.saveProject(workspace, new TeamConfig(null, List.of(), List.of(), 3, Map.of(), Map.of(),
                Map.of("kiro", 1)));
        TeamConfig effective = store.loadEffective(workspace, null, null, null);
        assertThat(effective.workerLimits()).containsEntry("kiro", 1).containsEntry("codex", 3);

        TeamConfig seeded = store.loadProjectEditBase(Files.createDirectories(tempDir.resolve("other")));
        assertThat(seeded.workerLimits()).containsEntry("kiro", 2);
    }

    @Test
    void storeRejectsUnknownAgentInWorkerLimits() {
        TeamConfigStore store = new TeamConfigStore(tempDir.resolve("cfg2"));
        assertThatThrownBy(() -> store.saveGlobal(new TeamConfig(null, List.of(), List.of(), 3, Map.of(), Map.of(),
                Map.of("no-such-agent", 1))))
                .hasMessageContaining("unknown agent id");
        assertThat(TeamConfigStore.canonicalizeLimits(new AgentRegistry(null, null), Map.of("cursor-agent", 2), "x"))
                .containsExactly(Map.entry("cursor", 2));
    }

    @Test
    void modelOptionsFallbackModelsAreOptionalSanitizedAndMerged() throws Exception {
        assertThat(new ModelOptions("m", "high").fallbackModels()).isEmpty();
        assertThat(new ModelOptions("m", null, null).fallbackModels()).isEmpty();
        assertThat(new ModelOptions(null, null, List.of("a")).isEmpty()).isFalse();
        assertThat(new ModelOptions(null, null, List.of(" a ", "b", "a")).fallbackModels()).containsExactly("a", "b");
        assertThatThrownBy(() -> new ModelOptions("m", null, List.of(" "))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ModelOptions("m", null, List.of("a\nb"))).isInstanceOf(IllegalArgumentException.class);

        ModelOptions merged = new ModelOptions("m1", "low", List.of("x")).merge(new ModelOptions("m2", null));
        assertThat(merged.model()).isEqualTo("m2");
        assertThat(merged.fallbackModels()).containsExactly("x");
        assertThat(merged.merge(new ModelOptions(null, null, List.of("y"))).fallbackModels()).containsExactly("y");

        ModelOptions parsed = JSON.readValue("{\"model\":\"m1\",\"fallbackModels\":[\"m2\",\"m3\"]}", ModelOptions.class);
        assertThat(parsed.fallbackModels()).containsExactly("m2", "m3");
        assertThat(JSON.writeValueAsString(new ModelOptions("m", null))).doesNotContain("fallbackModels");
        assertThat(JSON.readValue("{\"model\":\"m1\"}", ModelOptions.class).fallbackModels()).isEmpty();
    }

    private static TeamConfig limits(Map<String, Integer> limits) {
        return new TeamConfig(null, List.of(), List.of(), 3, Map.of(), Map.of(), limits);
    }
}

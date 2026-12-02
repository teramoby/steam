package io.speedle.steam.agent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.speedle.steam.model.ModelOptions;
import io.speedle.steam.model.TeamConfig;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class TeamModelOptionsStoreTest {

    @TempDir
    Path tempDir;

    @Test
    void roundtripPersistsCanonicalRoleOptionsWithoutAutoCoordinatorProperty() throws Exception {
        Path configHome = tempDir.resolve("config");
        Path workspace = tempDir.resolve("workspace");
        Files.createDirectories(workspace);

        TeamConfigStore store = new TeamConfigStore(configHome);
        TeamConfig toSave = new TeamConfig(
                null,
                List.of("codex"),
                List.of("kiro", "cursor"),
                4,
                Map.of("claude-code", new ModelOptions("claude-opus-4-6", "high")),
                Map.of(
                        "kiro-cli", new ModelOptions("claude-sonnet-4", null),
                        "cursor-agent", new ModelOptions("sonnet-4", null)
                )
        );

        store.saveProject(workspace, toSave);
        String rawJson = Files.readString(store.projectFile(workspace));
        assertThat(rawJson).doesNotContain("autoCoordinator");
        assertThat(rawJson).contains("\"coordinatorOptions\"");
        assertThat(rawJson).contains("\"workerOptions\"");
        assertThat(rawJson).contains("\"kiro\"");
        assertThat(rawJson).contains("\"cursor\"");

        TeamConfig loaded = store.loadEffective(workspace, null, null, null);
        assertThat(loaded.isAutoCoordinator()).isTrue();
        assertThat(loaded.backupCoordinators()).containsExactly("codex");
        assertThat(loaded.workers()).containsExactly("kiro", "cursor");
        assertThat(loaded.maxParallelWorkers()).isEqualTo(4);
        assertThat(loaded.coordinatorOptions())
                .containsEntry("claude", new ModelOptions("claude-opus-4-6", "high"));
        assertThat(loaded.workerOptions())
                .containsEntry("kiro", new ModelOptions("claude-sonnet-4", null))
                .containsEntry("cursor", new ModelOptions("sonnet-4", null));
    }

    @Test
    void legacyConfigDeserializesWithEmptyRoleOptions() throws Exception {
        Path configHome = tempDir.resolve("config");
        Path workspace = tempDir.resolve("workspace");
        TeamConfigStore store = new TeamConfigStore(configHome);
        Path projectFile = store.projectFile(workspace);
        Files.createDirectories(projectFile.getParent());
        Files.writeString(projectFile, """
                {
                  "coordinator": "claude",
                  "backupCoordinators": ["codex"],
                  "workers": ["kiro"],
                  "maxParallelWorkers": 2
                }
                """);

        TeamConfig loaded = store.loadEffective(workspace, null, null, null);
        assertThat(loaded.coordinator()).isEqualTo("claude");
        assertThat(loaded.backupCoordinators()).containsExactly("codex");
        assertThat(loaded.workers()).containsExactly("kiro");
        assertThat(loaded.maxParallelWorkers()).isEqualTo(2);
        assertThat(loaded.coordinatorOptions()).isEmpty();
        assertThat(loaded.workerOptions()).isEmpty();
    }

    @Test
    void roleOptionsMergeFieldByFieldAcrossGlobalProjectAndCliWhilePreservingFileReplacement() throws Exception {
        Path configHome = tempDir.resolve("config");
        Path workspace = tempDir.resolve("workspace");
        Files.createDirectories(workspace);

        TeamConfigStore store = new TeamConfigStore(configHome);
        AgentRegistry registry = new AgentRegistry(null, workspace);

        store.saveGlobal(new TeamConfig(
                "claude",
                List.of("codex"),
                List.of("kiro", "codex"),
                5,
                Map.of("claude", new ModelOptions("claude-opus-4-6", "medium")),
                Map.of(
                        "kiro-cli", new ModelOptions("claude-sonnet-4", null),
                        "codex", new ModelOptions("gpt-5.4", "low")
                )
        ));

        store.saveProject(workspace, new TeamConfig(
                "codex",
                List.of(),
                List.of("kiro"),
                2,
                Map.of("claude-code", new ModelOptions(null, "high")),
                Map.of("kiro", new ModelOptions("claude-sonnet-4.5", null))
        ));

        TeamConfig effective = store.loadEffective(
                workspace,
                null,
                null,
                null,
                Map.of("claude", new ModelOptions("claude-sonnet-4-6", null)),
                Map.of("codex", new ModelOptions(null, "high")),
                registry
        );

        // Pre-existing fields: project replaces global entirely.
        assertThat(effective.coordinator()).isEqualTo("codex");
        assertThat(effective.backupCoordinators()).isEmpty();
        assertThat(effective.workers()).containsExactly("kiro");
        assertThat(effective.maxParallelWorkers()).isEqualTo(2);

        // Role options: global < project < CLI per canonical agent, per field.
        assertThat(effective.coordinatorOptions())
                .containsEntry("claude", new ModelOptions("claude-sonnet-4-6", "high"));
        assertThat(effective.workerOptions())
                .containsEntry("kiro", new ModelOptions("claude-sonnet-4.5", null))
                .containsEntry("codex", new ModelOptions("gpt-5.4", "high"));
    }

    @Test
    void rejectsAliasConflictWithinSingleLayerAndUnknownOrAutoAgents() {
        Path workspace = tempDir.resolve("workspace");
        AgentRegistry registry = new AgentRegistry(null, workspace);

        Map<String, ModelOptions> conflict = new LinkedHashMap<>();
        conflict.put("kiro", new ModelOptions("claude-sonnet-4", null));
        conflict.put("kiro-cli", new ModelOptions("claude-sonnet-4.5", null));

        assertThatThrownBy(() -> TeamConfigStore.mergeOptions(registry, conflict, Map.of()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("kiro");

        assertThatThrownBy(() -> TeamConfigStore.mergeOptions(
                registry, Map.of("unknown-agent", new ModelOptions("m1", null)), Map.of()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("unknown-agent");

        assertThatThrownBy(() -> TeamConfigStore.mergeOptions(
                registry, Map.of("auto", new ModelOptions("m1", null)), Map.of()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("auto");
    }

    @Test
    void rejectsBlankOrControlCharactersInModelOptions() {
        assertThatThrownBy(() -> new ModelOptions("   ", null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("blank");
        assertThatThrownBy(() -> new ModelOptions(null, "\t"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("control");
        assertThatThrownBy(() -> new ModelOptions("model\nname", null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("control");
    }

    @Test
    void rejectsMalformedConfigFileWithFilePathContext() throws Exception {
        Path configHome = tempDir.resolve("config");
        Path workspace = tempDir.resolve("workspace");
        TeamConfigStore store = new TeamConfigStore(configHome);
        Path projectFile = store.projectFile(workspace);
        Files.createDirectories(projectFile.getParent());
        Files.writeString(projectFile, "{ not valid json");

        assertThatThrownBy(() -> store.loadEffective(workspace, null, null, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining(projectFile.toString());
    }

    @Test
    void effortOnlyProjectAndCliOverrideInheritsGlobalModelAndPersistsOnlyLocalDelta() throws Exception {
        Path configHome = tempDir.resolve("config");
        Path workspace = tempDir.resolve("workspace");
        Files.createDirectories(workspace);

        TeamConfigStore store = new TeamConfigStore(configHome);
        AgentRegistry registry = new AgentRegistry(null, workspace);

        store.saveGlobal(new TeamConfig(
                null,
                List.of(),
                List.of("dsh"),
                3,
                Map.of(),
                Map.of("dsh", new ModelOptions("deepseek-official/deepseek-flash", null))
        ));

        store.saveProject(workspace, new TeamConfig(
                null,
                List.of(),
                List.of("dsh"),
                3,
                Map.of(),
                Map.of("dsh", new ModelOptions(null, "high"))
        ));

        String persistedProject = Files.readString(store.projectFile(workspace));
        assertThat(persistedProject).contains("\"effort\" : \"high\"");
        assertThat(persistedProject).doesNotContain("deepseek-official/deepseek-flash");

        TeamConfig effective = store.loadEffective(
                workspace,
                null,
                null,
                null,
                Map.of(),
                Map.of("dsh", new ModelOptions(null, "low")),
                registry
        );
        assertThat(effective.workerOptions())
                .containsEntry("dsh", new ModelOptions("deepseek-official/deepseek-flash", "low"));
    }

    @Test
    void projectSaveFailsBeforeWritingWhenEffortHasNoEffectiveModel() throws Exception {
        Path configHome = tempDir.resolve("config");
        Path workspace = tempDir.resolve("workspace");
        Files.createDirectories(workspace);

        TeamConfigStore store = new TeamConfigStore(configHome);
        TeamConfig invalid = new TeamConfig(
                null,
                List.of(),
                List.of("dsh"),
                3,
                Map.of(),
                Map.of("dsh", new ModelOptions(null, "high"))
        );

        assertThatThrownBy(() -> store.saveProject(workspace, invalid))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("dsh");
        assertThat(store.projectFile(workspace)).doesNotExist();
    }

    @Test
    void rejectsNestedModelOptionsTypoAndLiteralNullTopLevel() throws Exception {
        Path configHome = tempDir.resolve("config");
        Path workspace = tempDir.resolve("workspace");
        TeamConfigStore store = new TeamConfigStore(configHome);
        Path projectFile = store.projectFile(workspace);
        Files.createDirectories(projectFile.getParent());

        Files.writeString(projectFile, """
                {
                  "workerOptions": {
                    "claude": {
                      "reasonigEffort": "high"
                    }
                  }
                }
                """);
        assertThatThrownBy(() -> store.loadEffective(workspace, null, null, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("reasonigEffort");

        Files.writeString(projectFile, "null");
        assertThatThrownBy(() -> store.loadEffective(workspace, null, null, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining(projectFile.toString());
    }
}

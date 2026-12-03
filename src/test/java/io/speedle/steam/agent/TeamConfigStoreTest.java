package io.speedle.steam.agent;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class TeamConfigStoreTest {
    @TempDir
    Path tempDir;

    @Test
    void repositoryCannotSelectCloudProfilesOrMakeThemEligibleThroughAutoRouting() throws IOException {
        Path workspace = writeConfigs("""
                {"workers":["claude-bedrock"],"coordinator":"claude-code",
                 "backupCoordinators":["gemini-vertex","codex"]}
                """);
        TeamConfigStore store = new TeamConfigStore(configHome(), Map.of());

        var effective = store.loadForRouting(workspace, null, null, null, null, null, null, Set.of());

        assertThat(effective.config().workers()).isEmpty();
        assertThat(effective.config().coordinator()).isNull();
        assertThat(effective.config().backupCoordinators()).containsExactly("codex");
        assertThat(effective.registry().findSpec("claude-bedrock")).isPresent();
        assertThat(effective.registry().findSpec("claude-code")).isPresent();
        assertThat(effective.registry().findSpec("gemini-vertex")).isPresent();
        assertThat(effective.registry().requiresExplicitSelection("claude-bedrock")).isTrue();
        assertThat(effective.registry().requiresExplicitSelection("claude")).isTrue();
        assertThat(effective.registry().requiresExplicitSelection("gemini-vertex")).isTrue();
        assertThat(effective.registry().requiresExplicitSelection("codex")).isFalse();
    }

    @Test
    void userTeamAndExplicitCliSelectionsCanChooseCloudProfiles() throws IOException {
        Path workspace = writeConfigs("""
                {"workers":["claude-bedrock"],"coordinator":"claude","backupCoordinators":["gemini-vertex"]}
                """);
        TeamConfigStore store = new TeamConfigStore(configHome(), Map.of());

        var explicit = store.loadForRouting(workspace, "CLAUDE-CODE", List.of("CLAUDE-BEDROCK"),
                null, null, null, null, Set.of());
        assertThat(explicit.config().workers()).containsExactly("claude-bedrock");
        assertThat(explicit.registry().requiresExplicitSelection("claude-bedrock")).isFalse();
        assertThat(explicit.registry().requiresExplicitSelection("claude")).isFalse();

        var preferred = store.loadForRouting(workspace, null, null, null,
                null, null, null, Set.of(" CLAUDE-BEDROCK "));
        assertThat(preferred.config().workers()).containsExactly("claude-bedrock");
        assertThat(preferred.registry().requiresExplicitSelection("claude-bedrock")).isFalse();

        Files.writeString(store.globalFile(), """
                {"workers":["claude-bedrock"],"coordinator":"claude-code","backupCoordinators":["gemini-vertex"]}
                """);
        var userSelected = store.loadForRouting(workspace, null, null, null, null, null, null, Set.of());
        assertThat(userSelected.config().workers()).containsExactly("claude-bedrock");
        assertThat(userSelected.config().coordinator()).isEqualTo("claude");
        assertThat(userSelected.config().backupCoordinators()).containsExactly("gemini-vertex");
        assertThat(userSelected.registry().requiresExplicitSelection("claude-bedrock")).isFalse();
    }

    @Test
    void scrubOffAndCustomPassEnvRequireTrustedSelection() throws IOException {
        Path workspace = writeConfigs("""
                {"coordinator":"claude-unscrubbed","workers":["claude-unscrubbed","claude-aws","codex"],
                 "backupCoordinators":["claude-aws"]}
                """);
        TeamConfigStore store = new TeamConfigStore(configHome(), Map.of());

        var project = store.loadForRouting(workspace, null, null, null, null, null, null, Set.of());
        assertThat(project.config().coordinator()).isNull();
        assertThat(project.config().workers()).containsExactly("codex");
        assertThat(project.config().backupCoordinators()).isEmpty();
        assertThat(project.registry().requiresExplicitSelection("claude-unscrubbed")).isTrue();
        assertThat(project.registry().requiresExplicitSelection("claude-aws")).isTrue();

        var cli = store.loadForRouting(workspace, "claude-unscrubbed", List.of("claude-aws"),
                null, null, null, null, Set.of());
        assertThat(cli.config().coordinator()).isEqualTo("claude-unscrubbed");
        assertThat(cli.config().workers()).containsExactly("claude-aws");
        assertThat(cli.registry().requiresExplicitSelection("claude-unscrubbed")).isFalse();
        assertThat(cli.registry().requiresExplicitSelection("claude-aws")).isFalse();

        Files.writeString(store.globalFile(), """
                {"coordinator":"claude-unscrubbed","workers":["claude-aws"]}
                """);
        var user = store.loadForRouting(workspace, null, null, null, null, null, null, Set.of());
        assertThat(user.config().coordinator()).isEqualTo("claude-unscrubbed");
        assertThat(user.config().workers()).containsExactly("claude-unscrubbed", "claude-aws", "codex");
        assertThat(user.config().backupCoordinators()).containsExactly("claude-aws");
        assertThat(user.registry().requiresExplicitSelection("claude-unscrubbed")).isFalse();
        assertThat(user.registry().requiresExplicitSelection("claude-aws")).isFalse();
    }

    @Test
    void repositorySelectionKeepsProfilesAlreadyEnabledByTheParent() throws IOException {
        Path workspace = writeConfigs("""
                {"workers":["claude-bedrock","gemini-vertex","codex"],"coordinator":"claude"}
                """);
        TeamConfigStore store = new TeamConfigStore(configHome(), Map.of(
                "CLAUDE_CODE_USE_BEDROCK", " yes ", "GOOGLE_GENAI_USE_VERTEXAI", "false"));

        var effective = store.loadEffective(workspace, null, null, null);

        assertThat(effective.workers()).containsExactly("claude-bedrock", "codex");
        assertThat(effective.coordinator()).isNull();
    }

    private Path writeConfigs(String projectTeam) throws IOException {
        Path workspace = tempDir.resolve("workspace");
        Files.createDirectories(workspace.resolve(".steam"));
        Files.writeString(workspace.resolve(".steam/team.json"), projectTeam);
        Path config = Files.createDirectories(configHome().resolve("steam"));
        Files.writeString(config.resolve("agents.json"), """
                [{"id":"claude-bedrock","executable":"claude","env":{"claude_code_use_bedrock":"1"}},
                 {"id":"claude","env":{"CLAUDE_CODE_USE_VERTEX":"true"}},
                 {"id":"gemini-vertex","executable":"gemini","env":{"GOOGLE_GENAI_USE_VERTEXAI":"1"}},
                 {"id":"claude-unscrubbed","executable":"claude","envScrub":"OFF"},
                 {"id":"claude-aws","executable":"claude","passEnv":["AWS_*"]}]
                """);
        return workspace;
    }

    private Path configHome() {
        return tempDir.resolve("config");
    }
}

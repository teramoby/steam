package io.speedle.steam.agent;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class WorkerLimitLookupTest {
    @TempDir
    Path tempDir;

    @Test
    void resolvesAliasesToTheCanonicalLimitKey() {
        AgentRegistry registry = new AgentRegistry(null, tempDir, tempDir.resolve("config"));
        Map<String, Integer> limits = Map.of("claude", 2);

        assertThat(TeamConfigStore.workerLimitFor(registry, limits, "CLAUDE-CODE")).isEqualTo(2);
        assertThat(TeamConfigStore.workerLimitFor(registry, limits, "claude")).isEqualTo(2);
        assertThat(TeamConfigStore.workerLimitFor(registry, limits, "codex")).isNull();
    }

    @Test
    void matchesMixedCaseIdsAgainstLowerCasedKeys() {
        Map<String, Integer> limits = Map.of("my-profile", 3);

        assertThat(TeamConfigStore.workerLimitFor(null, limits, "My-Profile")).isEqualTo(3);
        assertThat(TeamConfigStore.workerLimitFor(null, Map.of(), "My-Profile")).isNull();
        assertThat(TeamConfigStore.workerLimitFor(null, limits, " ")).isNull();
    }
}

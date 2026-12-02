package io.speedle.steam.agent;

import static org.assertj.core.api.Assertions.assertThat;

import io.speedle.steam.model.CooldownEntry;
import io.speedle.steam.model.FailureKind;
import java.nio.file.Path;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class CooldownStoreTest {

    @TempDir
    Path tempDir;

    @Test
    void persistsFiltersExpiredAndSupportsSelectiveClear() {
        Path file = tempDir.resolve("cooldowns.json");
        CooldownStore store = new CooldownStore(file);

        CooldownEntry recorded = store.record("agy", FailureKind.QUOTA_EXHAUSTED, 600, "429 quota");
        long now = Instant.now().getEpochSecond();

        assertThat(store.activeFor("agy", now)).isPresent();
        assertThat(store.activeFor("agy", recorded.untilEpochSec() + 1)).isEmpty();

        store.record("codex", FailureKind.RATE_LIMITED, 120, "429 burst");
        assertThat(store.listActive(now)).hasSize(2);

        store.clear("agy");
        assertThat(store.activeFor("agy", now)).isEmpty();
        assertThat(store.activeFor("codex", now)).isPresent();

        store.clearAll();
        assertThat(store.listActive(now)).isEmpty();
    }

    @Test
    void ignoresLegacyPersistedModelUnavailableWhilePreservingRateLimited() {
        Path file = tempDir.resolve("cooldowns.json");
        CooldownStore writer = new CooldownStore(file);
        writer.record("codex", FailureKind.RATE_LIMITED, 120, "429 burst");
        writer.record("claude", FailureKind.MODEL_UNAVAILABLE, 600, "legacy model rejected");

        CooldownStore reloaded = new CooldownStore(file);
        long now = Instant.now().getEpochSecond();
        assertThat(reloaded.activeFor("claude", now)).isEmpty();
        assertThat(reloaded.activeFor("codex", now)).isPresent();
        assertThat(reloaded.listActive(now)).extracting(CooldownEntry::agentId).containsExactly("codex");
    }
}

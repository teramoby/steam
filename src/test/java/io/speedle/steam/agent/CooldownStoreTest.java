package io.speedle.steam.agent;

import static org.assertj.core.api.Assertions.assertThat;

import io.speedle.steam.model.CooldownEntry;
import io.speedle.steam.model.FailureKind;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class CooldownStoreTest {

    @TempDir
    Path tempDir;

    @Test
    void recordsCooldownOnceAndReportsWhenAdvisoryLockIsUnavailable() throws Exception {
        Path file = tempDir.resolve("cooldowns.json");
        // A directory at the lock path makes the advisory lock impossible to open.
        Files.createDirectories(tempDir.resolve("cooldowns.json.lock"));
        List<String> warnings = new ArrayList<>();
        CooldownStore store = new CooldownStore(file, warnings::add);

        AtomicInteger runs = new AtomicInteger();
        store.locked(runs::incrementAndGet);
        assertThat(runs).hasValue(1);

        store.record("codex", FailureKind.RATE_LIMITED, 120, "429 burst");
        long now = Instant.now().getEpochSecond();
        assertThat(new CooldownStore(file).activeFor("codex", now)).isPresent();
        assertThat(warnings).hasSize(1);
        assertThat(warnings.get(0)).contains("cooldowns.json.lock").contains("unavailable");
    }

    @Test
    void runsLockedActionExactlyOnceWithLock() {
        CooldownStore store = new CooldownStore(tempDir.resolve("cooldowns.json"), message -> {
            throw new AssertionError("unexpected warning: " + message);
        });
        AtomicInteger runs = new AtomicInteger();
        store.locked(runs::incrementAndGet);
        assertThat(runs).hasValue(1);
    }

    @Test
    void runsLockedActionWithPriorInterruptClearedAndRestoresIt() {
        CooldownStore store = new CooldownStore(tempDir.resolve("cooldowns.json"), message -> {
            throw new AssertionError("unexpected warning: " + message);
        });
        List<Boolean> interruptedDuringAction = new ArrayList<>();
        Thread.currentThread().interrupt();
        try {
            store.locked(() -> interruptedDuringAction.add(Thread.currentThread().isInterrupted()));
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
        } finally {
            Thread.interrupted();
        }
        assertThat(interruptedDuringAction).containsExactly(false);
    }

    @Test
    void recordsCooldownWhenCallerIsAlreadyInterrupted() {
        Path file = tempDir.resolve("cooldowns.json");
        List<String> warnings = new ArrayList<>();
        CooldownStore store = new CooldownStore(file, warnings::add);
        Thread.currentThread().interrupt();
        try {
            store.record("claude", FailureKind.QUOTA_EXHAUSTED, 600, "quota");
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
        } finally {
            Thread.interrupted();
        }
        long now = Instant.now().getEpochSecond();
        assertThat(new CooldownStore(file).activeFor("claude", now)).isPresent();
        assertThat(warnings).isEmpty();
    }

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

package io.speedle.steam.agent;

import static org.assertj.core.api.Assertions.assertThat;

import io.speedle.steam.model.CooldownEntry;
import io.speedle.steam.model.FailureKind;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class CooldownStoreModelLevelTest {
    @TempDir
    Path tempDir;

    @Test
    void modelCooldownIsScopedToAgentAndModelAndPersists() {
        Path file = tempDir.resolve("cooldowns.json");
        CooldownStore store = new CooldownStore(file);
        long now = Instant.now().getEpochSecond();

        CooldownEntry entry = store.recordModel("a", "m1", FailureKind.QUOTA_EXHAUSTED, 900, "quota");

        assertThat(CooldownStore.cooldownKey("a", "m1")).isEqualTo("a::m1");
        assertThat(entry.model()).isEqualTo("m1");
        assertThat(entry.untilEpochSec() - entry.triggeredAtEpochSec()).isEqualTo(900);
        assertThat(store.isModelCoolingDown("a", "m1", now)).isTrue();
        assertThat(store.isModelCoolingDown("a", "m2", now)).isFalse();
        assertThat(store.isModelCoolingDown("b", "m1", now)).isFalse();
        assertThat(store.activeFor("a", now)).isEmpty();
        assertThat(new CooldownStore(file).isModelCoolingDown("a", "m1", now)).isTrue();
        assertThat(store.listActive(now)).hasSize(1);
        assertThat(store.activeModelCooldown("a", "m1", now + 901)).isEmpty();
    }

    @Test
    void concurrentInstancesPreserveAllModelCooldowns() throws Exception {
        Path file = tempDir.resolve("cooldowns.json");
        Path alias = Files.createDirectories(tempDir.resolve("sub")).resolve("../cooldowns.json");
        int workers = 6;
        int models = 10;
        var start = new CountDownLatch(1);
        var pool = Executors.newFixedThreadPool(workers);
        try {
            List<Future<?>> writes = new ArrayList<>();
            for (int i = 0; i < workers; i++) {
                String agent = "agent-" + i;
                CooldownStore store = new CooldownStore(i % 2 == 0 ? file : alias);
                writes.add(pool.submit(() -> {
                    start.await();
                    for (int m = 0; m < models; m++) {
                        store.recordModel(agent, "model-" + m, FailureKind.RATE_LIMITED, 60, "rate limit");
                    }
                    return null;
                }));
            }
            start.countDown();
            for (Future<?> write : writes) {
                write.get(10, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }
        assertThat(new CooldownStore(file).listActive(Instant.now().getEpochSecond()))
                .extracting(entry -> CooldownStore.cooldownKey(entry.agentId(), entry.model()))
                .hasSize(workers * models).doesNotHaveDuplicates();
    }

    @Test
    void agentAndModelCooldownsCoexistAndClearingAnAgentClearsBoth() {
        CooldownStore store = new CooldownStore(tempDir.resolve("cd.json"));
        long now = Instant.now().getEpochSecond();
        store.record("MyAgent", FailureKind.AUTH_REQUIRED, 600, "auth");
        store.recordModel("MyAgent", "m1", FailureKind.RATE_LIMITED, 0, "rl");
        store.recordModel("MyAgentOther", "m1", FailureKind.RATE_LIMITED, 60, "rl");

        assertThat(store.activeFor("MyAgent", now)).isPresent();
        assertThat(store.isModelCoolingDown("MyAgent", "m1", now)).isTrue();

        store.clear("myagent");

        assertThat(store.activeFor("MyAgent", now)).isEmpty();
        assertThat(store.isModelCoolingDown("MyAgent", "m1", now)).isFalse();
        assertThat(store.isModelCoolingDown("MyAgentOther", "m1", now)).isTrue();
    }

    @Test
    void nullModelUsesDefaultLabelAndOldEntriesWithoutModelStillLoad() throws Exception {
        Path file = tempDir.resolve("legacy.json");
        long now = Instant.now().getEpochSecond();
        Files.writeString(file, "{\"a\":{\"agentId\":\"a\",\"kind\":\"RATE_LIMITED\",\"reason\":\"x\","
                + "\"triggeredAtEpochSec\":" + now + ",\"untilEpochSec\":" + (now + 60) + "}}");
        CooldownStore store = new CooldownStore(file);
        assertThat(store.activeFor("a", now)).isPresent();
        assertThat(store.activeFor("a", now).orElseThrow().model()).isNull();

        store.recordModel("a", null, FailureKind.RATE_LIMITED, 60, "x");
        assertThat(store.isModelCoolingDown("a", null, now)).isTrue();
        assertThat(CooldownStore.cooldownKey("a", null)).isEqualTo("a::<default>");
    }
}

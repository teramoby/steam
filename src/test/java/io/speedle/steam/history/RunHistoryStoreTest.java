package io.speedle.steam.history;

import static org.assertj.core.api.Assertions.assertThat;

import io.speedle.steam.model.RunRecord;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class RunHistoryStoreTest {

    @TempDir
    Path tempDir;

    @Test
    void emptyOrMissingHistoryReturnsEmptyList() {
        Path missing = tempDir.resolve("missing").resolve("history.jsonl");
        RunHistoryStore store = new RunHistoryStore(missing);

        assertThat(store.recent(10)).isEmpty();
        assertThat(RunHistoryStore.forWorkspace(tempDir).recent(5)).isEmpty();
    }

    @Test
    void appendPreservesFieldsAndRecentReturnsNewestFirst() throws Exception {
        RunHistoryStore store = RunHistoryStore.forWorkspace(tempDir);
        Instant started1 = Instant.parse("2026-03-01T10:00:00Z");
        Instant finished1 = Instant.parse("2026-03-01T10:05:00Z");
        Instant started2 = Instant.parse("2026-03-01T11:00:00Z");
        Instant finished2 = Instant.parse("2026-03-01T11:02:30Z");

        RunRecord first = new RunRecord(
                "run-1",
                started1,
                finished1,
                "orchestrate",
                "add null-safety helpers",
                "agy",
                List.of("kiro", "cursor"),
                3,
                3,
                0,
                true,
                "all tasks succeeded"
        );
        RunRecord second = new RunRecord(
                "run-2",
                started2,
                finished2,
                "race",
                "implement LRU cache",
                "claude",
                List.of("codex", "kiro"),
                2,
                1,
                1,
                false,
                "one worker failed review"
        );

        store.append(first);
        store.append(second);

        assertThat(tempDir.resolve(".steam").resolve("history.jsonl")).isRegularFile();

        List<RunRecord> recent = store.recent(10);
        assertThat(recent).hasSize(2);
        assertThat(recent.get(0).runId()).isEqualTo("run-2");
        assertThat(recent.get(1).runId()).isEqualTo("run-1");

        RunRecord newest = recent.get(0);
        assertThat(newest.startedAt()).isEqualTo(started2);
        assertThat(newest.finishedAt()).isEqualTo(finished2);
        assertThat(newest.mode()).isEqualTo("race");
        assertThat(newest.goal()).isEqualTo("implement LRU cache");
        assertThat(newest.coordinator()).isEqualTo("claude");
        assertThat(newest.workersUsed()).containsExactly("codex", "kiro");
        assertThat(newest.totalTasks()).isEqualTo(2);
        assertThat(newest.succeededTasks()).isEqualTo(1);
        assertThat(newest.failedTasks()).isEqualTo(1);
        assertThat(newest.success()).isFalse();
        assertThat(newest.summary()).isEqualTo("one worker failed review");

        assertThat(store.recent(1)).extracting(RunRecord::runId).containsExactly("run-2");
    }

    @Test
    void corruptedLinesAreSkippedWithoutLosingValidRecords() throws Exception {
        Path file = tempDir.resolve("history.jsonl");
        RunHistoryStore store = new RunHistoryStore(file);

        RunRecord valid = new RunRecord(
                "run-ok",
                Instant.parse("2026-03-02T08:00:00Z"),
                Instant.parse("2026-03-02T08:01:00Z"),
                "review",
                "review current diff",
                "codex",
                List.of(),
                1,
                1,
                0,
                true,
                "approved"
        );
        store.append(valid);

        Files.writeString(
                file,
                "{not-json\n\n[1,2,3]\n\"just-a-string\"\n",
                StandardCharsets.UTF_8,
                StandardOpenOption.APPEND
        );

        RunRecord afterCorrupt = new RunRecord(
                "run-after",
                Instant.parse("2026-03-02T09:00:00Z"),
                Instant.parse("2026-03-02T09:00:30Z"),
                "ask",
                "explain failover",
                "agy",
                List.of("cursor"),
                0,
                0,
                0,
                true,
                "answered"
        );
        store.append(afterCorrupt);

        List<RunRecord> recent = store.recent(10);
        assertThat(recent).extracting(RunRecord::runId).containsExactly("run-after", "run-ok");
        assertThat(recent.get(1).startedAt()).isEqualTo(Instant.parse("2026-03-02T08:00:00Z"));
    }

    @Test
    void clearRemovesStoredHistory() throws Exception {
        RunHistoryStore store = RunHistoryStore.forWorkspace(tempDir);
        store.append(new RunRecord(
                "run-clear",
                Instant.parse("2026-03-03T12:00:00Z"),
                Instant.parse("2026-03-03T12:00:10Z"),
                "orchestrate",
                "cleanup",
                "claude",
                null,
                1,
                1,
                0,
                true,
                "done"
        ));

        Path history = tempDir.resolve(".steam").resolve("history.jsonl");
        assertThat(history).isRegularFile();
        assertThat(store.recent(5)).hasSize(1);
        assertThat(store.recent(5).get(0).workersUsed()).isEmpty();

        store.clear();

        assertThat(history).doesNotExist();
        assertThat(store.recent(5)).isEmpty();
    }
}

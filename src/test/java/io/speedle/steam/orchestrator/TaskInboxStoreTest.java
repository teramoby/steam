package io.speedle.steam.orchestrator;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.speedle.steam.orchestrator.TaskInboxStore.InboxMessage;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class TaskInboxStoreTest {
    @TempDir Path workspace;

    @Test
    void concurrentVirtualThreadsAppendAndReadAtomicSnapshotsAcrossStoreInstances() throws Exception {
        var store = new TaskInboxStore(workspace);
        store.startRun("run-1", List.of("task-1", "waiting-task"));
        assertThat(store.resolveRunId(null)).isEqualTo("run-1");
        assertThat(store.statuses("run-1")).extracting(TaskInboxStore.InboxStatus::taskId)
                .containsExactly("task-1", "waiting-task");
        int count = 128;
        List<Future<InboxMessage>> results = new ArrayList<>();
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < count; i++) {
                String text = "directive " + i;
                results.add(pool.submit(() -> {
                    var writer = new TaskInboxStore(workspace);
                    InboxMessage sent = writer.append("run-1", "task-1", text);
                    assertThat(store.status("run-1", "task-1").messages()).contains(sent);
                    return sent;
                }));
            }
            for (var result : results) result.get();
        }
        var status = store.status("run-1", "task-1");
        assertThat(status.messages()).extracting(InboxMessage::sequence)
                .containsExactlyElementsOf(IntStream.rangeClosed(1, count).boxed().toList());
        assertThat(status.messages()).extracting(InboxMessage::instruction)
                .containsExactlyInAnyOrderElementsOf(IntStream.range(0, count).mapToObj(i -> "directive " + i).toList());
        assertThat(status.pending()).isEqualTo(status.messages());
        store.startRun("run-2", List.of("task-2"));
        assertThat(store.resolveRunId(null)).isEqualTo("run-2");
        assertThat(store.resolveRunId("run-1")).isEqualTo("run-1");
    }

    @Test
    void sanitizesDirectivesAndUsesLatestAckForEachSequence() throws Exception {
        var store = new TaskInboxStore(workspace);
        var first = store.append("run", "task", "one\r\n\tline\u2028with\u001bcontrols");
        var second = store.append("run", "task", "second");
        var third = store.append("run", "task", "third");
        var ackPath = store.status("run", "task").ackPath();
        Files.writeString(ackPath, """
                ignore this
                ACK 1 first-time original
                ack 1 latest-time corrected summary
                ACK 3 third-time
                ACK 999999999999 invalid-number
                """);
        var status = store.status("run", "task");
        assertThat(first.instruction()).isEqualTo("one line with controls");
        assertThat(status.messages()).containsExactly(first, second, third);
        assertThat(status.acks()).containsOnlyKeys(1, 3);
        assertThat(status.acks().get(1)).isEqualTo(new TaskInboxStore.InboxAck(1, "latest-time", "corrected summary"));
        assertThat(status.pending()).containsExactly(second);
    }

    @Test
    void rejectsTraversalInEitherIdAndRefusesSymlinkedStorage() throws Exception {
        var store = new TaskInboxStore(workspace);
        for (String id : List.of("..", "../escape", "/absolute", "a/b", "a\\b", "a..b")) {
            assertThatThrownBy(() -> store.append(id, "task", "message"))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("runId");
            assertThatThrownBy(() -> store.status("run", id))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("taskId");
        }
        assertThatThrownBy(() -> store.append("LATEST-RUN.txt", "task", "message"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("runId");
        assertThat(workspace.resolve(".steam")).doesNotExist();
        Path outside = Files.createDirectory(workspace.resolve("elsewhere"));
        Files.createSymbolicLink(workspace.resolve(".steam"), outside);
        assertThatThrownBy(() -> store.append("run", "task", "message"))
                .isInstanceOf(java.io.IOException.class);
        assertThat(outside.resolve("runs")).doesNotExist();
    }
}

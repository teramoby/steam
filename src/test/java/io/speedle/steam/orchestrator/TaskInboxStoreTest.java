package io.speedle.steam.orchestrator;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.speedle.steam.orchestrator.TaskInboxStore.InboxMessage;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Pattern;
import java.util.stream.IntStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class TaskInboxStoreTest {
    @TempDir Path tempDir;
    Path workspace;
    Path keyDir;

    @BeforeEach
    void setUp() throws IOException {
        workspace = Files.createDirectory(tempDir.resolve("workspace"));
        keyDir = tempDir.resolve("keys");
    }

    @Test
    void erasedMirrorDoesNotHidePendingDirectivesOrResetSequences() throws Exception {
        var store = new TaskInboxStore(workspace, keyDir);
        store.startRun("run", List.of("task"));
        var first = store.append("run", "task", "original");
        Path mirror = store.inboxPath("run", "task");
        Files.writeString(mirror, "");
        assertThat(store.status("run", "task").pending()).containsExactly(first);
        Files.delete(mirror);
        assertThat(store.statuses("run")).singleElement()
                .satisfies(status -> assertThat(status.pending()).containsExactly(first));

        var second = store.append("run", "task", "follow-up");
        assertThat(second.sequence()).isEqualTo(2);
        assertThat(store.status("run", "task").pending()).containsExactly(first, second);
        assertThat(Files.readString(mirror)).contains("original", "follow-up");
        store.finishRun("run");
        assertThat(keyDir).isEmptyDirectory();
    }

    @Test
    void failedMirrorWriteLeavesPublishedDirectivePending() throws Exception {
        var store = new TaskInboxStore(workspace, keyDir);
        store.startRun("run", List.of("task"));
        Path mirror = store.inboxPath("run", "task");
        Files.delete(mirror);
        Files.createDirectory(mirror);

        assertThatThrownBy(() -> store.append("run", "task", "must remain pending"))
                .isInstanceOf(IOException.class).hasMessageContaining("was recorded but could not be mirrored");
        assertThat(store.status("run", "task").pending()).extracting(InboxMessage::instruction)
                .containsExactly("must remain pending");
    }

    @Test
    void concurrentVirtualThreadsAppendAndReadAtomicSnapshotsAcrossStoreInstances() throws Exception {
        var store = new TaskInboxStore(workspace, keyDir);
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
                    var writer = new TaskInboxStore(workspace, keyDir);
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
        var store = new TaskInboxStore(workspace, keyDir);
        store.startRun("run", List.of("task"));
        var ackPath = store.status("run", "task").ackPath();
        Files.writeString(ackPath, """
                ACK 1 2026-01-01T00:00:00Z pre-existing
                ACK 1 0000000000000000 0000000000000000 2026-01-01T00:00:00Z wrong token
                """);
        var first = store.append("run", "task", "one\r\n\tline\u2028with\u001bcontrols");
        var second = store.append("run", "task", "second");
        var third = store.append("run", "task", "third");
        var unacked = store.status("run", "task");
        assertThat(unacked.acks()).isEmpty();
        assertThat(unacked.pending()).containsExactly(first, second, third);

        var tokens = Pattern.compile("\\[token:([0-9a-f]{16})\\]")
                .matcher(Files.readString(unacked.inboxPath())).results().map(m -> m.group(1)).toList();
        assertThat(tokens).hasSize(3).doesNotHaveDuplicates();
        Files.writeString(ackPath, """
                ignore this
                ACK 1 %4$s %1$s 2026-01-01T00:00:00Z original
                ack 1 %4$s %1$s 2026-01-01T00:00:01Z corrected summary
                ACK 1 %4$s %2$s 2026-01-01T00:00:02Z mismatched token
                ACK 2 %4$s %2$s not-a-timestamp
                ACK 3 %4$s %3$s 2026-01-01T00:00:00Z
                ACK 999999999999 %4$s %1$s 2026-01-01T00:00:00Z invalid-number
                """.formatted(tokens.get(0), tokens.get(1), tokens.get(2), store.ackSecretFor("run", "task")));
        var status = store.status("run", "task");
        assertThat(first.instruction()).isEqualTo("one line with controls");
        assertThat(status.messages()).containsExactly(first, second, third);
        assertThat(status.acks()).containsOnlyKeys(1, 3);
        assertThat(status.acks().get(1)).isEqualTo(
                new TaskInboxStore.InboxAck(1, "2026-01-01T00:00:01Z", "corrected summary"));
        assertThat(status.pending()).containsExactly(second);
    }

    @Test
    void ackForgedFromMirrorTokenAloneIsRejectedAndKeepsDirectivePending() throws Exception {
        var store = new TaskInboxStore(workspace, keyDir);
        store.startRun("run", List.of("task-1", "task-2"));
        store.append("run", "task-2", "Only task-2 may acknowledge this");
        var task2 = store.status("run", "task-2");
        String mirror = Files.readString(task2.inboxPath());
        String token = Pattern.compile("\\[token:([0-9a-f]{16})\\]").matcher(mirror).results()
                .findFirst().orElseThrow().group(1);
        String secret2 = store.ackSecretFor("run", "task-2");
        assertThat(mirror).doesNotContain(secret2);
        assertThat(store.ackSecretFor("run", "task-1")).isNotEqualTo(secret2);

        Files.writeString(task2.ackPath(), """
                ACK 1 %1$s 2026-01-01T00:00:00Z token only
                ACK 1 %2$s %1$s 2026-01-01T00:00:00Z sibling secret
                ACK 1 %3$s %1$s 2026-01-01T00:00:00Z secret without token
                """.formatted(token, store.ackSecretFor("run", "task-1"), secret2.replace(secret2.charAt(0), 'x')));
        assertThat(store.status("run", "task-2").acks()).isEmpty();
        assertThat(store.status("run", "task-2").pending()).hasSize(1);

        Files.writeString(task2.ackPath(), "ACK 1 " + secret2 + " " + token + " 2026-01-01T00:00:00Z ok\n");
        assertThat(store.status("run", "task-2").pending()).isEmpty();
    }

    @Test
    void rematerializeMirrorRestoresMissingOrTamperedMirrorFromLedger() throws Exception {
        var store = new TaskInboxStore(workspace, keyDir);
        store.startRun("run", List.of("task"));
        store.append("run", "task", "keep me");
        Path mirror = store.status("run", "task").inboxPath();
        String original = Files.readString(mirror);
        Files.delete(mirror);
        store.rematerializeMirror("run", "task");
        assertThat(mirror).content().isEqualTo(original);
        Files.writeString(mirror, "tampered\n");
        store.rematerializeMirror("run", "task");
        assertThat(mirror).content().isEqualTo(original);
    }

    @Test
    void appendCannotLandBetweenFinalPendingCheckAndIntegration() throws Exception {
        var store = new TaskInboxStore(workspace, keyDir);
        store.startRun("run", List.of("task"));
        var startingAppend = new CountDownLatch(1);
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<InboxMessage> append = store.withTaskLock("run", "task", () -> {
                try {
                    assertThat(store.status("run", "task").pending()).isEmpty();
                    var future = pool.submit(() -> {
                        startingAppend.countDown();
                        return new TaskInboxStore(workspace, keyDir).append("run", "task", "Late directive");
                    });
                    assertThat(startingAppend.await(5, TimeUnit.SECONDS)).isTrue();
                    assertThatThrownBy(() -> future.get(150, TimeUnit.MILLISECONDS))
                            .isInstanceOf(TimeoutException.class);
                    assertThat(store.status("run", "task").pending()).isEmpty();
                    return future;
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(e);
                }
            });
            InboxMessage sent = append.get(5, TimeUnit.SECONDS);
            assertThat(store.status("run", "task").pending()).containsExactly(sent);
        }
    }

    @Test
    void rejectsTraversalInEitherIdAndRefusesSymlinkedStorage() throws Exception {
        var store = new TaskInboxStore(workspace, keyDir);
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

    @Test
    void rejectsRunReuseAndRetiresOwnerOnlyKey() throws Exception {
        var store = new TaskInboxStore(workspace, keyDir);
        store.startRun("run", List.of("task"));
        Path key = keyDir.resolve("run.key");
        assertThat(Files.size(key)).isEqualTo(32);
        if (Files.getFileStore(key).supportsFileAttributeView("posix")) {
            assertThat(Files.getPosixFilePermissions(key))
                    .isEqualTo(PosixFilePermissions.fromString("rw-------"));
        }
        var first = store.append("run", "task", "original");
        assertThatThrownBy(() -> store.startRun("run", List.of("other")))
                .isInstanceOf(FileAlreadyExistsException.class);
        assertThat(store.statuses("run")).singleElement().satisfies(
                status -> assertThat(status.messages()).containsExactly(first));
        store.finishRun("run");
        assertThat(key).doesNotExist();
        assertThatThrownBy(() -> store.startRun("run", List.of("task")))
                .isInstanceOf(FileAlreadyExistsException.class);
        assertThatThrownBy(() -> store.status("run", "task"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("run may have ended");
    }

    @Test
    void signaturesBindDirectiveToItsRunTaskAndText() throws Exception {
        var store = new TaskInboxStore(workspace, keyDir);
        store.startRun("run", List.of("task", "other"));
        var sent = store.append("run", "task", "authentic");
        Path inbox = store.inboxPath("run", "task");
        String signed = Files.readString(inbox);
        Files.writeString(inbox, signed.replace("authentic", "tampered"), StandardOpenOption.APPEND);
        Files.writeString(store.inboxPath("run", "other"), signed);
        store.startRun("other-run", List.of("task"));
        Files.writeString(store.inboxPath("other-run", "task"), signed);
        assertThat(store.status("run", "task").messages()).containsExactly(sent);
        assertThat(store.status("run", "other").messages()).isEmpty();
        assertThat(store.status("other-run", "task").messages()).isEmpty();

        Files.writeString(keyDir.resolve("run.ledger/task.directives"), signed.replace("authentic", "tampered"));
        Files.writeString(keyDir.resolve("run.ledger/other.directives"), signed);
        Files.writeString(keyDir.resolve("other-run.ledger/task.directives"), signed);
        for (var target : List.of(List.of("run", "task"), List.of("run", "other"), List.of("other-run", "task"))) {
            assertThatThrownBy(() -> store.status(target.get(0), target.get(1)))
                    .isInstanceOf(IOException.class).hasMessageContaining("Invalid directive ledger");
        }
    }
}

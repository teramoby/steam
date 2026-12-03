package io.speedle.steam.orchestrator;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.speedle.steam.orchestrator.TaskInboxStore.InboxMessage;
import io.speedle.steam.orchestrator.TaskInboxStore.OperatorCredential;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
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
    // Synthetic, test-only operator credentials; never real secrets.
    private static final OperatorCredential OP = OperatorCredential.of("t".repeat(40));
    private static final OperatorCredential OTHER = OperatorCredential.of("u".repeat(40));

    @TempDir Path tempDir;
    Path workspace;
    Path keyDir;

    @BeforeEach
    void setUp() throws IOException {
        workspace = Files.createDirectory(tempDir.resolve("workspace"));
        keyDir = tempDir.resolve("keys");
    }

    private TaskInboxStore started(String runId, String... tasks) throws IOException {
        var store = new TaskInboxStore(workspace, keyDir);
        store.startRun(runId, List.of(tasks), OP);
        return store;
    }

    private static String token(Path inbox, int index) throws IOException {
        return Pattern.compile("\\[token:([0-9a-f]{16})\\]").matcher(Files.readString(inbox)).results()
                .map(m -> m.group(1)).toList().get(index);
    }

    /** Deterministic ACK line, as a holder of {@code capability} would sign it for these fields. */
    private static String ackLine(String capability, String runId, String taskId, int seq, String token,
                                  String timestamp, String summary) {
        return "ACK " + seq + " " + token + " " + timestamp + " [proof:"
                + TaskInboxStore.ackProofHex(capability, runId, taskId, seq, token, timestamp, summary) + "]"
                + (summary.isEmpty() ? "" : " " + summary);
    }

    private static final Instant AT = Instant.parse("2026-01-01T00:00:00Z");

    @Test
    void erasedMirrorDoesNotHidePendingDirectivesOrResetSequences() throws Exception {
        var store = started("run", "task");
        var first = store.append("run", "task", "original", OP);
        Path mirror = store.inboxPath("run", "task");
        Files.writeString(mirror, "");
        assertThat(store.status("run", "task").pending()).containsExactly(first);
        Files.delete(mirror);
        assertThat(store.statuses("run")).singleElement()
                .satisfies(status -> assertThat(status.pending()).containsExactly(first));

        var second = store.append("run", "task", "follow-up", OP);
        assertThat(second.sequence()).isEqualTo(2);
        assertThat(store.status("run", "task").pending()).containsExactly(first, second);
        assertThat(Files.readString(mirror)).contains("original", "follow-up");
        store.finishRun("run");
        assertThat(keyDir).isEmptyDirectory();
    }

    @Test
    void failedMirrorWriteLeavesPublishedDirectivePending() throws Exception {
        var store = started("run", "task");
        Path mirror = store.inboxPath("run", "task");
        Files.delete(mirror);
        Files.createDirectory(mirror);

        assertThatThrownBy(() -> store.append("run", "task", "must remain pending", OP))
                .isInstanceOfSatisfying(TaskInboxStore.MirrorStaleException.class,
                        e -> assertThat(e.sequence()).isEqualTo(1))
                .hasMessageContaining("was recorded but could not be mirrored");
        assertThat(store.status("run", "task").pending()).extracting(InboxMessage::instruction)
                .containsExactly("must remain pending");
    }

    @Test
    void concurrentVirtualThreadsAppendAndReadAtomicSnapshotsAcrossStoreInstances() throws Exception {
        var store = started("run-1", "task-1", "waiting-task");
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
                    InboxMessage sent = writer.append("run-1", "task-1", text, OP);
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
        store.startRun("run-2", List.of("task-2"), OP);
        assertThat(store.resolveRunId(null)).isEqualTo("run-2");
        assertThat(store.resolveRunId("run-1")).isEqualTo("run-1");
    }

    @Test
    void sanitizesDirectivesAndUsesLatestAckForEachSequence() throws Exception {
        var store = started("run", "task");
        var ackPath = store.status("run", "task").ackPath();
        Files.writeString(ackPath, """
                ACK 1 2026-01-01T00:00:00Z pre-existing
                ACK 1 0000000000000000 2026-01-01T00:00:00Z [proof:%s] wrong token
                """.formatted("0".repeat(64)));
        var first = store.append("run", "task", "one\r\n\tline\u2028with\u001bcontrols", OP);
        var second = store.append("run", "task", "second", OP);
        var third = store.append("run", "task", "third", OP);
        var unacked = store.status("run", "task");
        assertThat(unacked.acks()).isEmpty();
        assertThat(unacked.pending()).containsExactly(first, second, third);

        var tokens = Pattern.compile("\\[token:([0-9a-f]{16})\\]")
                .matcher(Files.readString(unacked.inboxPath())).results().map(m -> m.group(1)).toList();
        assertThat(tokens).hasSize(3).doesNotHaveDuplicates();
        String cap = store.ackSecretFor("run", "task");
        Files.writeString(ackPath, String.join("\n",
                "ignore this",
                ackLine(cap, "run", "task", 1, tokens.get(0), "2026-01-01T00:00:00Z", "original"),
                ackLine(cap, "run", "task", 1, tokens.get(0), "2026-01-01T00:00:01Z", "corrected summary"),
                ackLine(cap, "run", "task", 1, tokens.get(1), "2026-01-01T00:00:02Z", "mismatched token"),
                ackLine(cap, "run", "task", 2, tokens.get(1), "not-a-timestamp", "bad timestamp"),
                ackLine(cap, "run", "task", 2, tokens.get(1), "2026-01-01T00:00:00Z", "lower case")
                        .replaceFirst("^ACK", "ack"),
                ackLine(cap, "run", "task", 3, tokens.get(2), "2026-01-01T00:00:00Z", ""),
                "ACK 9999999999 " + tokens.get(0) + " 2026-01-01T00:00:00Z [proof:" + "0".repeat(64) + "] overflow")
                + "\n");
        var status = store.status("run", "task");
        assertThat(first.instruction()).isEqualTo("one line with controls");
        assertThat(status.messages()).containsExactly(first, second, third);
        assertThat(status.acks()).containsOnlyKeys(1, 3);
        assertThat(status.acks().get(1)).isEqualTo(
                new TaskInboxStore.InboxAck(1, "2026-01-01T00:00:01Z", "corrected summary"));
        assertThat(status.pending()).containsExactly(second);
    }

    @Test
    void ackProofIsBoundToItsTaskAndMessageAndNeverPersistsTheCapability() throws Exception {
        var store = started("run", "task-1", "task-2");
        store.append("run", "task-2", "Only task-2 may acknowledge this", OP);
        var task2 = store.status("run", "task-2");
        String token = token(task2.inboxPath(), 0);
        String cap1 = store.ackSecretFor("run", "task-1");
        String cap2 = store.ackSecretFor("run", "task-2");
        assertThat(cap2).matches("[0-9a-f]{64}").isNotEqualTo(cap1);
        assertThat(Files.readString(task2.inboxPath())).doesNotContain(cap2);

        // Wrong task: the sibling's own capability cannot sign for task-2.
        TaskInboxStore.writeWorkerAck(task2.inboxPath(), 1, "sibling", cap1, AT);
        assertThat(store.status("run", "task-2").acks()).isEmpty();

        String good = ackLine(cap2, "run", "task-2", 1, token, "2026-01-01T00:00:00Z", "ok");
        char last = good.charAt(good.indexOf("] ok") - 1);
        String mutatedProof = good.replace(last + "] ok", (last == '0' ? '1' : '0') + "] ok");
        Files.writeString(task2.ackPath(), String.join("\n",
                "ACK 1 " + token + " 2026-01-01T00:00:00Z token only",
                "ACK 1 " + cap2.substring(0, 16) + " " + token + " 2026-01-01T00:00:00Z legacy raw secret",
                "ACK 1 " + cap2 + " " + token + " 2026-01-01T00:00:00Z legacy full secret",
                "ACK 1 " + token + " 2026-01-01T00:00:00Z [proof:" + cap2 + "] raw capability as proof",
                mutatedProof,
                good.replace("] ok", "] tampered summary"),
                good.replace("2026-01-01T00:00:00Z", "2026-01-01T00:00:09Z"),
                ackLine(cap2, "other-run", "task-2", 1, token, "2026-01-01T00:00:00Z", "ok"),
                ackLine(cap2, "run", "task-1", 1, token, "2026-01-01T00:00:00Z", "ok"),
                ackLine(cap1, "run", "task-2", 1, token, "2026-01-01T00:00:00Z", "ok")) + "\n");
        assertThat(store.status("run", "task-2").acks()).isEmpty();
        assertThat(store.status("run", "task-2").pending()).hasSize(1);

        // Normal ACK through the worker helper.
        Files.delete(task2.ackPath());
        var written = TaskInboxStore.writeWorkerAck(task2.inboxPath(), 1, "done\nnext", cap2, AT);
        assertThat(written.ackPath()).isEqualTo(task2.ackPath());
        assertThat(written).extracting(TaskInboxStore.WorkerAck::runId, TaskInboxStore.WorkerAck::taskId)
                .containsExactly("run", "task-2");
        var acked = store.status("run", "task-2");
        assertThat(acked.pending()).isEmpty();
        assertThat(acked.acks().get(1)).isEqualTo(
                new TaskInboxStore.InboxAck(1, "2026-01-01T00:00:00Z", "done next"));
        String content = Files.readString(task2.ackPath());
        assertThat(content).matches("ACK 1 " + token + " 2026-01-01T00:00:00Z \\[proof:[0-9a-f]{64}\\] done next\\n")
                .doesNotContain(cap2, cap2.substring(0, 16), cap1);
        // A second ACK carries a different per-message proof, never a reusable value.
        TaskInboxStore.writeWorkerAck(task2.inboxPath(), 1, "again", cap2, AT.plusSeconds(1));
        var proofs = Pattern.compile("\\[proof:([0-9a-f]{64})\\]").matcher(Files.readString(task2.ackPath()))
                .results().map(m -> m.group(1)).toList();
        assertThat(proofs).hasSize(2).doesNotHaveDuplicates();
        try (var files = Files.walk(workspace)) {
            for (Path file : files.filter(Files::isRegularFile).toList()) {
                assertThat(Files.readString(file)).doesNotContain(cap1, cap2);
            }
        }
    }

    @Test
    void workerAckHelperValidatesItsInputsAndNeverFollowsSymlinks() throws Exception {
        var store = started("run", "task");
        store.append("run", "task", "first", OP);
        store.append("run", "task", "second", OP);
        store.withdraw("run", "task", 2, OP);
        var status = store.status("run", "task");
        String cap = store.ackSecretFor("run", "task");

        for (String bad : java.util.Arrays.asList(null, "", "abc", cap.toUpperCase(java.util.Locale.ROOT), cap + "0")) {
            Throwable error = org.assertj.core.api.Assertions.catchThrowable(
                    () -> TaskInboxStore.writeWorkerAck(status.inboxPath(), 1, "x", bad, AT));
            assertThat(error).isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("STEAM_INBOX_ACK_SECRET").hasMessageNotContaining(cap);
        }
        assertThatThrownBy(() -> TaskInboxStore.writeWorkerAck(status.inboxPath(), 2, "x", cap, AT))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("withdrawn");
        assertThatThrownBy(() -> TaskInboxStore.writeWorkerAck(status.inboxPath(), 7, "x", cap, AT))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("not in the task inbox");
        assertThatThrownBy(() -> TaskInboxStore.writeWorkerAck(status.inboxPath(), 0, "x", cap, AT))
                .isInstanceOf(IllegalArgumentException.class);
        Path elsewhere = Files.writeString(tempDir.resolve("task.inbox.md"), Files.readString(status.inboxPath()));
        assertThatThrownBy(() -> TaskInboxStore.writeWorkerAck(elsewhere, 1, "x", cap, AT))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("Not a Steam task inbox");

        // A symlinked ACK file is never followed, and a malformed ACK file never blocks task control.
        Path target = Files.writeString(tempDir.resolve("outside-ack"), "");
        Files.createSymbolicLink(status.ackPath(), target);
        assertThatThrownBy(() -> TaskInboxStore.writeWorkerAck(status.inboxPath(), 1, "x", cap, AT))
                .isInstanceOf(IOException.class);
        assertThat(target).content().isEmpty();
        assertThat(store.status("run", "task").pending()).hasSize(1);
        Files.delete(status.ackPath());
        Files.createDirectory(status.ackPath());
        assertThat(store.status("run", "task").pending()).hasSize(1);
        int lockedPending = store.withTaskLock("run", "task", task -> task.status().pending().size());
        assertThat(lockedPending).isEqualTo(1);
        Files.delete(status.ackPath());
        Files.write(status.ackPath(), new byte[] {(byte) 0xff, 'A', 'C', 'K'});
        TaskInboxStore.writeWorkerAck(status.inboxPath(), 1, "x".repeat(2000), cap, AT);
        var acked = store.status("run", "task");
        assertThat(acked.pending()).isEmpty();
        assertThat(acked.acks().get(1).summary()).hasSize(TaskInboxStore.MAX_ACK_SUMMARY);

        // A symlinked run directory is rejected as well.
        Path run = status.inboxPath().getParent();
        Path link = run.resolveSibling("linked-run");
        Files.createSymbolicLink(link, run);
        assertThatThrownBy(() -> TaskInboxStore.writeWorkerAck(link.resolve("task.inbox.md"), 1, "x", cap, AT))
                .isInstanceOf(IOException.class);
    }

    @Test
    void rematerializeMirrorRestoresMissingOrTamperedMirrorFromLedger() throws Exception {
        var store = started("run", "task");
        store.append("run", "task", "keep me", OP);
        store.withdraw("run", "task", 1, OP);
        Path mirror = store.status("run", "task").inboxPath();
        String original = Files.readString(mirror);
        assertThat(original).contains("keep me", "withdraw 1 ");
        Files.delete(mirror);
        store.rematerializeMirror("run", "task");
        assertThat(mirror).content().isEqualTo(original);
        Files.writeString(mirror, "tampered\n");
        store.rematerializeMirror("run", "task");
        assertThat(mirror).content().isEqualTo(original);
    }

    @Test
    void appendCannotLandBetweenFinalPendingCheckAndIntegration() throws Exception {
        var store = started("run", "task");
        var startingAppend = new CountDownLatch(1);
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<InboxMessage> append = store.withTaskLock("run", "task", () -> {
                try {
                    assertThat(store.status("run", "task").pending()).isEmpty();
                    var future = pool.submit(() -> {
                        startingAppend.countDown();
                        return new TaskInboxStore(workspace, keyDir).append("run", "task", "Late directive", OP);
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
    void closeUnderTaskLockRejectsLateAppendAndWithdrawalWaitingOnTheLock() throws Exception {
        var store = started("run", "task");
        var first = store.append("run", "task", "before close", OP);
        var startingAppend = new CountDownLatch(1);
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<InboxMessage> late = store.withTaskLock("run", "task", task -> {
                assertThat(task.status().closed()).isFalse();
                var future = pool.submit(() -> {
                    startingAppend.countDown();
                    return new TaskInboxStore(workspace, keyDir).append("run", "task", "Late directive", OP);
                });
                try {
                    assertThat(startingAppend.await(5, TimeUnit.SECONDS)).isTrue();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(e);
                }
                task.close();
                task.close(); // idempotent
                assertThat(task.status().closed()).isTrue();
                return future;
            });
            assertThatThrownBy(() -> late.get(5, TimeUnit.SECONDS))
                    .hasCauseInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("Task inbox is closed");
        }
        var status = store.status("run", "task");
        assertThat(status.closed()).isTrue();
        assertThat(status.messages()).containsExactly(first);
        assertThatThrownBy(() -> store.withdraw("run", "task", 1, OP))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("Task inbox is closed");
        assertThatThrownBy(() -> store.append("run", "task", "after close", OP))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("Task inbox is closed");
        assertThat(store.status("run", "task").messages()).containsExactly(first);
    }

    @Test
    void lockedTaskHandleCannotBeUsedAfterTheLockIsReleased() throws Exception {
        var store = started("run", "task");
        TaskInboxStore.LockedTask leaked = store.withTaskLock("run", "task", task -> task);
        assertThatThrownBy(leaked::close).isInstanceOf(IllegalStateException.class);
        assertThat(store.status("run", "task").closed()).isFalse();
    }

    @Test
    void signingRequiresMatchingOperatorProofButInspectionDoesNot() throws Exception {
        var store = started("run", "task");
        assertThatThrownBy(() -> store.append("run", "task", "no proof", null))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("Operator proof required");
        assertThatThrownBy(() -> store.append("run", "task", "wrong proof", OTHER))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("Operator authorization failed")
                .hasMessageNotContaining(OTHER.value()).hasMessageNotContaining(OP.value());
        assertThat(store.status("run", "task").messages()).isEmpty();
        var sent = store.append("run", "task", "authorized", OP);
        assertThatThrownBy(() -> store.withdraw("run", "task", sent.sequence(), OTHER))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("Operator authorization failed");
        assertThat(store.status("run", "task").pending()).containsExactly(sent);

        // A run started without an operator verifier fails closed for every signer.
        var unsigned = new TaskInboxStore(workspace, keyDir);
        unsigned.startRun("no-operator", List.of("task"));
        for (var credential : java.util.Arrays.asList(OP, OTHER, null)) {
            assertThatThrownBy(() -> unsigned.append("no-operator", "task", "x", credential))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("not enabled");
        }
        assertThat(unsigned.status("no-operator", "task").messages()).isEmpty();
    }

    @Test
    void noSigningKeyOperatorVerifierOrCapabilityIsEverPersisted() throws Exception {
        var store = started("run", "task");
        store.append("run", "task", "directive", OP);
        String cap = store.ackSecretFor("run", "task");
        // The capability comes from the run's in-memory key, shared by stores of this JVM only.
        assertThat(new TaskInboxStore(workspace, keyDir).ackSecretFor("run", "task")).isEqualTo(cap);
        assertThatThrownBy(() -> new TaskInboxStore(workspace, keyDir, true).ackSecretFor("run", "task"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("run may have ended");
        try (var files = Files.walk(tempDir)) {
            for (Path file : files.filter(Files::isRegularFile).toList()) {
                assertThat(file.getFileName().toString()).doesNotEndWith(".key").isNotEqualTo("operator.verifier");
                assertThat(Files.readString(file)).doesNotContain(OP.value(), cap);
            }
        }
        Path descriptor = keyDir.resolve("run.ledger").resolve(TaskInboxStore.BROKER_DESCRIPTOR);
        assertThat(descriptor).content().matches("[1-9][0-9]{0,4}\\n");
        if (Files.getFileStore(keyDir).supportsFileAttributeView("posix")) {
            assertThat(Files.getPosixFilePermissions(keyDir)).isEqualTo(PosixFilePermissions.fromString("rwx------"));
        }
        assertThat(OP.toString()).doesNotContain(OP.value());
    }

    @Test
    void trustedStateRefusesMissingTruncatedOrRolledBackJournalsAndRecoversOnlyTheExactContent() throws Exception {
        var store = started("run", "task");
        var first = store.append("run", "task", "first", OP);
        var second = store.append("run", "task", "second", OP);
        Path journal = keyDir.resolve("run.ledger/task.directives");
        String trusted = Files.readString(journal);
        String signedPrefix = trusted.lines().findFirst().orElseThrow() + "\n";

        for (String tampered : java.util.Arrays.asList(signedPrefix, "", null)) {
            if (tampered == null) Files.delete(journal);
            else Files.writeString(journal, tampered);
            for (var read : List.<org.assertj.core.api.ThrowableAssert.ThrowingCallable>of(
                    () -> store.status("run", "task"),
                    () -> store.statuses("run"),
                    () -> store.withTaskLock("run", "task", task -> task.status()),
                    () -> store.rematerializeMirror("run", "task"),
                    () -> store.append("run", "task", "must not land", OP),
                    () -> store.withdraw("run", "task", 2, OP))) {
                assertThatThrownBy(read).isInstanceOf(IOException.class)
                        .hasMessageContaining("Invalid directive ledger");
            }
        }
        Files.writeString(journal, trusted);
        assertThat(store.status("run", "task").pending()).containsExactly(first, second);
        assertThat(store.append("run", "task", "third", OP).sequence()).isEqualTo(3);
        // Rolling back to the earlier, validly signed content is refused as well.
        Files.writeString(journal, trusted);
        assertThatThrownBy(() -> store.status("run", "task")).isInstanceOf(IOException.class);
    }

    @Test
    void replacedLedgerDirectoryAndUnregisteredTasksAreNeverTrusted() throws Exception {
        var store = started("run", "task");
        var sent = store.append("run", "task", "directive", OP);
        Path ledger = keyDir.resolve("run.ledger");
        Files.writeString(ledger.resolve("extra.directives"), "");
        assertThat(store.statuses("run")).extracting(TaskInboxStore.InboxStatus::taskId).containsExactly("task");
        assertThatThrownBy(() -> store.status("run", "extra"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("Unknown inbox task");
        Files.delete(ledger.resolve("extra.directives"));

        if (Files.readAttributes(ledger, java.nio.file.attribute.BasicFileAttributes.class).fileKey() != null) {
            Path moved = keyDir.resolve("moved.ledger");
            Files.move(ledger, moved);
            Files.createDirectory(ledger);
            Files.copy(moved.resolve("task.directives"), ledger.resolve("task.directives"));
            assertThatThrownBy(() -> store.status("run", "task"))
                    .isInstanceOf(IOException.class).hasMessageContaining("was replaced");
            Files.delete(ledger.resolve("task.directives"));
            Files.delete(ledger);
            Files.move(moved, ledger);
        }
        assertThat(store.status("run", "task").pending()).containsExactly(sent);
    }

    @Test
    void externalStoreProxiesThroughTheBrokerAndInspectsWithoutProof() throws Exception {
        var store = started("run", "task");
        var external = new TaskInboxStore(workspace, keyDir, true);
        var sent = external.append("run", "task", "via broker", OP);
        assertThat(sent.sequence()).isEqualTo(1);
        assertThat(store.status("run", "task").pending()).containsExactly(sent);
        assertThat(external.status("run", "task").pending()).containsExactly(sent);
        assertThat(external.statuses("run")).singleElement()
                .satisfies(status -> assertThat(status.messages()).containsExactly(sent));
        assertThatThrownBy(() -> external.append("run", "task", "no proof", null))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("Operator proof required");
        Throwable wrong = org.assertj.core.api.Assertions.catchThrowable(
                () -> external.append("run", "task", "wrong proof", OTHER));
        assertThat(wrong).isNotNull();
        assertThat(String.valueOf(wrong.getMessage())).doesNotContain(OP.value(), OTHER.value());
        assertThat(store.status("run", "task").messages()).containsExactly(sent);

        Path mirror = store.inboxPath("run", "task");
        Files.delete(mirror);
        Files.createDirectory(mirror);
        assertThatThrownBy(() -> external.withdraw("run", "task", 1, OP))
                .isInstanceOfSatisfying(TaskInboxStore.MirrorStaleException.class,
                        e -> assertThat(e.sequence()).isEqualTo(1));
        Files.delete(mirror);
        external.rematerializeMirror("run", "task");
        assertThat(mirror).content().contains("via broker", "withdraw 1 ");
        assertThat(external.withdraw("run", "task", 1, OP).alreadyWithdrawn()).isTrue();
        assertThat(store.status("run", "task").withdrawn()).containsExactly(1);
        assertThat(external.status("run", "task").withdrawn()).containsExactly(1);

        store.finishRun("run");
        assertThat(keyDir).isEmptyDirectory();
        assertThat(mirror).content().contains("via broker");
        assertThatThrownBy(() -> external.status("run", "task"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("run may have ended");
        assertThatThrownBy(() -> external.ackSecretFor("run", "task")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void operatorTokenValidationRejectsWeakValuesWithoutEchoingThem() {
        for (String weak : List.of("", "short", "x".repeat(31), "has space".repeat(5), "é".repeat(40))) {
            Throwable error = org.assertj.core.api.Assertions.catchThrowable(() -> OperatorCredential.of(weak));
            assertThat(error).isInstanceOf(IllegalArgumentException.class);
            if (!weak.isEmpty()) assertThat(error.getMessage()).doesNotContain(weak);
        }
        assertThat(OperatorCredential.of("  " + "t".repeat(40) + "\n").value()).isEqualTo("t".repeat(40));
        Throwable tooLong = org.assertj.core.api.Assertions.catchThrowable(
                () -> OperatorCredential.of("L".repeat(OperatorCredential.MAX_LENGTH + 1)));
        assertThat(tooLong).isInstanceOf(IllegalArgumentException.class);
        assertThat(tooLong.getMessage()).doesNotContain("L".repeat(64));
    }

    @Test
    void withdrawIsSignedIdempotentMonotonicAndExcludedFromPending() throws Exception {
        var store = started("run", "task");
        var first = store.append("run", "task", "cannot be acked", OP);
        var second = store.append("run", "task", "keep", OP);
        var withdrawn = store.withdraw("run", "task", 1, OP);
        assertThat(withdrawn.alreadyWithdrawn()).isFalse();
        String ledger = Files.readString(keyDir.resolve("run.ledger/task.directives"));
        var repeat = store.withdraw("run", "task", 1, OP);
        assertThat(repeat.alreadyWithdrawn()).isTrue();
        assertThat(repeat.timestampUtc()).isEqualTo(withdrawn.timestampUtc());
        assertThat(Files.readString(keyDir.resolve("run.ledger/task.directives"))).isEqualTo(ledger);

        var status = store.status("run", "task");
        assertThat(status.messages()).containsExactly(first, second);
        assertThat(status.withdrawn()).containsExactly(1);
        assertThat(status.pending()).containsExactly(second);
        assertThat(status.active()).containsExactly(second);

        var third = store.append("run", "task", "next", OP);
        assertThat(third.sequence()).isEqualTo(3);
        assertThatThrownBy(() -> store.withdraw("run", "task", 4, OP))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("Unknown directive #4");
        assertThatThrownBy(() -> store.withdraw("run", "task", 0, OP))
                .isInstanceOf(IllegalArgumentException.class);

        TaskInboxStore.writeWorkerAck(status.inboxPath(), 2, "done", store.ackSecretFor("run", "task"), AT);
        assertThatThrownBy(() -> store.withdraw("run", "task", 2, OP))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("already acknowledged");
        assertThat(store.status("run", "task").pending()).containsExactly(third);
    }

    @Test
    void repeatedWithdrawalRegeneratesAStaleMirrorWithoutSigningAgain() throws Exception {
        var store = started("run", "task");
        store.append("run", "task", "retire me", OP);
        Path mirror = store.inboxPath("run", "task");
        Path ledger = keyDir.resolve("run.ledger/task.directives");
        Files.delete(mirror);
        Files.createDirectory(mirror);

        assertThatThrownBy(() -> store.withdraw("run", "task", 1, OP))
                .isInstanceOfSatisfying(TaskInboxStore.MirrorStaleException.class,
                        e -> assertThat(e.sequence()).isEqualTo(1))
                .hasMessageContaining("#1 was recorded");
        String recorded = Files.readString(ledger);
        assertThat(recorded.lines().filter(line -> line.startsWith("withdraw "))).hasSize(1);
        assertThatThrownBy(() -> store.withdraw("run", "task", 1, OP))
                .isInstanceOfSatisfying(TaskInboxStore.MirrorStaleException.class,
                        e -> assertThat(e.sequence()).isEqualTo(1))
                .hasMessageContaining("already recorded");
        assertThat(ledger).content().isEqualTo(recorded);
        assertThatThrownBy(() -> store.withdraw("run", "task", 1, OTHER))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("Operator authorization failed");

        Files.delete(mirror);
        Files.writeString(mirror, "stale\n");
        var repeat = store.withdraw("run", "task", 1, OP);
        assertThat(repeat.alreadyWithdrawn()).isTrue();
        assertThat(mirror).content().isEqualTo(recorded);
        Files.delete(mirror);
        assertThat(store.withdraw("run", "task", 1, OP).alreadyWithdrawn()).isTrue();
        assertThat(mirror).content().isEqualTo(recorded);
        assertThat(ledger).content().isEqualTo(recorded);
        assertThat(store.status("run", "task").pending()).isEmpty();
    }

    @Test
    void forgedOrReplayedWithdrawalOrCloseRecordsInvalidateTheLedger() throws Exception {
        var store = started("run", "task", "other");
        store.append("run", "task", "directive", OP);
        store.append("run", "other", "directive", OP);
        store.withdraw("run", "other", 1, OP);
        Path ledger = keyDir.resolve("run.ledger/task.directives");
        String clean = Files.readString(ledger);
        String otherWithdraw = Files.readString(keyDir.resolve("run.ledger/other.directives")).lines()
                .filter(line -> line.startsWith("withdraw ")).findFirst().orElseThrow();

        for (String forged : List.of(
                "withdraw 1 2026-01-01T00:00:00Z [sig:" + "0".repeat(64) + "]\n",
                otherWithdraw + "\n",
                "closed 2026-01-01T00:00:00Z [sig:" + "0".repeat(64) + "]\n")) {
            Files.writeString(ledger, clean + forged);
            assertThatThrownBy(() -> store.status("run", "task"))
                    .isInstanceOf(IOException.class).hasMessageContaining("Invalid directive ledger");
        }
        Files.writeString(ledger, clean);
        assertThat(store.status("run", "task").pending()).hasSize(1);
    }

    @Test
    void concurrentWithdrawalsOfTheSameDirectiveRecordExactlyOneEntry() throws Exception {
        var store = started("run", "task");
        store.append("run", "task", "retire me", OP);
        List<Future<TaskInboxStore.WithdrawResult>> results = new ArrayList<>();
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < 16; i++) {
                results.add(pool.submit(() -> new TaskInboxStore(workspace, keyDir).withdraw("run", "task", 1, OP)));
            }
        }
        long fresh = 0;
        for (var result : results) {
            if (!result.get().alreadyWithdrawn()) fresh++;
        }
        assertThat(fresh).isEqualTo(1);
        assertThat(Files.readString(keyDir.resolve("run.ledger/task.directives")).lines()
                .filter(line -> line.startsWith("withdraw "))).hasSize(1);
        assertThat(store.status("run", "task").pending()).isEmpty();
    }

    @Test
    void concurrentWorkerAcksForDifferentDirectivesBothPersist() throws Exception {
        var store = started("run", "task");
        var first = store.append("run", "task", "first", OP);
        var second = store.append("run", "task", "second", OP);
        var status = store.status("run", "task");
        String cap = store.ackSecretFor("run", "task");
        var start = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(2)) {
            List<Future<TaskInboxStore.WorkerAck>> acks = new ArrayList<>();
            for (int seq : List.of(first.sequence(), second.sequence())) {
                acks.add(pool.submit(() -> {
                    assertThat(start.await(5, TimeUnit.SECONDS)).isTrue();
                    return TaskInboxStore.writeWorkerAck(status.inboxPath(), seq, "done " + seq, cap, AT);
                }));
            }
            start.countDown();
            for (var ack : acks) ack.get(5, TimeUnit.SECONDS);
        }
        var acked = store.status("run", "task");
        assertThat(acked.acks()).containsOnlyKeys(1, 2);
        assertThat(acked.pending()).isEmpty();
        assertThat(Files.readString(status.ackPath()).lines()).hasSize(2);
    }

    @Test
    void rejectsTraversalInEitherIdAndRefusesSymlinkedStorage() throws Exception {
        var store = new TaskInboxStore(workspace, keyDir);
        for (String id : List.of("..", "../escape", "/absolute", "a/b", "a\\b", "a..b")) {
            assertThatThrownBy(() -> store.append(id, "task", "message", OP))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("runId");
            assertThatThrownBy(() -> store.status("run", id))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("taskId");
        }
        assertThatThrownBy(() -> store.append("LATEST-RUN.txt", "task", "message", OP))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("runId");
        assertThat(workspace.resolve(".steam")).doesNotExist();
        Path outside = Files.createDirectory(workspace.resolve("elsewhere"));
        Files.createSymbolicLink(workspace.resolve(".steam"), outside);
        assertThatThrownBy(() -> store.append("run", "task", "message", OP))
                .isInstanceOf(java.io.IOException.class);
        assertThat(outside.resolve("runs")).doesNotExist();
    }

    @Test
    void externalTokenlessStatusReportsVerifiedAcksAndRepairsMissingOrStaleMirrors() throws Exception {
        var store = started("run", "task");
        var first = store.append("run", "task", "acknowledge me", OP);
        var second = store.append("run", "task", "keep me", OP);
        Path mirror = store.inboxPath("run", "task");
        TaskInboxStore.writeWorkerAck(mirror, 1, "done", store.ackSecretFor("run", "task"), AT);
        var external = new TaskInboxStore(workspace, keyDir, true);

        // A tokenless outside read gets the coordinator-verified view, including the ACK.
        var status = external.status("run", "task");
        assertThat(status.messages()).containsExactly(first, second);
        assertThat(status.acks()).containsOnlyKeys(1);
        assertThat(status.acks().get(1)).isEqualTo(new TaskInboxStore.InboxAck(1, AT.toString(), "done"));
        assertThat(status.pending()).containsExactly(second);
        assertThat(status.inboxPath()).isEqualTo(mirror);
        assertThat(external.statuses("run")).singleElement().isEqualTo(status);

        // A worker-edited (stale) mirror never changes the verified view and is repaired without a token.
        String trusted = Files.readString(mirror);
        Files.writeString(mirror, "");
        assertThat(external.status("run", "task")).isEqualTo(status);
        external.rematerializeMirror("run", "task");
        assertThat(mirror).content().isEqualTo(trusted);

        // A missing mirror is likewise rebuilt from the journal; repair never signs a new record.
        Path journal = keyDir.resolve("run.ledger/task.directives");
        String recorded = Files.readString(journal);
        Files.delete(mirror);
        assertThat(external.status("run", "task")).isEqualTo(status);
        external.rematerializeMirror("run", "task");
        assertThat(mirror).content().isEqualTo(trusted);
        assertThat(journal).content().isEqualTo(recorded);
        assertThat(store.status("run", "task")).isEqualTo(status);

        // Public status and repair also work for a run started without any operator.
        var unsigned = new TaskInboxStore(workspace, keyDir);
        unsigned.startRun("no-operator", List.of("task"));
        assertThat(external.status("no-operator", "task").messages()).isEmpty();
        assertThatThrownBy(() -> external.append("no-operator", "task", "x", OP))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("Operator authorization failed");
        assertThat(external.status("no-operator", "task").messages()).isEmpty();
    }

    @Test
    void outsideReadsFailHonestlyWithoutALiveBrokerAndAnswerBusyUnderALongLock() throws Exception {
        var store = started("run", "task");
        var sent = store.append("run", "task", "directive", OP);
        var external = new TaskInboxStore(workspace, keyDir, true);

        // Broker requests never wait indefinitely behind a long in-process lock holder.
        store.withTaskLock("run", "task", () -> {
            assertThatThrownBy(() -> external.status("run", "task"))
                    .isInstanceOf(IOException.class).hasMessageContaining("busy");
            // The busy rejection of a mutation is signed by the broker, so it reliably recorded nothing.
            assertThatThrownBy(() -> external.append("run", "task", "late", OP))
                    .isInstanceOf(IOException.class).hasMessageContaining("busy")
                    .hasMessageNotContaining("may have been recorded");
            return null;
        });
        assertThat(store.status("run", "task").messages()).containsExactly(sent);

        Path descriptor = keyDir.resolve("run.ledger").resolve(TaskInboxStore.BROKER_DESCRIPTOR);
        String published = Files.readString(descriptor);
        Files.delete(descriptor);
        for (var read : List.<org.assertj.core.api.ThrowableAssert.ThrowingCallable>of(
                () -> external.status("run", "task"),
                () -> external.statuses("run"),
                () -> external.rematerializeMirror("run", "task"))) {
            assertThatThrownBy(read).isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("has no live broker");
        }
        int unused;
        try (var socket = new java.net.ServerSocket(0, 1, java.net.InetAddress.getLoopbackAddress())) {
            unused = socket.getLocalPort();
        }
        Files.writeString(descriptor, unused + "\n");
        assertThatThrownBy(() -> external.status("run", "task"))
                .isInstanceOf(IOException.class).hasMessageContaining("not being served");
        Files.writeString(descriptor, published);
        assertThat(external.status("run", "task").pending()).containsExactly(sent);
    }

    @Test
    void requiredBrokerNeedsAnOperatorAndOptionalBrokerKeepsInProcessUse() throws Exception {
        var store = new TaskInboxStore(workspace, keyDir);
        assertThatThrownBy(() -> store.startRun("required", List.of("task"), null, true))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(workspace.resolve(".steam/runs/required")).doesNotExist();
        store.startRun("required", List.of("task"), OP, true);
        assertThat(keyDir.resolve("required.ledger").resolve(TaskInboxStore.BROKER_DESCRIPTOR)).isRegularFile();
        assertThat(new TaskInboxStore(workspace, keyDir, true).status("required", "task").messages()).isEmpty();
        store.finishRun("required");

        store.startRun("optional", List.of("task"), OP, false);
        assertThat(keyDir.resolve("optional.ledger").resolve(TaskInboxStore.BROKER_DESCRIPTOR)).isRegularFile();
        assertThat(store.append("optional", "task", "local", OP).sequence()).isEqualTo(1);
        store.finishRun("optional");
        assertThat(keyDir).isEmptyDirectory();
    }

    @Test
    void rejectsRunReuseAndRetiresInMemoryRunState() throws Exception {
        var store = started("run", "task");
        assertThat(keyDir.resolve("run.key")).doesNotExist();
        var first = store.append("run", "task", "original", OP);
        assertThatThrownBy(() -> store.startRun("run", List.of("other"), OP))
                .isInstanceOf(FileAlreadyExistsException.class);
        assertThat(store.statuses("run")).singleElement().satisfies(
                status -> assertThat(status.messages()).containsExactly(first));
        store.finishRun("run");
        assertThat(keyDir.resolve("run.ledger")).doesNotExist();
        assertThatThrownBy(() -> store.ackSecretFor("run", "task"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("run may have ended");
        assertThatThrownBy(() -> store.startRun("run", List.of("task"), OP))
                .isInstanceOf(FileAlreadyExistsException.class);
        assertThatThrownBy(() -> store.status("run", "task"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("run may have ended");
    }

    @Test
    void signaturesBindDirectiveToItsRunTaskAndText() throws Exception {
        var store = started("run", "task", "other");
        var sent = store.append("run", "task", "authentic", OP);
        Path inbox = store.inboxPath("run", "task");
        String signed = Files.readString(inbox);
        Files.writeString(inbox, signed.replace("authentic", "tampered"), StandardOpenOption.APPEND);
        Files.writeString(store.inboxPath("run", "other"), signed);
        store.startRun("other-run", List.of("task"), OP);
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

package io.speedle.steam.repl;

import static org.assertj.core.api.Assertions.assertThat;

import io.speedle.steam.agent.PromptRulesLoader;
import io.speedle.steam.orchestrator.OrchestratorEngine;
import io.speedle.steam.orchestrator.TaskInboxStore;
import io.speedle.steam.util.ConsoleUi;
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PipedReader;
import java.io.PipedWriter;
import java.io.PrintStream;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Drives one REPL through a pipe while its run step is held on latches, proving that inbox
 * commands are served on the input thread while the run is still blocked.
 */
class SteamReplMidRunInboxTest {
    private static final long WAIT_SECONDS = 10;

    @TempDir
    Path tmp;

    @TempDir
    Path configHome;

    private PrintStream originalOut;
    private String previousConfigHome;
    private final StringBuilder shown = new StringBuilder();
    private final ByteArrayOutputStream uiErr = new ByteArrayOutputStream();

    @BeforeEach
    void setUp() {
        previousConfigHome = System.setProperty("steam.config.home", configHome.toString());
        originalOut = System.out;
        System.setOut(new PrintStream(new OutputStream() {
            @Override
            public void write(int b) {
                write(new byte[] {(byte) b}, 0, 1);
            }

            @Override
            public void write(byte[] bytes, int off, int len) {
                synchronized (shown) {
                    shown.append(new String(bytes, off, len, StandardCharsets.UTF_8));
                }
            }
        }, true, StandardCharsets.UTF_8));
    }

    @AfterEach
    void tearDown() {
        System.setOut(originalOut);
        if (previousConfigHome == null) {
            System.clearProperty("steam.config.home");
        } else {
            System.setProperty("steam.config.home", previousConfigHome);
        }
    }

    @Test
    void authorizedInProcessDirectiveIsAcceptedWhileRunIsBlockedAndOutsiderIsRejected() throws Exception {
        var store = new TaskInboxStore(tmp);
        String runId = "active-run";
        String otherRun = "other-run";
        // Synthetic, test-only credentials; never real secrets.
        TaskInboxStore.OperatorCredential inProcess = TaskInboxStore.OperatorCredential.generate();
        TaskInboxStore.OperatorCredential otherOperator = TaskInboxStore.OperatorCredential.of("o".repeat(40));

        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch allowRegistration = new CountDownLatch(1);
        CountDownLatch registered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicBoolean returned = new AtomicBoolean();
        AtomicInteger runs = new AtomicInteger();
        PromptRulesLoader loader = new PromptRulesLoader(tmp.resolve("rules-home"));
        ConsoleUi ui = new ConsoleUi(new PrintStream(uiErr, true, StandardCharsets.UTF_8), false, false, false);

        SteamRepl repl = new SteamRepl(tmp, ui, loader, (goal, history, opts, onRegistered) -> {
            runs.incrementAndGet();
            entered.countDown();
            allowRegistration.await(WAIT_SECONDS, TimeUnit.SECONDS);
            store.startRun(runId, List.of("task-1"), inProcess);
            // Another run becomes latest on disk; the REPL must still address its own active run.
            store.startRun(otherRun, List.of("task-1"), otherOperator);
            onRegistered.registered(runId, inProcess);
            registered.countDown();
            release.await(WAIT_SECONDS, TimeUnit.SECONDS);
            returned.set(true);
            return new OrchestratorEngine.RunOutcome("EXECUTE", "claude", "finished " + goal, List.of(), true);
        });
        // This REPL holds no operator token; only the in-process credential of its own run can sign.
        repl.environment = name -> null;

        PipedWriter in = new PipedWriter();
        BufferedReader reader = new BufferedReader(new PipedReader(in));
        List<String> history = new ArrayList<>();
        AtomicInteger exit = new AtomicInteger(-1);
        Thread input = Thread.ofPlatform().name("repl-input-test").start(
                () -> exit.set(repl.runLines(reader, history)));
        try {
            send(in, "/run ship it\ny\n");
            assertThat(entered.await(WAIT_SECONDS, TimeUnit.SECONDS)).as("run started").isTrue();

            // Piped input: the early /tell is consumed and waits for this run's registration.
            send(in, "/tell task-1 Keep local changes\n");
            awaitShown("Waiting for the active run to register its task inbox");
            assertThat(shown()).doesNotContain("Sent directive", "retry /tell");

            allowRegistration.countDown();
            assertThat(registered.await(WAIT_SECONDS, TimeUnit.SECONDS)).as("run registered").isTrue();
            awaitShown("Sent directive #1");

            send(in, "/inbox task-1\n");
            awaitShown("Keep local changes [PENDING]");
            assertThat(shown()).contains("Run " + runId, "task-1 (1 pending)");
            assertThat(returned).as("run still blocked").isFalse();
            assertThat(release.getCount()).isEqualTo(1);

            var active = store.status(runId, "task-1");
            assertThat(active.messages()).extracting(TaskInboxStore.InboxMessage::instruction)
                    .containsExactly("Keep local changes");
            assertThat(active.pending()).hasSize(1);
            assertThat(store.status(otherRun, "task-1").messages()).as("latest run never signed").isEmpty();

            send(in, "/withdraw task-1 1\n");
            awaitShown("Withdrew directive #1 for task-1");
            assertThat(returned).as("run still blocked").isFalse();
            assertThat(store.status(runId, "task-1").pending()).isEmpty();

            // Unauthorized REPL paths in this process: no run of its own, no token or a wrong token.
            for (String token : new String[] {null, "w".repeat(40)}) {
                SteamRepl outsider = new SteamRepl(tmp, ui, loader, (goal, history2, opts, onRegistered) -> {
                    throw new AssertionError("outsider must not start a run");
                });
                outsider.environment = name -> "STEAM_INBOX_OPERATOR_TOKEN".equals(name) ? token : null;
                outsider.runLines(new BufferedReader(new StringReader(
                        "/tell task-1 Unauthorized change\n/withdraw task-1 1\n")), new ArrayList<>());
            }
            assertThat(uiErr.toString(StandardCharsets.UTF_8)).contains("Operator proof required");
            assertThat(store.status(otherRun, "task-1").messages()).isEmpty();
            assertThat(store.status(runId, "task-1").messages()).hasSize(1);
            assertThat(returned).as("run still blocked").isFalse();
            assertThat(runs.get()).isEqualTo(1);
        } finally {
            allowRegistration.countDown();
            release.countDown();
            in.close();
            input.join(TimeUnit.SECONDS.toMillis(WAIT_SECONDS));
            store.finishRun(runId);
            store.finishRun(otherRun);
        }

        assertThat(input.isAlive()).as("EOF waited for the run and returned").isFalse();
        assertThat(exit.get()).isZero();
        assertThat(returned).isTrue();
        assertThat(shown()).contains("finished ship it");
        assertThat(history).hasSize(1);
        assertThat(history.get(0)).contains("ship it").contains("finished ship it");
    }

    @Test
    void pipedInboxCommandReportsRunThatEndsWithoutInboxAndNeverAddressesAnotherRun() throws Exception {
        var store = new TaskInboxStore(tmp);
        String token = "o".repeat(40);
        // A token that would authorize the latest run on disk if the REPL ever fell back to it.
        store.startRun("other-run", List.of("task-1"), TaskInboxStore.OperatorCredential.of(token));
        CountDownLatch release = new CountDownLatch(1);
        SteamRepl repl = new SteamRepl(tmp, new ConsoleUi(new PrintStream(uiErr, true, StandardCharsets.UTF_8),
                false, false, false), new PromptRulesLoader(tmp.resolve("rules-home")),
                (goal, history, opts, onRegistered) -> {
                    release.await(WAIT_SECONDS, TimeUnit.SECONDS);
                    return new OrchestratorEngine.RunOutcome("EXECUTE", "claude", "no inbox", List.of(), true);
                });
        repl.environment = name -> "STEAM_INBOX_OPERATOR_TOKEN".equals(name) ? token : null;
        Thread input = Thread.ofPlatform().start(() -> repl.runLines(new BufferedReader(
                new StringReader("/run ship it\ny\n/tell task-1 Lost\n")), new ArrayList<>()));
        try {
            awaitShown("Waiting for the active run to register its task inbox");
            release.countDown();
            input.join(TimeUnit.SECONDS.toMillis(WAIT_SECONDS));
            assertThat(input.isAlive()).isFalse();
            assertThat(shown()).contains("ended without registering a task inbox; /tell was not applied")
                    .doesNotContain("Sent directive");
            assertThat(store.status("other-run", "task-1").messages()).isEmpty();
        } finally {
            release.countDown();
            store.finishRun("other-run");
        }
    }

    private static void send(PipedWriter in, String text) throws IOException {
        in.write(text);
        in.flush();
    }

    private void awaitShown(String text) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS);
        while (!shown().contains(text)) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("Timed out waiting for output: " + text + "\n" + shown());
            }
            Thread.sleep(10);
        }
    }

    private String shown() {
        synchronized (shown) {
            return shown.toString();
        }
    }
}

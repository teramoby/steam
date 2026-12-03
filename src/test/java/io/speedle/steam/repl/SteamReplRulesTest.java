package io.speedle.steam.repl;

import static org.assertj.core.api.Assertions.assertThat;

import io.speedle.steam.agent.PromptRulesLoader;
import io.speedle.steam.model.TeamConfig;
import io.speedle.steam.orchestrator.OrchestratorEngine;
import io.speedle.steam.orchestrator.TaskInboxStore;
import io.speedle.steam.util.ConsoleUi;
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SteamReplRulesTest {
    @TempDir
    Path tmp;

    private PrintStream originalOut;
    private final StringBuilder shown = new StringBuilder();

    @BeforeEach
    void setUp() {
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
    }

    @Test
    void rulesCommandReportsEmptyConfiguration() {
        Path configHome = tmp.resolve("config");
        PromptRulesLoader loader = new PromptRulesLoader(configHome);
        String out = drive(repl(loader), "/rules\n");

        assertThat(out)
                .contains("No rules files configured.")
                .contains("global:")
                .contains("project:")
                .contains(tmp.resolve(".steam/rules.md").toAbsolutePath().normalize().toString());
    }

    @Test
    void rulesCommandShowsAssembledSources() throws Exception {
        Path configHome = tmp.resolve("config");
        Files.createDirectories(configHome.resolve("steam"));
        Files.writeString(configHome.resolve("steam/rules.md"), "global-rule", StandardCharsets.UTF_8);
        Files.createDirectories(tmp.resolve(".steam"));
        Files.writeString(tmp.resolve(".steam/rules.md"), "project-rule", StandardCharsets.UTF_8);

        String out = drive(repl(new PromptRulesLoader(configHome)), "/rules\n");

        assertThat(out)
                .contains("Active rule sources")
                .contains("global")
                .contains("project")
                .contains("global-rule")
                .contains("project-rule")
                .contains("Effective assembled rules:");
    }

    @Test
    void helpListsRulesCommand() {
        String out = drive(repl(new PromptRulesLoader(tmp.resolve("config"))), "/help\n");
        assertThat(out).contains("/rules");
    }

    @Test
    void inboxSlashCommandsSendAndDisplayDirectivesWithoutStartingAWorker(@TempDir Path configHome) throws Exception {
        String previous = System.setProperty("steam.config.home", configHome.toString());
        try {
            var store = new TaskInboxStore(tmp);
            String runId = "test-run";
            String token = "0123456789abcdef".repeat(4);
            store.startRun(runId, java.util.List.of("task-1", "task-2"), TaskInboxStore.OperatorCredential.of(token));
            try {
                verifyInboxSlashCommands(store, runId, token);
            } finally {
                store.finishRun(runId);
            }
        } finally {
            if (previous == null) System.clearProperty("steam.config.home");
            else System.setProperty("steam.config.home", previous);
        }
    }

    private void verifyInboxSlashCommands(TaskInboxStore store, String runId, String token) throws Exception {
        var unauthRepl = repl(new PromptRulesLoader(tmp.resolve("config")));
        String denied = drive(unauthRepl, "/tell task-1 Unauthorized change\n/inbox\n");
        assertThat(denied).doesNotContain("Sent directive")
                .contains("task-1 (0 pending)", "task-2 (0 pending)");
        assertThat(store.status(runId, "task-1").pending()).isEmpty();

        // A REPL has no environment fallback: it cannot sign a run that another process started.
        var repl = repl(new PromptRulesLoader(tmp.resolve("config")));
        String out = drive(repl, "/help\n/tell task-1 Env is ignored\n/withdraw task-1 1\n/inbox\n");
        assertThat(out).contains("/tell <taskId>", "/inbox [taskId]", "--operator-token-stdin",
                "task-1 (0 pending)", "task-2 (0 pending)").doesNotContain("Sent directive", "Withdrew", token);
        assertThat(store.status(runId, "task-1").messages()).isEmpty();

        // An explicit holder of the run token (e.g. `steam tell --operator-token-stdin`) still signs.
        store.append(runId, "task-1", "Keep local changes", TaskInboxStore.OperatorCredential.of(token));
        assertThat(drive(repl, "/inbox\n/inbox task-1\n")).contains("task-1 (1 pending)", "task-2 (0 pending)",
                "Keep local changes [PENDING]");
        var status = store.status(runId, "task-1");
        assertThat(status.pending()).hasSize(1);
        TaskInboxStore.writeWorkerAck(status.inboxPath(), 1, "retained", store.ackSecretFor(runId, "task-1"));
        assertThat(drive(repl, "/inbox task-1\n")).contains("task-1 (0 pending)", "ACK", "retained")
                .doesNotContain("task-2");
        assertThat(drive(repl, "/tell typo-task Keep local changes\n/inbox typo-task\n")).doesNotContain("Sent directive");
        assertThat(status.inboxPath().resolveSibling("typo-task.inbox.md")).doesNotExist();
    }

    @Test
    void rulesCommandSanitizesTerminalControls() throws Exception {
        Path configHome = tmp.resolve("config");
        Files.createDirectories(tmp.resolve(".steam"));
        Files.writeString(tmp.resolve(".steam/rules.md"), "x\u001b[2Jy", StandardCharsets.UTF_8);

        String out = drive(repl(new PromptRulesLoader(configHome)), "/rules\n");

        assertThat(out).contains("x\\u{1B}[2Jy").doesNotContain("\u001b[2J");
    }

    private SteamRepl repl(PromptRulesLoader loader) {
        ConsoleUi ui = new ConsoleUi(new PrintStream(new ByteArrayOutputStream()), false, false, false);
        return new SteamRepl(
                tmp,
                null,
                null,
                null,
                ui,
                Set.of(),
                null,
                true,
                Duration.ofSeconds(5),
                TeamConfig.autoDefaults(),
                null,
                (goal, history, opts) -> new OrchestratorEngine.RunOutcome(
                        "EXECUTE", "claude", "finished", java.util.List.of(), true),
                loader
        );
    }

    private String drive(SteamRepl repl, String input) {
        synchronized (shown) {
            shown.setLength(0);
        }
        repl.runLines(new BufferedReader(new StringReader(input)), new ArrayList<>());
        synchronized (shown) {
            return shown.toString();
        }
    }
}

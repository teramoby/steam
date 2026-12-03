package io.speedle.steam.cli;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import io.speedle.steam.orchestrator.TaskInboxStore;
import java.io.ByteArrayInputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import picocli.CommandLine;

class TaskInboxCommandTest {
    // Synthetic, test-only operator tokens; never real secrets.
    private static final String TOKEN = "op-" + "a1".repeat(20);
    private static final String WRONG = "op-" + "b2".repeat(20);
    private static final TaskInboxStore.OperatorCredential OP = TaskInboxStore.OperatorCredential.of(TOKEN);

    @TempDir Path tempDir;
    private Path workspace;
    private String previousConfigHome;
    private Function<String, String> environment;
    private String stdin;

    @BeforeEach
    void isolateConfigHome() throws Exception {
        workspace = Files.createDirectory(tempDir.resolve("workspace"));
        previousConfigHome = System.setProperty("steam.config.home", tempDir.resolve("config").toString());
        environment = Map.of("STEAM_INBOX_OPERATOR_TOKEN", TOKEN)::get;
        stdin = "";
    }

    @AfterEach
    void restoreConfigHome() {
        if (previousConfigHome == null) System.clearProperty("steam.config.home");
        else System.setProperty("steam.config.home", previousConfigHome);
    }

    @Test
    void sendsAndListsLatestRunInTextAndExplicitRunInJson() throws Exception {
        var store = new TaskInboxStore(workspace);
        store.startRun("first-run", List.of("task-1", "task-2"), OP);
        assertThat(run("tell", "task-1", "Add", "a", "header"))
                .contains("Sent directive #1", "task-1.inbox.md");
        var status = store.status("first-run", "task-1");
        String capability = store.ackSecretFor("first-run", "task-1");
        environment = Map.of("STEAM_INBOX_ACK_SECRET", capability)::get;
        assertThat(run("ack", "--inbox", status.inboxPath().toString(), "1", "added", "\u001b[2Jheader"))
                .contains("ACKed directive #1 for task-1").doesNotContain(capability);
        assertThat(status.ackPath()).content().doesNotContain(capability).contains("added  [2Jheader");
        environment = Map.of("STEAM_INBOX_OPERATOR_TOKEN", TOKEN)::get;
        assertThat(run("inbox")).contains("Run first-run", "task-1 (0 pending)", "task-2 (0 pending)",
                "Add a header", "added  [2Jheader").doesNotContain("\u001b", capability);

        store.startRun("second-run", List.of("task-1"), OP);
        JsonNode sent = SteamCommand.JSON.readTree(run("tell", "task-1", "Also add a footer",
                "--run", "first-run", "--json"));
        assertThat(sent.path("sequence").asInt()).isEqualTo(2);
        assertThat(sent.path("inboxPath").asText()).endsWith("first-run/task-1.inbox.md");
        JsonNode inbox = SteamCommand.JSON.readTree(run("inbox", "task-1", "--run", "first-run", "--json"));
        assertThat(inbox.path("pendingCount").asInt()).isEqualTo(1);
        JsonNode task = inbox.path("tasks").get(0);
        assertThat(task.path("messages").get(1).path("instruction").asText()).isEqualTo("Also add a footer");
        assertThat(task.path("messages").get(1).path("withdrawn").asBoolean()).isFalse();
        assertThat(task.path("closed").asBoolean()).isFalse();
        assertThat(task.path("acks").get(0).path("summary").asText()).isEqualTo("added  [2Jheader");
        assertThat(run("inbox", "task-1")).contains("second-run", "0 pending").doesNotContain("footer");
    }

    @Test
    void workerAckHelperUsesOnlyTheTaskCapabilityFromItsEnvironment() throws Exception {
        var store = new TaskInboxStore(workspace);
        store.startRun("run-1", List.of("task-1", "task-2"), OP);
        run("tell", "task-1", "One");
        run("tell", "task-2", "Two");
        var task1 = store.status("run-1", "task-1");
        var task2 = store.status("run-1", "task-2");
        String cap1 = store.ackSecretFor("run-1", "task-1");

        // No capability (the operator token alone does not authorize ACKs).
        assertThat(execute(2, "ack", "--inbox", task1.inboxPath().toString(), "1", "done"))
                .contains("STEAM_INBOX_ACK_SECRET is missing or invalid");
        environment = Map.of("STEAM_INBOX_ACK_SECRET", cap1)::get;
        assertThat(execute(2, "ack", "--inbox", task1.inboxPath().toString(), "x", "done"))
                .contains("positive number");
        assertThat(execute(2, "ack", "--inbox", task1.inboxPath().toString(), "5", "done"))
                .contains("not in the task inbox");
        // task-1's capability cannot acknowledge task-2's directive.
        assertThat(run("ack", "--inbox", task2.inboxPath().toString(), "1", "wrong task")).doesNotContain(cap1);
        assertThat(store.status("run-1", "task-2").pending()).hasSize(1);
        assertThat(run("ack", "--inbox", task1.inboxPath().toString(), "1", "done")).doesNotContain(cap1);
        assertThat(store.status("run-1", "task-1").pending()).isEmpty();
        for (Path ack : List.of(task1.ackPath(), task2.ackPath())) {
            assertThat(ack).content().doesNotContain(cap1, store.ackSecretFor("run-1", "task-2"));
        }
    }

    @Test
    void tellReportsMirrorFailureCleanlyAndInboxRematerializesFromLedger() throws Exception {
        var store = new TaskInboxStore(workspace);
        store.startRun("run-1", List.of("task-1"), OP);
        Path mirror = store.status("run-1", "task-1").inboxPath();
        Files.delete(mirror);
        Files.createDirectory(mirror);
        String error = execute(1, "tell", "task-1", "Keep going");
        assertThat(error).contains("Could not deliver the directive", "recorded", "steam inbox task-1")
                .doesNotContain("\tat ", "Exception");
        assertThat(store.status("run-1", "task-1").messages()).hasSize(1);
        Files.delete(mirror);
        assertThat(run("inbox", "task-1")).contains("Keep going", "1 pending");
        assertThat(mirror).isRegularFile().content().contains("Keep going");
        assertThat(run("tell", "task-1", "Second")).contains("Sent directive #2");
    }

    @Test
    void rejectsTypoedRunsAndTasksWithoutCreatingFiles() throws Exception {
        var store = new TaskInboxStore(workspace);
        store.startRun("real-run", List.of("real-task"), OP);
        assertThat(execute(2, "tell", "real-task", "update", "--run", "typo-run"))
                .isEqualTo("Unknown inbox run: typo-run");
        assertThat(execute(2, "inbox", "real-task", "--run", "typo-run", "--json"))
                .isEqualTo("Unknown inbox run: typo-run");
        assertThat(execute(2, "tell", "typo-task", "update"))
                .isEqualTo("Unknown inbox task: typo-task (run real-run)");
        assertThat(execute(2, "inbox", "typo-task"))
                .isEqualTo("Unknown inbox task: typo-task (run real-run)");
        assertThat(execute(2, "inbox", "--withdraw", "typo-task", "1"))
                .isEqualTo("Unknown inbox task: typo-task (run real-run)");
        Path runs = workspace.resolve(".steam/runs");
        assertThat(runs.resolve("typo-run")).doesNotExist();
        assertThat(runs.resolve("real-run/typo-task.inbox.md")).doesNotExist();
        assertThat(runs.resolve("real-run/typo-task.inbox.lock")).doesNotExist();
    }

    @Test
    void signingFailsClosedWithoutOrWithWrongOperatorTokenButInspectionWorks() throws Exception {
        var store = new TaskInboxStore(workspace);
        store.startRun("run-1", List.of("task-1"), OP);

        environment = name -> null;
        assertThat(execute(2, "tell", "task-1", "unauthorized")).contains("Operator proof required");
        environment = Map.of("STEAM_INBOX_OPERATOR_TOKEN", WRONG)::get;
        String wrong = execute(2, "tell", "task-1", "unauthorized");
        assertThat(wrong).contains("Operator authorization failed").doesNotContain(WRONG, TOKEN);
        environment = Map.of("STEAM_INBOX_OPERATOR_TOKEN", "too-short")::get;
        assertThat(execute(2, "tell", "task-1", "unauthorized")).contains("Operator token must be")
                .doesNotContain("too-short");
        assertThat(store.status("run-1", "task-1").messages()).isEmpty();

        // Inspection never needs operator proof.
        environment = name -> null;
        assertThat(run("inbox", "task-1")).contains("task-1 (0 pending)");

        // A run started without a verifier cannot be signed by anyone, even with a token.
        store.startRun("unsigned-run", List.of("task-1"));
        environment = Map.of("STEAM_INBOX_OPERATOR_TOKEN", TOKEN)::get;
        assertThat(execute(2, "tell", "task-1", "x", "--run", "unsigned-run")).contains("not enabled");
    }

    @Test
    void operatorTokenCanBeSuppliedOnStdinAndIsNeverEchoed() throws Exception {
        var store = new TaskInboxStore(workspace);
        store.startRun("run-1", List.of("task-1"), OP);
        environment = name -> null;
        stdin = TOKEN + "\n";
        String out = run("tell", "--operator-token-stdin", "task-1", "From stdin");
        assertThat(out).contains("Sent directive #1").doesNotContain(TOKEN);
        stdin = WRONG + "\n";
        assertThat(execute(2, "tell", "--operator-token-stdin", "task-1", "Nope"))
                .contains("Operator authorization failed").doesNotContain(WRONG);
        stdin = "x".repeat(5000);
        assertThat(execute(2, "tell", "--operator-token-stdin", "task-1", "Nope")).contains("too long");
        assertThat(store.status("run-1", "task-1").messages()).hasSize(1);
    }

    @Test
    void withdrawIsAuthenticatedIdempotentAndVisibleInInspection() throws Exception {
        var store = new TaskInboxStore(workspace);
        store.startRun("run-1", List.of("task-1"), OP);
        run("tell", "task-1", "Unackable");
        run("tell", "task-1", "Keep");

        environment = Map.of("STEAM_INBOX_OPERATOR_TOKEN", WRONG)::get;
        assertThat(execute(2, "inbox", "--withdraw", "task-1", "1")).contains("Operator authorization failed");
        environment = Map.of("STEAM_INBOX_OPERATOR_TOKEN", TOKEN)::get;

        assertThat(run("inbox", "--withdraw", "task-1", "1")).contains("Withdrew directive #1 for task-1");
        JsonNode repeat = SteamCommand.JSON.readTree(run("inbox", "--withdraw", "task-1", "1", "--json"));
        assertThat(repeat.path("alreadyWithdrawn").asBoolean()).isTrue();
        assertThat(repeat.path("sequence").asInt()).isEqualTo(1);
        assertThat(execute(2, "inbox", "--withdraw", "task-1", "abc")).contains("positive number");
        assertThat(execute(2, "inbox", "--withdraw", "task-1", "9")).contains("Unknown directive #9");
        assertThat(execute(2, "inbox", "task-1", "--withdraw", "task-1", "1")).contains("Use either");

        assertThat(run("inbox", "task-1")).contains("task-1 (1 pending, 1 withdrawn)", "[WITHDRAWN]", "[PENDING]");
        JsonNode inbox = SteamCommand.JSON.readTree(run("inbox", "task-1", "--json"));
        JsonNode task = inbox.path("tasks").get(0);
        assertThat(task.path("pendingCount").asInt()).isEqualTo(1);
        assertThat(task.path("withdrawnCount").asInt()).isEqualTo(1);
        assertThat(task.path("messages").get(0).path("withdrawn").asBoolean()).isTrue();
        assertThat(run("tell", "task-1", "Third")).contains("Sent directive #3");
    }

    @Test
    void inboxReportsIoFailuresAsBoundedSanitizedSoftwareErrors() throws Exception {
        var store = new TaskInboxStore(workspace);
        store.startRun("run-1", List.of("task-1"), OP);
        Path ledger = tempDir.resolve("config/steam/inbox-keys/run-1.ledger/task-1.directives");
        Files.writeString(ledger, "corrupt \u001b[2J " + "x".repeat(2000) + "\n");
        String error = execute(1, "inbox", "task-1");
        assertThat(error).contains("Could not read the task inbox", "Invalid directive ledger")
                .doesNotContain("\tat ", "Exception", "\u001b", "xxxxxxxxxx".repeat(50));
        assertThat(error.length()).isLessThanOrEqualTo(400);
        assertThat(execute(1, "inbox")).contains("Could not read the task inbox");
        assertThat(execute(1, "inbox", "--withdraw", "task-1", "1")).contains("Invalid directive ledger");
    }

    private String run(String... args) {
        return execute(0, args);
    }

    private String execute(int expectedExit, String... args) {
        var output = new StringWriter();
        var errors = new StringWriter();
        var root = new SteamCommand();
        root.environment = environment;
        byte[] input = stdin.getBytes(StandardCharsets.US_ASCII);
        root.stdin = () -> new ByteArrayInputStream(input);
        var command = new CommandLine(root).setOut(new PrintWriter(output))
                .setErr(new PrintWriter(errors));
        var argv = new ArrayList<>(List.of("-C", workspace.toString()));
        argv.addAll(List.of(args));
        assertThat(command.execute(argv.toArray(String[]::new))).as(errors.toString()).isEqualTo(expectedExit);
        assertThat(output.toString() + errors).doesNotContain(TOKEN);
        if (expectedExit == 0) return output.toString();
        assertThat(output.toString()).isEmpty();
        return errors.toString().strip();
    }
}

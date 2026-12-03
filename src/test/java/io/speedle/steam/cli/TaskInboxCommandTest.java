package io.speedle.steam.cli;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import io.speedle.steam.orchestrator.TaskInboxStore;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import picocli.CommandLine;

class TaskInboxCommandTest {
    @TempDir Path tempDir;
    private Path workspace;
    private String previousConfigHome;

    @BeforeEach
    void isolateConfigHome() throws Exception {
        workspace = Files.createDirectory(tempDir.resolve("workspace"));
        previousConfigHome = System.setProperty("steam.config.home", tempDir.resolve("config").toString());
    }

    @AfterEach
    void restoreConfigHome() {
        if (previousConfigHome == null) System.clearProperty("steam.config.home");
        else System.setProperty("steam.config.home", previousConfigHome);
    }

    @Test
    void sendsAndListsLatestRunInTextAndExplicitRunInJson() throws Exception {
        var store = new TaskInboxStore(workspace);
        store.startRun("first-run", List.of("task-1", "task-2"));
        assertThat(run("tell", "task-1", "Add", "a", "header"))
                .contains("Sent directive #1", "task-1.inbox.md");
        var status = store.status("first-run", "task-1");
        String token = Pattern.compile("\\[token:([0-9a-f]{16})\\]")
                .matcher(Files.readString(status.inboxPath())).results().findFirst().orElseThrow().group(1);
        Files.writeString(status.ackPath(), "ACK 1 " + store.ackSecretFor("first-run", "task-1") + " " + token + " 2026-01-01T00:00:00Z added \u001b[2Jheader\n");
        assertThat(run("inbox")).contains("Run first-run", "task-1 (0 pending)", "task-2 (0 pending)",
                "Add a header", "ACK 2026-01-01T00:00:00Z added \\u{1B}[2Jheader").doesNotContain("\u001b");

        store.startRun("second-run", List.of("task-1"));
        JsonNode sent = SteamCommand.JSON.readTree(run("tell", "task-1", "Also add a footer",
                "--run", "first-run", "--json"));
        assertThat(sent.path("sequence").asInt()).isEqualTo(2);
        assertThat(sent.path("inboxPath").asText()).endsWith("first-run/task-1.inbox.md");
        JsonNode inbox = SteamCommand.JSON.readTree(run("inbox", "task-1", "--run", "first-run", "--json"));
        assertThat(inbox.path("pendingCount").asInt()).isEqualTo(1);
        JsonNode task = inbox.path("tasks").get(0);
        assertThat(task.path("messages").get(1).path("instruction").asText()).isEqualTo("Also add a footer");
        assertThat(task.path("acks").get(0).path("summary").asText()).isEqualTo("added \\u{1B}[2Jheader");
        assertThat(run("inbox", "task-1")).contains("second-run", "0 pending").doesNotContain("footer");
    }

    @Test
    void tellReportsMirrorFailureCleanlyAndInboxRematerializesFromLedger() throws Exception {
        var store = new TaskInboxStore(workspace);
        store.startRun("run-1", List.of("task-1"));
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
        store.startRun("real-run", List.of("real-task"));
        assertThat(execute(2, "tell", "real-task", "update", "--run", "typo-run"))
                .isEqualTo("Unknown inbox run: typo-run");
        assertThat(execute(2, "inbox", "real-task", "--run", "typo-run", "--json"))
                .isEqualTo("Unknown inbox run: typo-run");
        assertThat(execute(2, "tell", "typo-task", "update"))
                .isEqualTo("Unknown inbox task: typo-task (run real-run)");
        assertThat(execute(2, "inbox", "typo-task"))
                .isEqualTo("Unknown inbox task: typo-task (run real-run)");
        Path runs = workspace.resolve(".steam/runs");
        assertThat(runs.resolve("typo-run")).doesNotExist();
        assertThat(runs.resolve("real-run/typo-task.inbox.md")).doesNotExist();
        assertThat(runs.resolve("real-run/typo-task.inbox.lock")).doesNotExist();
    }

    private String run(String... args) {
        return execute(0, args);
    }

    private String execute(int expectedExit, String... args) {
        var output = new StringWriter();
        var errors = new StringWriter();
        var command = new CommandLine(new SteamCommand()).setOut(new PrintWriter(output))
                .setErr(new PrintWriter(errors));
        var argv = new ArrayList<>(List.of("-C", workspace.toString()));
        argv.addAll(List.of(args));
        assertThat(command.execute(argv.toArray(String[]::new))).as(errors.toString()).isEqualTo(expectedExit);
        if (expectedExit == 0) return output.toString();
        assertThat(output.toString()).isEmpty();
        return errors.toString().strip();
    }
}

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
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import picocli.CommandLine;

class TaskInboxCommandTest {
    @TempDir Path workspace;

    @Test
    void sendsAndListsLatestRunInTextAndExplicitRunInJson() throws Exception {
        var store = new TaskInboxStore(workspace);
        store.startRun("first-run", List.of("task-1", "task-2"));
        assertThat(run("tell", "task-1", "Add", "a", "header"))
                .contains("Sent directive #1", "task-1.inbox.md");
        var status = store.status("first-run", "task-1");
        Files.writeString(status.ackPath(), "ACK 1 2026-01-01T00:00:00Z added \u001b[2Jheader\n");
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

    private String run(String... args) {
        var output = new StringWriter();
        var errors = new StringWriter();
        var command = new CommandLine(new SteamCommand()).setOut(new PrintWriter(output))
                .setErr(new PrintWriter(errors));
        var argv = new ArrayList<>(List.of("-C", workspace.toString()));
        argv.addAll(List.of(args));
        assertThat(command.execute(argv.toArray(String[]::new))).as(errors.toString()).isZero();
        return output.toString();
    }
}

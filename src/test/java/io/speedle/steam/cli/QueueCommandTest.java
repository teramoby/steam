package io.speedle.steam.cli;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import picocli.CommandLine;

class QueueCommandTest {
    @TempDir Path repo;

    @Test
    void addsAndManagesReviewedBranchFromNestedDirectory() throws Exception {
        git("init", "-b", "main");
        git("-c", "user.name=Test", "-c", "user.email=test@example.test",
                "commit", "--no-gpg-sign", "--allow-empty", "-m", "initial");
        git("switch", "-c", "worker/feature");
        Files.writeString(repo.resolve("feature.txt"), "reviewed");
        git("add", "feature.txt");
        git("-c", "user.name=Test", "-c", "user.email=test@example.test",
                "commit", "--no-gpg-sign", "-m", "feature");
        git("switch", "main");

        assertTrue(invoke("list", "--json").isEmpty());
        JsonNode added = invoke("add", "worker/feature", "--base", "main", "--priority", "--summary", "Feature", "--json");
        assertEquals("worker/feature", added.get("id").asText());
        assertEquals("Feature", added.get("summary").asText());
        assertTrue(added.get("priority").asBoolean());
        assertTrue(added.get("reviewedHeadSha").asText().matches("[0-9a-f]{40,64}"));
        assertTrue(added.get("reviewedPatchId").asText().matches("[0-9a-f]{40,64}"));

        assertTrue(invoke("hold", "worker/feature", "--reason", "waiting", "--json").get("held").asBoolean());
        assertEquals("waiting", invoke("--json", "list").get(0).get("holdReason").asText());
        assertFalse(invoke("priority", "worker/feature", "--clear", "--json").get("priority").asBoolean());
        assertTrue(invoke("priority", "worker/feature", "--json").get("priority").asBoolean());
        assertFalse(invoke("release", "worker/feature", "--json").get("held").asBoolean());
        assertEquals("worker/feature", invoke("remove", "worker/feature", "--json").get("id").asText());
        assertEquals("EMPTY", invoke("run", "--json").get("status").asText());
        invoke("add", "worker/feature", "--json");
        assertEquals("MERGED", invoke("run", "--all", "--json").get(0).get("status").asText());
        assertTrue(invoke("list", "--json").isEmpty());
    }

    private JsonNode invoke(String... args) throws Exception {
        Path nested = Files.createDirectories(repo.resolve("nested"));
        var root = new CommandLine(new SteamCommand(), new CommandLine.IFactory() {
            @Override
            public <K> K create(Class<K> type) throws Exception {
                if (type == QueueCommand.class) return type.cast(new QueueCommand(nested));
                return CommandLine.defaultFactory().create(type);
            }
        });
        assertTrue(root.getSubcommands().containsKey("queue"));
        var out = new StringWriter();
        var err = new StringWriter();
        root.setOut(new PrintWriter(out)).setErr(new PrintWriter(err));
        var argv = new ArrayList<>(List.of("queue"));
        argv.addAll(List.of(args));
        assertEquals(0, root.execute(argv.toArray(String[]::new)), err.toString());
        return SteamCommand.JSON.readTree(out.toString());
    }

    private void git(String... args) throws Exception {
        var argv = new ArrayList<>(List.of("git"));
        argv.addAll(List.of(args));
        var process = new ProcessBuilder(argv).directory(repo.toFile()).redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertEquals(0, process.waitFor(), output);
    }
}

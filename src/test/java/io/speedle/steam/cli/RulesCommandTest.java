package io.speedle.steam.cli;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import picocli.CommandLine;

class RulesCommandTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    @TempDir
    Path tempDir;

    private Path workspace;
    private Path isolatedHome;
    private String originalUserHome;

    @BeforeEach
    void setUp() throws Exception {
        workspace = Files.createDirectories(tempDir.resolve("workspace"));
        isolatedHome = Files.createDirectories(tempDir.resolve("home"));
        originalUserHome = System.getProperty("user.home");
        System.setProperty("user.home", isolatedHome.toString());
    }

    @AfterEach
    void tearDown() {
        if (originalUserHome != null) {
            System.setProperty("user.home", originalUserHome);
        } else {
            System.clearProperty("user.home");
        }
    }

    @Test
    void textOutputReportsMissingRules() {
        CliResult result = execute("rules", "-C", workspace.toString());

        assertThat(result.exitCode()).isZero();
        assertThat(result.stdout())
                .contains("No rules files configured.")
                .contains("global:")
                .contains("project:")
                .contains(workspace.resolve(".steam/rules.md").toString());
    }

    @Test
    void textAndJsonShowLayeredRules() throws Exception {
        Path global = isolatedHome.resolve(".config/steam/rules.md");
        Files.createDirectories(global.getParent());
        Files.writeString(global, "prefer-assertj", StandardCharsets.UTF_8);
        Path project = workspace.resolve(".steam/rules.md");
        Files.createDirectories(project.getParent());
        Files.writeString(project, "no-force-push", StandardCharsets.UTF_8);

        CliResult text = execute("rules", "-C", workspace.toString());
        assertThat(text.exitCode()).isZero();
        assertThat(text.stdout())
                .contains("Active rule sources")
                .contains("global")
                .contains("project")
                .contains("prefer-assertj")
                .contains("no-force-push")
                .contains("Effective assembled rules:");

        CliResult jsonResult = execute("rules", "-C", workspace.toString(), "--json");
        assertThat(jsonResult.exitCode()).isZero();
        JsonNode json = JSON.readTree(jsonResult.stdout());
        assertThat(json.path("truncated").asBoolean()).isFalse();
        assertThat(json.path("sources")).hasSize(2);
        assertThat(json.path("sources").get(0).path("scope").asText()).isEqualTo("global");
        assertThat(json.path("sources").get(1).path("scope").asText()).isEqualTo("project");
        assertThat(json.path("combinedText").asText())
                .contains("prefer-assertj")
                .contains("no-force-push");
        assertThat(json.path("projectPath").asText())
                .isEqualTo(workspace.resolve(".steam/rules.md").toAbsolutePath().normalize().toString());
    }

    private static CliResult execute(String... args) {
        ByteArrayOutputStream outBuf = new ByteArrayOutputStream();
        ByteArrayOutputStream errBuf = new ByteArrayOutputStream();
        PrintStream origOut = System.out;
        PrintStream origErr = System.err;
        try {
            System.setOut(new PrintStream(outBuf, true, StandardCharsets.UTF_8));
            System.setErr(new PrintStream(errBuf, true, StandardCharsets.UTF_8));
            int exitCode = new CommandLine(new SteamCommand()).execute(args);
            return new CliResult(
                    exitCode,
                    outBuf.toString(StandardCharsets.UTF_8),
                    errBuf.toString(StandardCharsets.UTF_8)
            );
        } finally {
            System.setOut(origOut);
            System.setErr(origErr);
        }
    }

    private record CliResult(int exitCode, String stdout, String stderr) {}
}

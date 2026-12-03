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
    private static final String CONFIG_HOME_PROPERTY = "steam.config.home";

    @TempDir
    Path tempDir;

    private Path workspace;
    private Path isolatedConfigHome;
    private String originalConfigHome;

    @BeforeEach
    void setUp() throws Exception {
        workspace = Files.createDirectories(tempDir.resolve("workspace"));
        isolatedConfigHome = Files.createDirectories(tempDir.resolve("xdg"));
        originalConfigHome = System.getProperty(CONFIG_HOME_PROPERTY);
        System.setProperty(CONFIG_HOME_PROPERTY, isolatedConfigHome.toString());
    }

    @AfterEach
    void tearDown() {
        if (originalConfigHome != null) {
            System.setProperty(CONFIG_HOME_PROPERTY, originalConfigHome);
        } else {
            System.clearProperty(CONFIG_HOME_PROPERTY);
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
        Path global = isolatedConfigHome.resolve("steam/rules.md");
        Files.createDirectories(global.getParent());
        Files.writeString(global, "prefer-assertj", StandardCharsets.UTF_8);
        Path project = workspace.resolve(".steam/rules.md");
        Files.createDirectories(project.getParent());
        Files.writeString(project, "no-force-push", StandardCharsets.UTF_8);

        CliResult text = execute("rules", "-C", workspace.toString());
        assertThat(text.exitCode()).as("stderr: %s", text.stderr()).isZero();
        assertThat(text.stdout())
                .contains("Active rule sources")
                .contains("global")
                .contains("project")
                .contains("prefer-assertj")
                .contains("no-force-push")
                .contains("Effective assembled rules:");

        CliResult jsonResult = execute("rules", "-C", workspace.toString(), "--json");
        assertThat(jsonResult.exitCode()).as("stderr: %s", jsonResult.stderr()).isZero();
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
        assertThat(json.path("globalPath").asText())
                .isEqualTo(global.toAbsolutePath().normalize().toString());
    }

    @Test
    void textOutputSanitizesTerminalControlSequences() throws Exception {
        Path project = workspace.resolve(".steam/rules.md");
        Files.createDirectories(project.getParent());
        Files.writeString(project, "safe\u001b[31mALERT\u001b[0m\n", StandardCharsets.UTF_8);

        CliResult text = execute("rules", "-C", workspace.toString());
        assertThat(text.exitCode()).isZero();
        assertThat(text.stdout())
                .contains("safe\\u{1B}[31mALERT\\u{1B}[0m")
                .doesNotContain("\u001b[31m");
    }

    @Test
    void textOutputSanitizesRuleSourcePaths() throws Exception {
        Path nastyDir = workspace.resolve("nasty\u001b[2Jdir");
        Path project = nastyDir.resolve(".steam/rules.md");
        Files.createDirectories(project.getParent());
        Files.writeString(project, "body", StandardCharsets.UTF_8);

        CliResult text = execute("rules", "-C", nastyDir.toString());
        assertThat(text.exitCode()).isZero();
        assertThat(text.stdout())
                .contains("Active rule sources")
                .contains("\\u{1B}[2J")
                .doesNotContain("\u001b[2J");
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

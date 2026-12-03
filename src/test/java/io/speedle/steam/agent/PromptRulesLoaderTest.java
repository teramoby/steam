package io.speedle.steam.agent;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class PromptRulesLoaderTest {
    @TempDir
    Path tempDir;

    @Test
    void loadsGlobalOnlyWithDeterministicAssembly() throws Exception {
        Path configHome = tempDir.resolve("config");
        Path workspace = Files.createDirectories(tempDir.resolve("ws"));
        write(configHome.resolve("steam/rules.md"), "Always prefer AssertJ.");

        PromptRulesLoader.LoadedRules loaded = new PromptRulesLoader(configHome).load(workspace);

        assertThat(loaded.sources()).hasSize(1);
        assertThat(loaded.sources().getFirst().scope()).isEqualTo(PromptRulesLoader.SCOPE_GLOBAL);
        assertThat(loaded.sources().getFirst().truncated()).isFalse();
        assertThat(loaded.combinedText()).isEqualTo("GLOBAL RULES:\nAlways prefer AssertJ.");
        assertThat(loaded.truncated()).isFalse();
        assertThat(loaded.isEmpty()).isFalse();
    }

    @Test
    void loadsProjectOnly() throws Exception {
        Path configHome = tempDir.resolve("config");
        Path workspace = Files.createDirectories(tempDir.resolve("ws"));
        write(workspace.resolve(".steam/rules.md"), "Keep worker prompts bilingual-aware.");

        PromptRulesLoader.LoadedRules loaded = new PromptRulesLoader(configHome).load(workspace);

        assertThat(loaded.sources()).hasSize(1);
        assertThat(loaded.sources().getFirst().scope()).isEqualTo(PromptRulesLoader.SCOPE_PROJECT);
        assertThat(loaded.combinedText()).isEqualTo("PROJECT RULES:\nKeep worker prompts bilingual-aware.");
    }

    @Test
    void globalThenProjectPrecedence() throws Exception {
        Path configHome = tempDir.resolve("config");
        Path workspace = Files.createDirectories(tempDir.resolve("ws"));
        write(configHome.resolve("steam/rules.md"), "GLOBAL_BODY");
        write(workspace.resolve(".steam/rules.md"), "PROJECT_BODY");

        PromptRulesLoader.LoadedRules loaded = new PromptRulesLoader(configHome).load(workspace);

        assertThat(loaded.sources()).extracting(PromptRulesLoader.RuleSource::scope)
                .containsExactly(PromptRulesLoader.SCOPE_GLOBAL, PromptRulesLoader.SCOPE_PROJECT);
        assertThat(loaded.combinedText()).isEqualTo("""
                GLOBAL RULES:
                GLOBAL_BODY

                PROJECT RULES:
                PROJECT_BODY""".stripIndent().trim());
        int globalIdx = loaded.combinedText().indexOf("GLOBAL_BODY");
        int projectIdx = loaded.combinedText().indexOf("PROJECT_BODY");
        assertThat(globalIdx).isGreaterThanOrEqualTo(0);
        assertThat(projectIdx).isGreaterThan(globalIdx);
    }

    @Test
    void missingAndBlankFilesAreNoOps() throws Exception {
        Path configHome = tempDir.resolve("config");
        Path workspace = Files.createDirectories(tempDir.resolve("ws"));
        Files.createDirectories(configHome.resolve("steam"));
        write(configHome.resolve("steam/rules.md"), "   \n\t  ");
        Files.createDirectories(workspace.resolve(".steam"));
        write(workspace.resolve(".steam/rules.md"), "");

        PromptRulesLoader.LoadedRules loaded = new PromptRulesLoader(configHome).load(workspace);

        assertThat(loaded.sources()).isEmpty();
        assertThat(loaded.combinedText()).isEmpty();
        assertThat(loaded.isEmpty()).isTrue();
        assertThat(loaded.truncated()).isFalse();
    }

    @Test
    void truncatesToConfiguredBoundWithMarker() throws Exception {
        Path configHome = tempDir.resolve("config");
        Path workspace = Files.createDirectories(tempDir.resolve("ws"));
        write(configHome.resolve("steam/rules.md"), "ABCDEFGHIJKLMNOPQRSTUVWXYZ");

        // GLOBAL RULES:\n (14) + keep a few body chars + "...[truncated]" (13).
        PromptRulesLoader.LoadedRules loaded = new PromptRulesLoader(configHome, 32).load(workspace);

        assertThat(loaded.truncated()).isTrue();
        assertThat(loaded.sources()).hasSize(1);
        assertThat(loaded.sources().getFirst().truncated()).isTrue();
        assertThat(loaded.combinedText()).contains(PromptRulesLoader.TRUNCATION_MARKER);
        assertThat(loaded.combinedText().length()).isLessThanOrEqualTo(32);
        assertThat(loaded.combinedText()).startsWith("GLOBAL RULES:\n");
        assertThat(loaded.combinedText()).contains("ABC");
    }

    @Test
    void truncatesProjectWhenGlobalConsumesBudget() throws Exception {
        Path configHome = tempDir.resolve("config");
        Path workspace = Files.createDirectories(tempDir.resolve("ws"));
        write(configHome.resolve("steam/rules.md"), "GLOBAL_RULE_CONTENT");
        write(workspace.resolve(".steam/rules.md"), "PROJECT_SHOULD_SHRINK_A_LOT");

        // Leave room for the project header plus a short truncated body with marker.
        PromptRulesLoader.LoadedRules loaded = new PromptRulesLoader(configHome, 70).load(workspace);

        assertThat(loaded.sources()).hasSize(2);
        assertThat(loaded.sources().get(0).scope()).isEqualTo(PromptRulesLoader.SCOPE_GLOBAL);
        assertThat(loaded.sources().get(0).truncated()).isFalse();
        assertThat(loaded.sources().get(1).scope()).isEqualTo(PromptRulesLoader.SCOPE_PROJECT);
        assertThat(loaded.sources().get(1).truncated()).isTrue();
        assertThat(loaded.truncated()).isTrue();
        assertThat(loaded.combinedText()).contains("GLOBAL_RULE_CONTENT");
        assertThat(loaded.combinedText()).contains("PROJECT RULES:");
        assertThat(loaded.combinedText()).contains(PromptRulesLoader.TRUNCATION_MARKER);
        assertThat(loaded.combinedText().length()).isLessThanOrEqualTo(70);
    }

    @Test
    void doesNotExpandEnvironmentVariablesOrInterpolateSecrets() throws Exception {
        Path configHome = tempDir.resolve("config");
        Path workspace = Files.createDirectories(tempDir.resolve("ws"));
        write(configHome.resolve("steam/rules.md"),
                "Use path $HOME and key=${DEEPSEEK_API_KEY} literally.");

        PromptRulesLoader.LoadedRules loaded = new PromptRulesLoader(configHome).load(workspace);

        assertThat(loaded.combinedText())
                .contains("$HOME")
                .contains("${DEEPSEEK_API_KEY}")
                .doesNotContain(System.getProperty("user.home", "___missing___"));
    }

    @Test
    void unreadableFileIsSkipped() throws Exception {
        Path configHome = tempDir.resolve("config");
        Path workspace = Files.createDirectories(tempDir.resolve("ws"));
        Path global = configHome.resolve("steam/rules.md");
        Files.createDirectories(global.getParent());
        // Directory named rules.md is not a regular file → skipped.
        Files.createDirectory(global);
        write(workspace.resolve(".steam/rules.md"), "project-only");

        PromptRulesLoader.LoadedRules loaded = new PromptRulesLoader(configHome).load(workspace);

        assertThat(loaded.sources()).hasSize(1);
        assertThat(loaded.sources().getFirst().scope()).isEqualTo(PromptRulesLoader.SCOPE_PROJECT);
        assertThat(loaded.combinedText()).contains("project-only");
    }

    private static void write(Path path, String content) throws Exception {
        Files.createDirectories(path.getParent());
        Files.writeString(path, content, StandardCharsets.UTF_8);
    }
}

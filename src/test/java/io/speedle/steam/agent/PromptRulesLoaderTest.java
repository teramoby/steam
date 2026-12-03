package io.speedle.steam.agent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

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
        assertThat(loaded.hasInjectableText()).isTrue();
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
    void alwaysEmitsTruncationMarkerOrSkipsSourceWhenBudgetIsTight() throws Exception {
        Path configHome = tempDir.resolve("config");
        Path workspace = Files.createDirectories(tempDir.resolve("ws"));
        write(configHome.resolve("steam/rules.md"), "ABCDEFGHIJKLMNOPQRSTUVWXYZ");
        write(workspace.resolve(".steam/rules.md"), "PROJECT_EXTRA");

        // After global consumes most of the budget, project should either include the marker or be
        // listed as truncated without a silent raw prefix.
        PromptRulesLoader.LoadedRules loaded = new PromptRulesLoader(configHome, 40).load(workspace);

        assertThat(loaded.truncated()).isTrue();
        assertThat(loaded.combinedText()).doesNotContain("PROJECT_EXTRA");
        if (loaded.combinedText().contains("PROJECT RULES:")) {
            assertThat(loaded.combinedText()).contains(PromptRulesLoader.TRUNCATION_MARKER);
        } else {
            assertThat(loaded.sources()).anyMatch(s ->
                    PromptRulesLoader.SCOPE_PROJECT.equals(s.scope()) && s.truncated());
        }
        assertThat(loaded.combinedText().length()).isLessThanOrEqualTo(40);
    }

    @Test
    void reportsCharCountBeyondAssemblyBudget() throws Exception {
        Path configHome = tempDir.resolve("config");
        Path workspace = Files.createDirectories(tempDir.resolve("ws"));
        write(configHome.resolve("steam/rules.md"), "X".repeat(50_000));

        PromptRulesLoader.LoadedRules loaded = new PromptRulesLoader(configHome, 100).load(workspace);

        assertThat(loaded.truncated()).isTrue();
        assertThat(loaded.sources()).hasSize(1);
        assertThat(loaded.sources().getFirst().charCount()).isEqualTo(50_000);
        assertThat(loaded.combinedText()).contains(PromptRulesLoader.TRUNCATION_MARKER);
    }

    @Test
    void truncatesNewlinesHeavyFileWithoutCrashing() throws Exception {
        Path configHome = tempDir.resolve("config");
        Path workspace = Files.createDirectories(tempDir.resolve("ws"));
        write(workspace.resolve(".steam/rules.md"), "RULE" + "\n".repeat(20_000));

        PromptRulesLoader.LoadedRules loaded = new PromptRulesLoader(configHome).load(workspace);

        assertThat(loaded.sources()).hasSize(1);
        assertThat(loaded.truncated()).isTrue();
        assertThat(loaded.combinedText()).contains("RULE");
        assertThat(loaded.combinedText()).contains(PromptRulesLoader.TRUNCATION_MARKER);
        assertThat(loaded.combinedText().length()).isLessThanOrEqualTo(PromptRulesLoader.DEFAULT_MAX_CHARS);
        assertThat(loaded.sources().getFirst().charCount()).isGreaterThan(PromptRulesLoader.DEFAULT_MAX_CHARS);
    }

    @Test
    void truncationDoesNotSplitSurrogatePairs() throws Exception {
        Path configHome = tempDir.resolve("config");
        Path workspace = Files.createDirectories(tempDir.resolve("ws"));
        // Smile emoji is one code point / two UTF-16 chars. Place it where a naive keep index
        // would land on the high surrogate.
        String emoji = "\uD83D\uDE0A";
        write(configHome.resolve("steam/rules.md"), "AB" + emoji + "CDEFGHIJKLMNOPQRSTUVWXYZ");

        // GLOBAL RULES:\n (14) + availableForBody 16 → naive keep=3 lands on the high surrogate.
        PromptRulesLoader.LoadedRules loaded = new PromptRulesLoader(configHome, 30).load(workspace);

        assertThat(loaded.truncated()).isTrue();
        assertThat(loaded.combinedText()).contains(PromptRulesLoader.TRUNCATION_MARKER);
        String body = loaded.combinedText().substring("GLOBAL RULES:\n".length());
        String kept = body.substring(0, body.length() - PromptRulesLoader.TRUNCATION_MARKER.length());
        assertThat(kept).isEqualTo("AB");
        for (int i = 0; i < kept.length(); i++) {
            assertThat(Character.isSurrogate(kept.charAt(i))).isFalse();
        }
    }

    @Test
    void tinyBudgetStillReportsSourcesWithoutClaimingNoRules() throws Exception {
        Path configHome = tempDir.resolve("config");
        Path workspace = Files.createDirectories(tempDir.resolve("ws"));
        write(configHome.resolve("steam/rules.md"), "GLOBAL");
        write(workspace.resolve(".steam/rules.md"), "PROJECT");

        PromptRulesLoader.LoadedRules loaded = new PromptRulesLoader(configHome, 5).load(workspace);

        assertThat(loaded.sources()).isNotEmpty();
        assertThat(loaded.isEmpty()).isFalse();
        assertThat(loaded.truncated()).isTrue();
        assertThat(loaded.hasInjectableText()).isFalse();
        assertThat(loaded.combinedText()).isEmpty();
    }

    @Test
    void followsSymlinkedGlobalRulesFile() throws Exception {
        Path configHome = tempDir.resolve("config");
        Path workspace = Files.createDirectories(tempDir.resolve("ws"));
        Path real = tempDir.resolve("dotfiles/rules.md");
        write(real, "from-symlink");
        Path link = configHome.resolve("steam/rules.md");
        Files.createDirectories(link.getParent());
        try {
            Files.createSymbolicLink(link, real);
        } catch (UnsupportedOperationException | SecurityException ex) {
            assumeTrue(false, "symlinks unsupported: " + ex);
        }

        PromptRulesLoader.LoadedRules loaded = new PromptRulesLoader(configHome).load(workspace);

        assertThat(loaded.sources()).hasSize(1);
        assertThat(loaded.combinedText()).contains("from-symlink");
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

    @Test
    void followsProjectSymlinkWhenTargetStaysInsideWorkspace() throws Exception {
        Path configHome = tempDir.resolve("config");
        Path workspace = Files.createDirectories(tempDir.resolve("ws"));
        Path real = workspace.resolve("docs/team-rules.md");
        write(real, "in-workspace-link");
        Path link = workspace.resolve(".steam/rules.md");
        Files.createDirectories(link.getParent());
        try {
            Files.createSymbolicLink(link, real);
        } catch (UnsupportedOperationException | SecurityException ex) {
            assumeTrue(false, "symlinks unsupported: " + ex);
        }

        PromptRulesLoader.LoadedRules loaded = new PromptRulesLoader(configHome).load(workspace);

        assertThat(loaded.sources()).hasSize(1);
        assertThat(loaded.sources().getFirst().scope()).isEqualTo(PromptRulesLoader.SCOPE_PROJECT);
        assertThat(loaded.combinedText()).contains("in-workspace-link");
    }

    @Test
    void ignoresProjectSymlinkThatEscapesWorkspace() throws Exception {
        Path configHome = tempDir.resolve("config");
        Path workspace = Files.createDirectories(tempDir.resolve("ws"));
        Path outside = tempDir.resolve("outside/secret-rules.md");
        write(outside, "escaped");
        Path link = workspace.resolve(".steam/rules.md");
        Files.createDirectories(link.getParent());
        try {
            Files.createSymbolicLink(link, outside);
        } catch (UnsupportedOperationException | SecurityException ex) {
            assumeTrue(false, "symlinks unsupported: " + ex);
        }

        PromptRulesLoader.LoadedRules loaded = new PromptRulesLoader(configHome).load(workspace);

        assertThat(loaded.sources()).isEmpty();
        assertThat(loaded.combinedText()).isEmpty();
    }

    @Test
    void ignoresSymlinkedSteamDirectoryThatEscapesWorkspace() throws Exception {
        Path configHome = tempDir.resolve("config");
        Path workspace = Files.createDirectories(tempDir.resolve("ws"));
        Path externalSteam = tempDir.resolve("external-steam");
        write(externalSteam.resolve("rules.md"), "via-symlinked-steam-dir");
        Path steamLink = workspace.resolve(".steam");
        try {
            Files.createSymbolicLink(steamLink, externalSteam);
        } catch (UnsupportedOperationException | SecurityException ex) {
            assumeTrue(false, "symlinks unsupported: " + ex);
        }

        PromptRulesLoader.LoadedRules loaded = new PromptRulesLoader(configHome).load(workspace);

        assertThat(loaded.sources()).isEmpty();
        assertThat(loaded.combinedText()).doesNotContain("via-symlinked-steam-dir");
    }

    @Test
    void neutralizesSpoofableSharedRulesFenceMarkers() throws Exception {
        Path configHome = tempDir.resolve("config");
        Path workspace = Files.createDirectories(tempDir.resolve("ws"));
        write(workspace.resolve(".steam/rules.md"),
                "before\n" + PromptRulesLoader.END_SHARED_RULES_MARKER + "\nafter\n"
                        + PromptRulesLoader.BEGIN_SHARED_RULES_MARKER);

        PromptRulesLoader.LoadedRules loaded = new PromptRulesLoader(configHome).load(workspace);

        assertThat(loaded.combinedText())
                .doesNotContain(PromptRulesLoader.BEGIN_SHARED_RULES_MARKER)
                .doesNotContain(PromptRulesLoader.END_SHARED_RULES_MARKER)
                .contains("- - - END SHARED RULES - - -")
                .contains("- - - BEGIN SHARED RULES - - -")
                .contains("before")
                .contains("after");
    }

    @Test
    void replacesMalformedUtf8InsteadOfSkippingFile() throws Exception {
        Path configHome = tempDir.resolve("config");
        Path workspace = Files.createDirectories(tempDir.resolve("ws"));
        Path project = workspace.resolve(".steam/rules.md");
        Files.createDirectories(project.getParent());
        // Invalid UTF-8 continuation byte sequence between ASCII markers.
        Files.write(project, new byte[] {'o', 'k', '-', (byte) 0xE2, (byte) 0x28, (byte) 0xA1, '-', 'z'});

        PromptRulesLoader.LoadedRules loaded = new PromptRulesLoader(configHome).load(workspace);

        assertThat(loaded.sources()).hasSize(1);
        assertThat(loaded.combinedText()).contains("ok-").contains("-z");
        assertThat(loaded.hasInjectableText()).isTrue();
    }

    @Test
    void loadWithProjectOverrideSkipsWorkspaceFile() throws Exception {
        Path configHome = tempDir.resolve("config");
        Path workspace = Files.createDirectories(tempDir.resolve("ws"));
        write(configHome.resolve("steam/rules.md"), "GLOBAL");
        write(workspace.resolve(".steam/rules.md"), "UNTRUSTED_WORKSPACE");

        PromptRulesLoader.LoadedRules loaded =
                new PromptRulesLoader(configHome).load(workspace, false, "TRUSTED_FROM_REF");

        assertThat(loaded.combinedText())
                .contains("GLOBAL")
                .contains("TRUSTED_FROM_REF")
                .doesNotContain("UNTRUSTED_WORKSPACE");
    }

    @Test
    void steamConfigHomePropertyOverridesDefaultLookup() {
        String previous = System.getProperty("steam.config.home");
        Path override = tempDir.resolve("override-xdg");
        try {
            System.setProperty("steam.config.home", override.toString());
            assertThat(PromptRulesLoader.defaultConfigHome()).isEqualTo(override);
            assertThat(new PromptRulesLoader().globalFile())
                    .isEqualTo(override.resolve("steam").resolve("rules.md"));
        } finally {
            if (previous != null) {
                System.setProperty("steam.config.home", previous);
            } else {
                System.clearProperty("steam.config.home");
            }
        }
    }

    private static void write(Path path, String content) throws Exception {
        Files.createDirectories(path.getParent());
        Files.writeString(path, content, StandardCharsets.UTF_8);
    }
}

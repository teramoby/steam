package io.speedle.steam.agent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.speedle.steam.model.AgentSpec;
import io.speedle.steam.model.ExecutionResult;
import io.speedle.steam.model.ModelOptions;
import io.speedle.steam.model.TaskPhase;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ProviderArgumentsTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(10);
    private static final String RECORDER_SCRIPT = """
            #!/bin/sh
            for arg in "$@"; do
              printf 'ARG:%s\n' "$arg"
            done
            printf 'STDIN_BEGIN\n'
            cat
            printf '\nSTDIN_END\n'
            """;

    @TempDir
    Path tempDir;

    private Path binDir;
    private Path workDir;
    private AgentRegistry registry;
    private CliRunner runner;

    @BeforeEach
    void setUp() throws IOException {
        binDir = Files.createDirectories(tempDir.resolve("bin"));
        workDir = Files.createDirectories(tempDir.resolve("work"));
        List<AgentSpec> defaults = BuiltInAgents.defaults();
        for (AgentSpec spec : defaults) {
            installRecorder(spec.executable());
        }
        CooldownStore store = new CooldownStore(tempDir.resolve("cooldowns.json"));
        registry = new AgentRegistry(store, defaults, List.of(binDir));
        runner = new CliRunner(registry);
    }

    private void installRecorder(String executable) throws IOException {
        Path script = binDir.resolve(executable);
        if (!Files.exists(script)) {
            Files.writeString(script, RECORDER_SCRIPT, StandardCharsets.UTF_8);
            assertThat(script.toFile().setExecutable(true, false)).isTrue();
        }
    }

    private AgentSpec spec(String id) {
        return registry.findSpec(id)
                .orElseThrow(() -> new AssertionError("Missing built-in spec: " + id));
    }

    private RecordedInvocation run(AgentSpec spec, String prompt, ModelOptions options) {
        ExecutionResult result = runner.executeConfigured(
                spec, TaskPhase.PLAN, prompt, workDir, false, options, TIMEOUT, null);
        assertThat(result.isSuccess()).as("stderr=%s", result.stderr()).isTrue();
        return parse(result.stdout());
    }

    private static RecordedInvocation parse(String stdout) {
        List<String> args = new ArrayList<>();
        StringBuilder stdin = new StringBuilder();
        boolean inStdin = false;
        for (String line : stdout.split("\r?\n", -1)) {
            if ("STDIN_BEGIN".equals(line)) {
                inStdin = true;
            } else if ("STDIN_END".equals(line)) {
                inStdin = false;
            } else if (inStdin) {
                if (!stdin.isEmpty()) {
                    stdin.append('\n');
                }
                stdin.append(line);
            } else if (line.startsWith("ARG:")) {
                args.add(line.substring(4));
            }
        }
        return new RecordedInvocation(List.copyOf(args), stdin.toString());
    }

    private record RecordedInvocation(List<String> args, String stdin) {}

    @Test
    void codexPlacesModelAndReasoningEffortAfterExecAndPipesPromptViaStdin() {
        AgentSpec codex = spec("codex");
        RecordedInvocation inv = run(codex, "plan codex task", new ModelOptions("gpt-5.4", "xhigh"));

        List<String> expected = new ArrayList<>();
        expected.add("exec");
        expected.add("-m");
        expected.add("gpt-5.4");
        expected.add("-c");
        expected.add("model_reasoning_effort=\"xhigh\"");
        expected.addAll(codex.readOnlyArgs().subList(1, codex.readOnlyArgs().size()));

        assertThat(inv.args()).containsExactlyElementsOf(expected);
        assertThat(inv.stdin()).isEqualTo("plan codex task");
    }

    @Test
    void agyPassesModelEffortAndSubstitutesPositionalPromptWithoutStdin() {
        AgentSpec agy = spec("agy");
        RecordedInvocation inv = run(agy, "analyze repo", new ModelOptions("gemini-2.5-pro", "high"));

        assertThat(inv.args()).containsExactly(
                "--model", "gemini-2.5-pro", "--effort", "high", "--sandbox", "--print", "analyze repo");
        assertThat(inv.stdin()).isEmpty();
    }

    @Test
    void kiroPlacesModelAndEffortAfterChatBeforeOriginalFlags() {
        AgentSpec kiro = spec("kiro");
        RecordedInvocation inv = run(kiro, "review diff", new ModelOptions("claude-sonnet-4", "high"));

        List<String> expected = new ArrayList<>();
        expected.add("chat");
        expected.add("--model");
        expected.add("claude-sonnet-4");
        expected.add("--effort");
        expected.add("high");
        expected.addAll(kiro.readOnlyArgs().subList(1, kiro.readOnlyArgs().size()));

        assertThat(inv.args()).containsExactlyElementsOf(expected);
        assertThat(inv.stdin()).isEqualTo("review diff");
    }

    @Test
    void claudePassesModelAndEffortBeforeTemplateArgs() {
        AgentSpec claude = spec("claude");
        RecordedInvocation inv = run(claude, "summarize", new ModelOptions("claude-opus-4-6", "max"));

        List<String> expected = new ArrayList<>();
        expected.add("--model");
        expected.add("claude-opus-4-6");
        expected.add("--effort");
        expected.add("max");
        expected.addAll(claude.readOnlyArgs());

        assertThat(inv.args()).containsExactlyElementsOf(expected);
        assertThat(inv.stdin()).isEqualTo("summarize");
    }

    @Test
    void geminiAllowsModelFlagAndRejectsExplicitEffort() {
        AgentSpec gemini = spec("gemini");
        RecordedInvocation inv = run(gemini, "explain", new ModelOptions("gemini-2.5-pro", null));

        List<String> expected = new ArrayList<>();
        expected.add("-m");
        expected.add("gemini-2.5-pro");
        expected.addAll(gemini.readOnlyArgs());

        assertThat(inv.args()).containsExactlyElementsOf(expected);

        assertThatThrownBy(() -> runner.executeConfigured(
                gemini, TaskPhase.PLAN, "explain", workDir, false,
                new ModelOptions("gemini-2.5-pro", "high"), TIMEOUT, null))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void cursorFormatsEffortBracketAndMergesExistingContextModifier() {
        AgentSpec cursor = spec("cursor");

        RecordedInvocation plain = run(cursor, "p1", new ModelOptions("claude-4-sonnet", "high"));
        assertThat(plain.args()).startsWith("--model", "claude-4-sonnet[effort=high]");

        RecordedInvocation merged = run(cursor, "p2", new ModelOptions("claude-4-sonnet[context=1m]", "high"));
        assertThat(merged.args()).startsWith("--model", "claude-4-sonnet[context=1m,effort=high]");
    }

    @Test
    void cursorRejectsConflictingEffortAndModelLessEffort() {
        AgentSpec cursor = spec("cursor");

        assertThatThrownBy(() -> runner.executeConfigured(
                cursor, TaskPhase.PLAN, "p", workDir, false,
                new ModelOptions("claude-4-sonnet[effort=low]", "high"), TIMEOUT, null))
                .isInstanceOf(IllegalArgumentException.class);

        AgentSpec modelLessCursor = new AgentSpec(
                cursor.id(), cursor.displayName(), cursor.vendor(), cursor.executable(),
                cursor.readOnlyArgs(), cursor.writeArgs(), cursor.versionArgs(),
                cursor.modelFlag(), null, cursor.strengths(), cursor.specialties(),
                cursor.enabled(), cursor.effort());

        assertThatThrownBy(() -> runner.executeConfigured(
                modelLessCursor, TaskPhase.PLAN, "p", workDir, false,
                new ModelOptions(null, "high"), TIMEOUT, null))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void dshPreservesItsProfileWithoutOverridesAndRejectsAmbiguousSelections() {
        AgentSpec dsh = spec("dsh");
        RecordedInvocation inv = run(dsh, "check status", ModelOptions.EMPTY);

        assertThat(inv.args()).containsExactlyElementsOf(dsh.readOnlyArgs());
        assertThat(inv.stdin()).isEqualTo("check status");

        assertThatThrownBy(() -> runner.executeConfigured(
                dsh, TaskPhase.PLAN, "check", workDir, false,
                new ModelOptions("any-model", null), TIMEOUT, null))
                .isInstanceOf(IllegalArgumentException.class);

        assertThatThrownBy(() -> runner.executeConfigured(
                dsh, TaskPhase.PLAN, "check", workDir, false,
                new ModelOptions(null, "high"), TIMEOUT, null))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void dshReadsProviderOwnedOverlayForOneProcessAndRemovesItAfterwards() throws IOException {
        AgentSpec dsh = spec("dsh");
        Files.writeString(binDir.resolve("dsh"), """
                #!/bin/sh
                test "$1" = "--patch" || exit 3
                cp "$2" captured.json
                printf '%s' "$2" > overlay-path
                test "$3" = "--profile" && test "$4" = "headless" || exit 4
                cat >/dev/null
                """);
        var result = runner.executeConfigured(dsh, TaskPhase.CODE, "work", workDir, true,
                new ModelOptions("deepseek-official/org/model-with-\"quote", "high"), TIMEOUT, null);
        assertThat(result.isSuccess()).isTrue();
        var overlay = new ObjectMapper().readTree(workDir.resolve("captured.json").toFile()).get(0);
        assertThat(overlay.get("id").asText()).isEqualTo("agent-default-model");
        assertThat(overlay.at("/config/provider").asText()).isEqualTo("deepseek-official");
        assertThat(overlay.at("/config/model").asText()).isEqualTo("org/model-with-\"quote");
        assertThat(overlay.at("/config/reasoningEffort").asText()).isEqualTo("high");
        assertThat(Path.of(Files.readString(workDir.resolve("overlay-path")))).doesNotExist();
    }

    @Test
    void providerRejectionReportsAffectedRoleSettings() throws IOException {
        Files.writeString(binDir.resolve("kiro-cli"), """
                #!/bin/sh
                cat >/dev/null
                echo 'unsupported model/effort combination for selected model' >&2
                exit 2
                """);
        var result = runner.executeConfigured(spec("kiro-cli"), TaskPhase.CODE, "work", workDir, true,
                new ModelOptions("provider-model", "xhigh"), TIMEOUT, null);
        assertThat(result.isSuccess()).isFalse();
        assertThat(result.stderr()).contains("kiro", "provider-model", "xhigh", "steam team")
                .doesNotContain("unsupported model/effort combination for selected model");
    }

    @Test
    void fallbackWithoutOverridesUsesDefaultModelOrPlainTemplate() throws IOException {
        installRecorder("legacy-cli");
        AgentSpec legacyWithDefault = new AgentSpec(
                "legacy-default", "Legacy", "Test", "legacy-cli",
                List.of("--read"), List.of("--write"), List.of("--version"),
                "--model", "default-m", Map.of(TaskPhase.PLAN, 80), List.of(), true);
        RecordedInvocation withDefault = run(legacyWithDefault, "hi", ModelOptions.EMPTY);
        assertThat(withDefault.args()).containsExactly("--model", "default-m", "--read");
        assertThat(withDefault.stdin()).isEqualTo("hi");

        AgentSpec legacyNoDefault = new AgentSpec(
                "legacy-none", "Legacy", "Test", "legacy-cli",
                List.of("--read"), List.of("--write"), List.of("--version"),
                "--model", null, Map.of(TaskPhase.PLAN, 80), List.of(), true);
        RecordedInvocation noDefault = run(legacyNoDefault, "hi", null);
        assertThat(noDefault.args()).containsExactly("--read");
    }

    @Test
    void legacyJsonAndCustomFlagDeclarationRetainTheirOwnCapabilities() throws IOException {
        var json = new ObjectMapper();
        String legacyJson = """
                {"id":"codex","executable":"sample","enabled":true,"modelFlag":"--engine","defaultModel":"previous"}
                """;
        var old = json.readValue(legacyJson, AgentSpec.class);
        assertThat(old.versionArgs()).containsExactly("--version");
        assertThat(ProviderArguments.forOptions(old, ModelOptions.EMPTY).tokens()).containsExactly("--engine", "previous");
        assertThatThrownBy(() -> CliRunner.validateOptions(old, new ModelOptions(null, "high")))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("codex").hasMessageContaining("effort");
        var custom = json.readValue("""
                {"id":"sample","executable":"sample","modelFlag":"--engine",
                 "effort":{"flag":"--intensity","values":["light","strong"]}}
                """, AgentSpec.class);
        assertThat(ProviderArguments.forOptions(custom, new ModelOptions("new", "strong")).tokens())
                .containsExactly("--engine", "new", "--intensity", "strong");
        assertThatThrownBy(() -> CliRunner.validateOptions(custom, new ModelOptions(null, "high")))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("light").hasMessageContaining("strong");
        var noModel = json.readValue("{\"id\":\"no-model\",\"executable\":\"other\"}", AgentSpec.class);
        assertThatThrownBy(() -> CliRunner.validateOptions(noModel, new ModelOptions("foreign", null)))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("no-model").hasMessageContaining("model");
    }

    private static AgentSpec withTemplate(AgentSpec base, List<String> template) {
        return new AgentSpec(base.id(), base.displayName(), base.vendor(), base.executable(), template, template,
                base.versionArgs(), base.modelFlag(), base.defaultModel(), base.strengths(), base.specialties(),
                base.enabled(), base.effort());
    }

    @Test
    void roleSettingsReplaceTemplateFlagsBeforeThePositionalDelimiter() {
        var custom = withTemplate(spec("kiro"), List.of("chat", "--model", "old", "--effort=low",
                "--model=older", "--effort", "medium", "--", "--model=positional"));
        assertThat(run(custom, "task", ModelOptions.EMPTY).args()).isEqualTo(custom.readOnlyArgs());
        assertThat(run(custom, "task", new ModelOptions("selected", "high")).args()).containsExactly(
                "chat", "--model", "selected", "--effort", "high", "--", "--model=positional");
        assertThat(run(custom, "task", new ModelOptions(null, "high")).args()).containsExactly(
                "chat", "--effort", "high", "--model", "old", "--model=older", "--", "--model=positional");
    }

    @Test
    void codexOverridePreservesUnrelatedConfigurationAndOpaquePositionals() {
        var codex = withTemplate(spec("codex"), List.of("exec", "--model=old", "-molder", "-c", "model=old",
                "--config=model_reasoning_effort=low", "-cmodel_reasoning_effort=high",
                "--config", "model_reasoning_effort = medium", "-c", "sandbox_mode=read-only", "--", "-c", "model=literal"));
        assertThat(run(codex, "task", new ModelOptions("selected", "xhigh")).args()).containsExactly(
                "exec", "-m", "selected", "-c", "model_reasoning_effort=\"xhigh\"", "-c",
                "sandbox_mode=read-only", "--", "-c", "model=literal");
    }

    @Test
    void templateConflictNeverConsumesThePrompt() {
        var spec = withTemplate(spec("kiro"), List.of("chat", "--model", "{prompt}"));
        assertThatThrownBy(() -> CliRunner.validateOptions(spec, new ModelOptions("selected", null)))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("--model").hasMessageContaining("template");
    }

    @Test
    void dshRoleSelectionComesAfterAllFixedOverlays() {
        var dsh = withTemplate(spec("dsh"), List.of("--patch", "first.yml", "--profile", "headless",
                "--patch=last.yml", "-"));
        var args = run(dsh, "task", new ModelOptions("route/model", "high")).args();
        assertThat(args).startsWith("--patch", "first.yml", "--profile", "headless", "--patch=last.yml", "--patch");
        assertThat(args).endsWith("-");
        assertThat(Path.of(args.get(6))).doesNotExist();
    }

    @Test
    void preservesShellMetacharactersAsSingleTokenAndRejectsLeadingDashOrControlChars() {
        AgentSpec claude = spec("claude");
        String adversarialModel = "model;echo$HOME$(id)`uname`|cat&ls";
        RecordedInvocation inv = run(claude, "safe", new ModelOptions(adversarialModel, null));

        assertThat(inv.args()).startsWith("--model", adversarialModel);

        for (String badModel : List.of("-flag", "--inject", "bad\nmodel", "bad\rmodel", "bad\u0000model")) {
            assertThatThrownBy(() -> runner.executeConfigured(
                    claude, TaskPhase.PLAN, "safe", workDir, false,
                    new ModelOptions(badModel, null), TIMEOUT, null))
                    .as("badModel=%s", badModel)
                    .isInstanceOf(IllegalArgumentException.class);
        }

        for (String badEffort : List.of("-high", "high\nlow", "high\u0000")) {
            assertThatThrownBy(() -> runner.executeConfigured(
                    claude, TaskPhase.PLAN, "safe", workDir, false,
                    new ModelOptions("claude-opus-4-6", badEffort), TIMEOUT, null))
                    .as("badEffort=%s", badEffort)
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }
}

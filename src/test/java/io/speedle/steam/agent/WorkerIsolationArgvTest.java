package io.speedle.steam.agent;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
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
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class WorkerIsolationArgvTest {
    private static final Duration TIMEOUT = Duration.ofSeconds(10);
    private static final String RECORDER = """
            #!/bin/sh
            for arg in "$@"; do
              printf 'ARG:%s\\n' "$arg"
            done
            printf 'STDIN_BEGIN\\n'
            cat
            printf '\\nSTDIN_END\\n'
            for a in "$@"; do
              if [ "$prev" = "--policy" ]; then printf 'POLICY_BEGIN\\n'; cat "$a"; printf 'POLICY_END\\n'; fi
              prev="$a"
            done
            """;

    @TempDir
    Path tempDir;

    private Path workDir;
    private AgentRegistry registry;
    private CliRunner runner;

    @BeforeEach
    void setUp() throws IOException {
        Path binDir = Files.createDirectories(tempDir.resolve("bin"));
        workDir = Files.createDirectories(tempDir.resolve("work"));
        List<AgentSpec> defaults = BuiltInAgents.defaults();
        for (AgentSpec spec : defaults) {
            Path script = binDir.resolve(spec.executable());
            Files.writeString(script, RECORDER, StandardCharsets.UTF_8);
            assertThat(script.toFile().setExecutable(true, false)).isTrue();
        }
        registry = new AgentRegistry(new CooldownStore(tempDir.resolve("cooldowns.json")), defaults, List.of(binDir));
        runner = new CliRunner(registry);
    }

    private ExecutionResult run(AgentSpec spec, TaskPhase phase, boolean write) {
        ExecutionResult r = runner.executeConfigured(spec, phase, "do the task", workDir, write,
                ModelOptions.EMPTY, TIMEOUT, null);
        assertThat(r.isSuccess()).as("stderr=%s", r.stderr()).isTrue();
        return r;
    }

    private static List<String> args(String stdout) {
        List<String> args = new ArrayList<>();
        for (String line : stdout.split("\r?\n")) {
            if (line.startsWith("ARG:")) {
                args.add(line.substring(4));
            }
        }
        return args;
    }

    private AgentSpec spec(String id) {
        return registry.findSpec(id).orElseThrow();
    }

    @Test
    void claudeWorkerGetsSingleDisallowedToolsTokenBeforePromptFlag() {
        List<String> args = args(run(spec("claude"), TaskPhase.CODE, true).stdout());
        List<String> deny = args.stream().filter(a -> a.startsWith("--disallowedTools")).toList();
        assertThat(deny).hasSize(1);
        assertThat(deny.getFirst()).startsWith("--disallowedTools=")
                .contains("Bash(gh pr merge:*)", "Bash(git push --force:*)", "Bash(claude)", "Bash(claude:*)",
                        "Edit(~/.ssh/**)", "Read(~/.claude/settings.json*)", "Bash(git push * main)");
        assertThat(args.indexOf(deny.getFirst())).isLessThan(args.indexOf("-p"));
        assertThat(args).contains("--allowedTools", "Read,Edit,Write,Glob,Grep,Bash");
    }

    @Test
    void coordinatorAndReadOnlyInvocationsKeepTodaysArgv() {
        for (String id : List.of("claude", "agy", "gemini", "codex", "kiro", "cursor", "dsh")) {
            AgentSpec spec = spec(id);
            for (TaskPhase phase : List.of(TaskPhase.PLAN, TaskPhase.REVIEW, TaskPhase.EXPLORE, TaskPhase.JUDGE)) {
                ExecutionResult r = run(spec, phase, false);
                assertThat(args(r.stdout())).as(id).noneMatch(a -> a.startsWith("--disallowedTools")
                        || a.equals("--settings") || a.equals("--policy"));
                assertThat(r.stdout()).as(id).doesNotContain("STEAM WORKER GUARDRAILS");
            }
        }
    }

    @Test
    void agyWorkerGetsInlineSettingsWithAbsolutePaths() throws Exception {
        List<String> args = args(run(spec("agy"), TaskPhase.CODE, true).stdout());
        int i = args.indexOf("--settings");
        assertThat(i).isGreaterThanOrEqualTo(0);
        JsonNode deny = new ObjectMapper().readTree(args.get(i + 1)).path("permissions").path("deny");
        List<String> rules = new ArrayList<>();
        deny.forEach(n -> rules.add(n.asText()));
        String home = System.getProperty("user.home").replace('\\', '/');
        assertThat(rules).contains("command(gh pr merge*)", "command(agy)", "command(claude *)",
                "write_file(" + home + "/.ssh/**)", "read_file(" + home + "/.aws/**)");
        assertThat(args.indexOf("--print")).isGreaterThan(i);
    }

    @Test
    void agySettingsGoldenString() {
        assertThat(IsolationPolicy.agySettingsJson(List.of("gh pr merge*"),
                List.of("Edit(~/.ssh/**)", "Read(~/.npmrc)", "WebFetch"), "/home/u", null))
                .isEqualTo("{\"permissions\":{\"deny\":[\"command(gh pr merge*)\","
                        + "\"write_file(/home/u/.ssh/**)\",\"read_file(/home/u/.npmrc)\"]}}");
    }

    @Test
    void geminiWorkerGetsPolicyFileThatIsRemovedAfterwards() throws Exception {
        String out = run(spec("gemini"), TaskPhase.CODE, true).stdout();
        List<String> args = args(out);
        int i = args.indexOf("--policy");
        assertThat(i).isGreaterThanOrEqualTo(0);
        Path policy = Path.of(args.get(i + 1));
        assertThat(policy.startsWith(workDir)).isFalse();
        assertThat(Files.exists(policy)).isFalse();
        String toml = out.substring(out.indexOf("POLICY_BEGIN"), out.indexOf("POLICY_END"));
        assertThat(toml).contains("toolName = \"run_shell_command\"", "commandPrefix = \"gh pr merge\"",
                "decision = \"deny\"", "toolName = [\"write_file\", \"replace\"]", "\\\\.ssh");
    }

    @Test
    void codexKiroCursorDshArgvIsUnchangedButPromptCarriesGuardrails() {
        for (String id : List.of("codex", "kiro", "cursor", "dsh")) {
            AgentSpec spec = spec(id);
            ExecutionResult r = run(spec, TaskPhase.CODE, true);
            assertThat(args(r.stdout()).stream().filter(a -> !a.contains("STEAM WORKER GUARDRAILS")).toList())
                    .as(id).noneMatch(a -> a.startsWith("--disallowedTools") || a.equals("--settings")
                            || a.equals("--policy"));
            assertThat(r.stdout()).as(id).contains("STEAM WORKER GUARDRAILS", "do the task");
        }
    }

    @Test
    void customSpecWithoutDenyFieldsGetsBaselineAndExplicitEmptyDisablesIt() {
        AgentSpec legacy = new AgentSpec("claude", "C", "v", "claude", List.of(), List.of("-p"), null, null,
                null, null, null, true);
        assertThat(IsolationPolicy.effectiveDenyCommands(legacy)).isEqualTo(IsolationPolicy.DEFAULT_DENY_COMMANDS);
        assertThat(CliRunner.nativeDenyArguments(legacy, "/h", null)).hasSize(1);

        AgentSpec none = new AgentSpec("claude", "C", "v", "claude", List.of(), List.of("-p"), null, null,
                null, null, null, true, null, List.of(), List.of(), null, null);
        assertThat(CliRunner.nativeDenyArguments(none, "/h", null)).isEmpty();
        assertThat(IsolationPolicy.guardrailPreamble(none)).isEmpty();
    }

    @Test
    void customEntriesAddToBaselineAndAppearInGuardrail() {
        AgentSpec custom = new AgentSpec("claude", "C", "v", "claude", List.of(), List.of("-p"), null, null,
                null, null, null, true, null, null, List.of("terraform apply*"), null, null);
        assertThat(IsolationPolicy.effectiveDenyCommands(custom)).contains("terraform apply*", "gh pr merge*");
        assertThat(IsolationPolicy.guardrailPreamble(custom)).contains("terraform apply*");
        assertThat(CliRunner.nativeDenyArguments(custom, "/h", null).getFirst()).contains("Bash(terraform apply:*)");
    }

    @Test
    void denyTokensSurviveModelOverrideAndStayBeforeTemplate() {
        ExecutionResult r = runner.executeConfigured(spec("claude"), TaskPhase.CODE, "x", workDir, true,
                new ModelOptions("some-model", "high"), TIMEOUT, null);
        List<String> args = args(r.stdout());
        assertThat(args).contains("--model", "some-model", "--effort", "high");
        assertThat(args.stream().filter(a -> a.startsWith("--disallowedTools=")).count()).isEqualTo(1);
    }

    @Test
    void guardrailTextHasNoEnvironmentData() {
        String text = IsolationPolicy.guardrailPreamble(spec("claude"));
        assertThat(text).contains("gh pr merge", "git push --force", "claude", "~/.ssh");
        for (String value : System.getenv().values()) {
            if (value.length() > 12) {
                assertThat(text).doesNotContain(value);
            }
        }
    }
}

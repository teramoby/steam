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
                        "Edit(~/.ssh/**)", "Read(~/.claude/settings.json*)"
                        , "Bash(git push origin main:*)", "Bash(git push origin HEAD:master:*)",
                        "Bash(git push origin --delete:*)", "Bash(gh auth:*)", "Read(~/.config/gh/**)",
                        "Read(~/.docker/**)", "Read(~/.kube/**)", "Read(~/.config/gcloud/**)",
                        "Bash(gh api:*)", "Bash(git config --global:*)", "Bash(git config --system:*)");
        assertThat(deny.getFirst()).doesNotContain("Bash(git push * ");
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
    void designPhaseScrubsCredentialsAndUsesReadOnlyArgs() throws Exception {
        assertThat(IsolationPolicy.isWorker(TaskPhase.DESIGN, false)).isTrue();
        assertThat(IsolationPolicy.isWorker(TaskPhase.CODE, false)).isFalse();
        assertThat(IsolationPolicy.isWorker(TaskPhase.PLAN, false)).isFalse();

        Path binDir = Files.createDirectories(tempDir.resolve("design-env-bin"));
        Path script = binDir.resolve("claude");
        Files.writeString(script, """
                #!/bin/sh
                for arg in "$@"; do
                  printf 'ARG:%s\\n' "$arg"
                done
                printf 'STDIN_BEGIN\\n'
                cat
                printf '\\nSTDIN_END\\n'
                [ -n "${GH_TOKEN+x}" ] && printf 'ENV_GH_TOKEN:present\\n' || printf 'ENV_GH_TOKEN:absent\\n'
                [ -n "${AWS_SECRET_ACCESS_KEY+x}" ] && printf 'ENV_AWS_SECRET:present\\n' || printf 'ENV_AWS_SECRET:absent\\n'
                printf 'ENV_SEED_MARKER:%s\\n' "${STEAM_ISOLATION_SEED_MARKER:-missing}"
                """, StandardCharsets.UTF_8);
        assertThat(script.toFile().setExecutable(true, false)).isTrue();
        assertThat(io.speedle.steam.util.ChildEnvironment.isCredential("STEAM_ISOLATION_SEED_MARKER")).isFalse();

        AgentRegistry designRegistry = new AgentRegistry(
                new CooldownStore(tempDir.resolve("design-env-cd.json")),
                BuiltInAgents.defaults(),
                List.of(binDir));
        // The non-secret marker proves the seeded environment actually reached the child, so the
        // "absent" credential assertions cannot pass merely because the seed map was ignored.
        CliRunner designRunner = new CliRunner(designRegistry, java.util.Map.of(
                "GH_TOKEN", "synthetic-not-a-secret",
                "AWS_SECRET_ACCESS_KEY", "synthetic-not-a-secret",
                "STEAM_ISOLATION_SEED_MARKER", "seed-marker-visible"));
        AgentSpec claude = designRegistry.findSpec("claude").orElseThrow();

        ExecutionResult r = designRunner.executeConfigured(claude, TaskPhase.DESIGN, "do the task", workDir, false,
                ModelOptions.EMPTY, TIMEOUT, null);

        assertThat(r.isSuccess()).as("stderr=%s", r.stderr()).isTrue();
        List<String> argv = args(r.stdout());
        // DESIGN must stay on readOnlyArgs (plan mode), never writeArgs.
        assertThat(argv).contains("--permission-mode", "plan");
        assertThat(argv).doesNotContain("--allowedTools");
        assertThat(argv.stream().filter(a -> a.startsWith("--disallowedTools=")).count()).isEqualTo(1);
        assertThat(r.stdout()).contains("STEAM WORKER GUARDRAILS");
        assertThat(r.stdout()).contains("ENV_SEED_MARKER:seed-marker-visible")
                .doesNotContain("ENV_SEED_MARKER:missing");
        assertThat(r.stdout()).contains("ENV_GH_TOKEN:absent", "ENV_AWS_SECRET:absent");
        assertThat(r.stdout()).doesNotContain("ENV_GH_TOKEN:present", "ENV_AWS_SECRET:present");
        assertThat(r.stdout()).doesNotContain("synthetic-not-a-secret");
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
        assertThat(rules).contains("command(gh pr merge*)", "command(gh api*)", "command(git config --global*)",
                "command(git config --system*)", "command(agy)", "command(claude *)",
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
        assertThat(toml).contains("toolName = \"run_shell_command\"", "commandPrefix = \"gh pr merge\"", "commandPrefix = \"gh api\"",
                "commandPrefix = \"git config --global\"", "commandPrefix = \"git config --system\"",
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
    void customEntriesAddToBaselineAndStayOutOfGuardrail() {
        AgentSpec custom = new AgentSpec("claude", "C", "v", "claude", List.of(), List.of("-p"), null, null,
                null, null, null, true, null, null, List.of("terraform apply*"), null, null);
        assertThat(IsolationPolicy.effectiveDenyCommands(custom)).contains("terraform apply*", "gh pr merge*");
        assertThat(IsolationPolicy.guardrailPreamble(custom)).doesNotContain("terraform apply*");
        assertThat(CliRunner.nativeDenyArguments(custom, "/h", null).getFirst()).contains("Bash(terraform apply:*)");
    }

    @Test
    void promptOnlyAgentsIgnoreCustomDenyEntriesInGuardrail() {
        for (String id : List.of("kiro", "codex", "cursor", "dsh")) {
            AgentSpec base = spec(id);
            AgentSpec custom = base.withAddedDenials(List.of("WebFetch"), List.of("curl *"));

            assertThat(IsolationPolicy.guardrailPreamble(custom)).as(id)
                    .isEqualTo(IsolationPolicy.guardrailPreamble(base))
                    .doesNotContain("curl", "WebFetch");
            assertThat(CliRunner.nativeDenyArguments(custom, "/h", null)).as(id).isEmpty();
        }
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

    @Test
    void claudeNeverReceivesInteriorWildcardRules() {
        String token = IsolationPolicy.claudeDisallowedTools(IsolationPolicy.DEFAULT_DENY_COMMANDS,
                IsolationPolicy.DEFAULT_DENIED_TOOLS, null);
        for (String rule : token.substring("--disallowedTools=".length()).split(",")) {
            if (rule.startsWith("Bash(")) {
                String body = rule.substring(5, rule.length() - 1);
                assertThat(body.indexOf('*')).as(rule).isIn(-1, body.length() - 1);
                if (body.endsWith("*")) {
                    assertThat(body).as(rule).endsWith(":*");
                }
            }
        }
    }

    @Test
    void claudeAddsXdgConfigRulesAndOtherCliTranslationsKeepInteriorWildcards() {
        String token = IsolationPolicy.claudeDisallowedTools(List.of(), IsolationPolicy.DEFAULT_DENIED_TOOLS, "/x/cfg");
        assertThat(token).contains("Read(//x/cfg/gh/**)", "Read(//x/cfg/gcloud/**)",
                "Read(//x/cfg/steam/inbox-keys/**)", "Edit(//x/cfg/**)");
        assertThat(IsolationPolicy.agySettingsJson(IsolationPolicy.DEFAULT_DENY_COMMANDS, List.of(), "/h", null))
                .contains("command(git push * main)", "command(gh auth*)");
        assertThat(IsolationPolicy.geminiPolicyToml(IsolationPolicy.DEFAULT_DENY_COMMANDS,
                IsolationPolicy.DEFAULT_DENIED_TOOLS, "/h", "/x/cfg"))
                .contains("commandRegex = \"^git push .* main$\"", "/x/cfg/gh/.*", "/h/\\\\.docker/.*");
    }

    @Test
    void googleApplicationCredentialsPassOnlyInVertexMode() {
        for (String id : List.of("gemini", "agy")) {
            AgentSpec spec = spec(id);
            java.util.Map<String, String> off = new java.util.HashMap<>();
            off.put("GOOGLE_APPLICATION_CREDENTIALS", "synthetic-not-a-secret");
            off.put("GOOGLE_CLOUD_QUOTA_PROJECT", "synthetic");
            IsolationPolicy.scrubWorkerEnvironment(spec, off);
            assertThat(off).as(id).doesNotContainKeys("GOOGLE_APPLICATION_CREDENTIALS");

            java.util.Map<String, String> on = new java.util.HashMap<>();
            on.put("GOOGLE_GENAI_USE_VERTEXAI", "true");
            on.put("GOOGLE_APPLICATION_CREDENTIALS", "synthetic-not-a-secret");
            on.put("GOOGLE_CLOUD_QUOTA_PROJECT", "synthetic");
            on.put("AWS_SECRET_ACCESS_KEY", "synthetic-not-a-secret");
            IsolationPolicy.scrubWorkerEnvironment(spec, on);
            assertThat(on).as(id).containsKeys("GOOGLE_APPLICATION_CREDENTIALS", "GOOGLE_CLOUD_QUOTA_PROJECT")
                    .doesNotContainKey("AWS_SECRET_ACCESS_KEY");
        }
    }

    @Test
    void invalidEntryDoesNotDiscardSiblingsInAgentsJson() throws IOException {
        Path file = tempDir.resolve("agents-bad.json");
        Files.writeString(file, "[{\"id\":\"mine\",\"executable\":\"mine\",\"enabled\":true},"
                + "{\"id\":\"broken\",\"envScrub\":{\"x\":1},\"enabled\":\"maybe\"},"
                + "{\"id\":\"other\",\"executable\":\"other\",\"enabled\":true}]");
        java.util.Map<String, AgentSpec> target = new java.util.LinkedHashMap<>();
        AgentRegistry.mergeFromFile(target, file, false);
        assertThat(target).containsKeys("mine", "other").doesNotContainKey("broken");
    }

    @Test
    void userLevelAliasOverrideIsCanonicalizedAndInheritsPassEnv() throws IOException {
        Path file = tempDir.resolve("agents-alias.json");
        Files.writeString(file, "[{\"id\":\"claude-code\",\"executable\":\"my-claude\",\"enabled\":true}]");
        java.util.Map<String, AgentSpec> target = new java.util.LinkedHashMap<>();
        for (AgentSpec a : BuiltInAgents.defaults()) {
            target.put(a.id(), a);
        }
        AgentRegistry.mergeFromFile(target, file, false);
        assertThat(target).doesNotContainKey("claude-code");
        AgentSpec claude = target.get("claude");
        assertThat(claude.id()).isEqualTo("claude");
        assertThat(claude.executable()).isEqualTo("my-claude");
        assertThat(claude.passEnv()).containsExactly("ANTHROPIC_*", "CLAUDE_*");
    }

    private static String stdinOf(String stdout) {
        return stdout.substring(stdout.indexOf("STDIN_BEGIN"), stdout.indexOf("STDIN_END"));
    }

    @Test
    void ackCapabilityReachesOnlyTheOwningCodeWorkerThroughItsReservedEnvironment() throws Exception {
        Path binDir = Files.createDirectories(tempDir.resolve("ack-env-bin"));
        Path script = binDir.resolve("claude");
        String secret = "0123456789abcdef";
        // The fixture compares the received value in-process and prints only a non-sensitive marker;
        // the raw echo below is expected to be masked by Steam's output redaction.
        Files.writeString(script, """
                #!/bin/sh
                for arg in "$@"; do
                  printf 'ARG:%s\\n' "$arg"
                done
                printf 'STDIN_BEGIN\\n'
                cat
                printf '\\nSTDIN_END\\n'
                if [ "${STEAM_INBOX_ACK_SECRET-}" = '@EXPECTED_ACK@' ]; then
                  printf 'ENV_ACK_MATCH:yes\\n'
                else
                  printf 'ENV_ACK_MATCH:no\\n'
                fi
                printf 'ENV_ACK:%s\\n' "${STEAM_INBOX_ACK_SECRET:-missing}"
                printf 'ENV_OP:%s\\n' "${STEAM_INBOX_OPERATOR_TOKEN:-missing}"
                printf 'ENV_SEED_MARKER:%s\\n' "${STEAM_ISOLATION_SEED_MARKER:-missing}"
                """.replace("@EXPECTED_ACK@", secret), StandardCharsets.UTF_8);
        assertThat(script.toFile().setExecutable(true, false)).isTrue();
        AgentRegistry ackRegistry = new AgentRegistry(new CooldownStore(tempDir.resolve("ack-env-cd.json")),
                BuiltInAgents.defaults(), List.of(binDir));
        // Synthetic values only. The pass-through rule tries to keep the reserved names.
        CliRunner ackRunner = new CliRunner(ackRegistry, java.util.Map.of(
                "STEAM_INBOX_OPERATOR_TOKEN", "synthetic-operator-value",
                "STEAM_INBOX_ACK_SECRET", "inherited-spoof-value",
                "STEAM_PASS_ENV", "STEAM_INBOX_*,STEAM_ISOLATION_SEED_MARKER",
                "STEAM_ISOLATION_SEED_MARKER", "seed-marker-visible"));
        var inbox = new CliRunner.InboxAccess(tempDir.resolve("task.inbox.md"), tempDir.resolve("task.inbox-ack.md"),
                secret);
        assertThat(inbox.toString()).doesNotContain(secret);

        AgentSpec claude = ackRegistry.findSpec("claude").orElseThrow();
        ExecutionResult code = ackRunner.executeConfigured(claude, TaskPhase.CODE, "do the task", workDir, true,
                ModelOptions.EMPTY, TIMEOUT, null, null, inbox);
        assertThat(code.isSuccess()).as("stderr=%s", code.stderr()).isTrue();
        // The owning process received exactly the synthetic capability; its raw echo is masked.
        assertThat(code.stdout()).contains("ENV_ACK_MATCH:yes",
                        "ENV_ACK:" + io.speedle.steam.util.CredentialRedaction.MARKER, "ENV_OP:missing",
                        "ENV_SEED_MARKER:seed-marker-visible")
                .doesNotContain(secret, "ENV_ACK_MATCH:no", "inherited-spoof-value", "synthetic-operator-value");
        // Neither the raw value nor a redaction marker (which would mean it was there) appears in STDIN or argv.
        assertThat(stdinOf(code.stdout())).contains("STEAM_INBOX_ACK_SECRET", "task.inbox-ack.md")
                .doesNotContain(secret, io.speedle.steam.util.CredentialRedaction.MARKER);
        assertThat(args(code.stdout())).isNotEmpty().noneMatch(arg -> arg.contains(secret)
                || arg.contains(io.speedle.steam.util.CredentialRedaction.MARKER));

        // envScrub=OFF and pass-through rules still cannot keep reserved names.
        AgentSpec scrubOff = new AgentSpec("claude", "C", "v", "claude", List.of(), List.of("-p"), null, null,
                null, null, null, true, null, null, null, List.of("STEAM_INBOX_*"), AgentSpec.EnvScrub.OFF);
        java.util.Map<String, String> offEnv = new java.util.HashMap<>(java.util.Map.of(
                "STEAM_INBOX_ACK_SECRET", "synthetic", "STEAM_INBOX_OPERATOR_TOKEN", "synthetic",
                "STEAM_PASS_ENV", "STEAM_INBOX_*"));
        CliRunner.prepareEnvironment(offEnv, scrubOff, scrubOff, "/h");
        assertThat(offEnv).doesNotContainKeys("STEAM_INBOX_ACK_SECRET", "STEAM_INBOX_OPERATOR_TOKEN");

        // Other phases, and CODE without inbox access, never receive the capability or the operator token.
        for (TaskPhase phase : List.of(TaskPhase.DESIGN, TaskPhase.REVIEW, TaskPhase.PLAN, TaskPhase.EXPLORE)) {
            ExecutionResult other = ackRunner.executeConfigured(claude, phase, "x", workDir, false,
                    ModelOptions.EMPTY, TIMEOUT, null, null, inbox);
            assertThat(other.stdout()).as(phase.name())
                    .contains("ENV_ACK_MATCH:no", "ENV_ACK:missing", "ENV_OP:missing")
                    .doesNotContain(secret, "task.inbox-ack.md");
        }
        ExecutionResult noInbox = ackRunner.executeConfigured(claude, TaskPhase.CODE, "x", workDir, true,
                ModelOptions.EMPTY, TIMEOUT, null);
        assertThat(noInbox.stdout()).contains("ENV_ACK:missing", "ENV_OP:missing");
    }

    @Test
    void profilesCannotSetReservedInboxVariablesAndScrubAlwaysRemovesThem() {
        for (String reserved : List.of("STEAM_INBOX_ACK_SECRET", "steam_inbox_operator_token", "DEEPSEEK_API_KEY")) {
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> new AgentSpec("p", "P", "v", "claude",
                            List.of(), List.of(), null, null, null, null, null, true, null, null, null, null, null,
                            java.util.Map.of(reserved, "synthetic"), null))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("env must not set");
        }
        java.util.Map<String, String> env = new java.util.HashMap<>(java.util.Map.of(
                "STEAM_INBOX_ACK_SECRET", "synthetic", "Steam_Inbox_Operator_Token", "synthetic", "KEEP_ME", "1"));
        io.speedle.steam.util.ChildEnvironment.scrub(env);
        assertThat(env).containsOnlyKeys("KEEP_ME");
        java.util.Map<String, String> worker = new java.util.HashMap<>(java.util.Map.of(
                "STEAM_INBOX_ACK_SECRET", "synthetic", "STEAM_INBOX_OPERATOR_TOKEN", "synthetic"));
        io.speedle.steam.util.ChildEnvironment.scrubForWorker(worker, List.of("STEAM_*"));
        assertThat(worker).isEmpty();
    }

    @Test
    void workerDenyRulesUseTheTrustedInboxConfigHome() {
        String previous = System.setProperty("steam.config.home", tempDir.resolve("trusted-cfg").toString());
        try {
            String trusted = IsolationPolicy.trustedConfigHome();
            assertThat(trusted).isEqualTo(io.speedle.steam.orchestrator.TaskInboxStore.defaultConfigHome()
                    .toAbsolutePath().normalize().toString());
            assertThat(io.speedle.steam.orchestrator.TaskInboxStore.defaultKeyDirectory().toAbsolutePath().normalize()
                    .toString()).startsWith(trusted);
            String token = CliRunner.nativeDenyArguments(spec("claude"), "/h", trusted).getFirst();
            assertThat(token).contains("Read(/" + trusted.replace('\\', '/') + "/steam/inbox-keys/**)");
            List<String> args = args(run(spec("claude"), TaskPhase.CODE, true).stdout());
            assertThat(args.stream().filter(a -> a.startsWith("--disallowedTools=")).findFirst().orElseThrow())
                    .contains("Read(/" + trusted.replace('\\', '/') + "/steam/inbox-keys/**)");
        } finally {
            if (previous == null) System.clearProperty("steam.config.home");
            else System.setProperty("steam.config.home", previous);
        }
    }
}

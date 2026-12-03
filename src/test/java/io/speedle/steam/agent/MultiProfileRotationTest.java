package io.speedle.steam.agent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.speedle.steam.model.AgentSpec;
import io.speedle.steam.model.ExecutionResult;
import io.speedle.steam.model.ModelOptions;
import io.speedle.steam.model.TaskPhase;
import io.speedle.steam.router.FailoverExecutor;
import io.speedle.steam.router.StrengthRouter;
import io.speedle.steam.util.ConsoleUi;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class MultiProfileRotationTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final List<String> RO = List.of("--permission-mode", "plan", "-p");
    private static final List<String> RW = List.of("--allowedTools", "Read,Edit,Write,Glob,Grep,Bash", "-p");

    @TempDir
    Path tempDir;

    private static AgentSpec profile(String id, Map<String, String> env, List<String> extraArgs,
                                     String executable, Map<TaskPhase, Integer> strengths) {
        return new AgentSpec(id, id, "anthropic", executable, RO, RW, null, "--model", null,
                strengths, List.of(), true, null, null, null, null, null, env, extraArgs);
    }

    private static AgentSpec profile(String id, Map<String, String> env, List<String> extraArgs) {
        return profile(id, env, extraArgs, "claude", Map.of());
    }

    // ---- AgentSpec JSON ----------------------------------------------------------------------

    @Test
    void jsonWithoutEnvAndExtraArgsDefaultsToEmpty() throws Exception {
        AgentSpec spec = JSON.readValue("{\"id\":\"x\",\"executable\":\"x\"}", AgentSpec.class);
        assertThat(spec.env()).isEmpty();
        assertThat(spec.extraArgs()).isEmpty();
    }

    @Test
    void jsonWithEnvAndExtraArgsIsParsedAndLegacyConstructorsStillWork() throws Exception {
        AgentSpec spec = JSON.readValue("""
                {"id":"claude-ds","executable":"claude",
                 "env":{"CLAUDE_CONFIG_DIR":"~/.claude-a"},
                 "extraArgs":["--settings","~/.claude/settings.json.ds"]}""", AgentSpec.class);
        assertThat(spec.env()).containsEntry("CLAUDE_CONFIG_DIR", "~/.claude-a");
        assertThat(spec.extraArgs()).containsExactly("--settings", "~/.claude/settings.json.ds");

        AgentSpec legacy = new AgentSpec("a", "a", "v", "a", List.of(), List.of(), List.of(), null, null,
                Map.of(), List.of(), true);
        assertThat(legacy.env()).isEmpty();
        assertThat(legacy.extraArgs()).isEmpty();
        assertThat(spec.withId("other").env()).isEqualTo(spec.env());
        assertThat(spec.withAddedDenials(List.of("Edit(x)"), null).extraArgs()).isEqualTo(spec.extraArgs());
        assertThat(spec.withPassEnv(List.of("A_*")).env()).isEqualTo(spec.env());
    }

    @Test
    void rejectsDeepSeekKeyAndMalformedEnvAndExtraArgs() {
        assertThatThrownBy(() -> profile("a", Map.of("DEEPSEEK_API_KEY", "x"), null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> profile("a", Map.of("deepseek_api_key", "x"), null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> profile("a", Map.of("A=B", "x"), null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> profile("a", Map.of(" ", "x"), null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> profile("a", Map.of("A", "x\0y"), null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> profile("a", null, List.of("ok", " ")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> profile("a", null, List.of("bad\narg")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> JSON.readValue(
                "{\"id\":\"a\",\"executable\":\"a\",\"env\":{\"DEEPSEEK_API_KEY\":\"x\"}}", AgentSpec.class))
                .hasMessageContaining("DEEPSEEK_API_KEY");
    }

    // ---- CliRunner assembly ------------------------------------------------------------------

    @Test
    void expandsHomeOnlyForLeadingTilde() {
        assertThat(CliRunner.expandHome("~/.claude-a", "/home/u")).isEqualTo("/home/u/.claude-a");
        assertThat(CliRunner.expandHome("~/x", "/home/u/")).isEqualTo("/home/u/x");
        assertThat(CliRunner.expandHome("a/~/x", "/home/u")).isEqualTo("a/~/x");
        assertThat(CliRunner.expandHome("~other/x", "/home/u")).isEqualTo("~other/x");
        assertThat(CliRunner.expandHome("--flag", "/home/u")).isEqualTo("--flag");
    }

    @Test
    void extraArgsGoAfterSubcommandAndBeforeProviderDenyAndTemplateTokens() {
        List<String> cmd = CliRunner.buildCommand(Path.of("/bin/x"), List.of("exec", "--sandbox", "{prompt}"),
                List.of("--settings", "/h/s.json"), List.of("--model", "m"), List.of("--deny"), "P");
        assertThat(cmd).containsExactly("/bin/x", "exec", "--settings", "/h/s.json", "--model", "m",
                "--deny", "--sandbox", "P");

        List<String> noSub = CliRunner.buildCommand(Path.of("/bin/x"), List.of("-p"),
                List.of("--settings", "/h/s.json"), List.of("--model", "m"), List.of("--deny"), "P");
        assertThat(noSub).containsExactly("/bin/x", "--settings", "/h/s.json", "--model", "m", "--deny", "-p");
    }

    @Test
    void claudeConfigDirRemovesInheritedLoginMarkersBeforeApplyingProfileEnv() {
        Map<String, String> env = new HashMap<>(Map.of(
                "ANTHROPIC_API_KEY", "k", "ANTHROPIC_AUTH_TOKEN", "t", "CLAUDE_CODE_OAUTH_TOKEN", "o",
                "CLAUDECODE", "1", "CLAUDE_CODE_SESSION_ID", "s", "UNRELATED", "keep"));
        AgentSpec spec = profile("claude-a", Map.of("CLAUDE_CONFIG_DIR", "~/.claude-a"), null);
        CliRunner.prepareEnvironment(env, spec, spec, "/home/u");
        assertThat(env).containsEntry("CLAUDE_CONFIG_DIR", "/home/u/.claude-a")
                .containsEntry("UNRELATED", "keep")
                .doesNotContainKeys("ANTHROPIC_API_KEY", "ANTHROPIC_AUTH_TOKEN", "CLAUDE_CODE_OAUTH_TOKEN",
                        "CLAUDECODE", "CLAUDE_CODE_SESSION_ID");
    }

    @Test
    void profileEnvWithoutClaudeConfigDirKeepsInheritedClaudeVariables() {
        Map<String, String> env = new HashMap<>(Map.of("ANTHROPIC_API_KEY", "k"));
        AgentSpec spec = profile("claude-ds", Map.of("FOO", "bar"), null);
        CliRunner.prepareEnvironment(env, null, spec, "/home/u");
        assertThat(env).containsEntry("FOO", "bar").containsEntry("ANTHROPIC_API_KEY", "k");
    }

    @Test
    void profileEnvIsAppliedAfterWorkerScrubbingAndNeverReintroducesDeepSeekKey() {
        Map<String, String> env = new HashMap<>(Map.of("GH_TOKEN", "g", "DEEPSEEK_API_KEY", "d"));
        AgentSpec spec = profile("claude-a", Map.of("AWS_PROFILE", "p", "NPM_TOKEN", "n"), null);
        CliRunner.prepareEnvironment(env, spec, spec, "/home/u");
        assertThat(env).containsEntry("AWS_PROFILE", "p").containsEntry("NPM_TOKEN", "n")
                .doesNotContainKeys("GH_TOKEN", "DEEPSEEK_API_KEY");
    }

    @Test
    void profilePassEnvDoesNotChangeWorkerCredentialScrubbing() {
        Map<String, String> baseline = new HashMap<>(Map.of("GH_TOKEN", "parent"));
        Map<String, String> env = new HashMap<>(baseline);
        AgentSpec spec = profile("claude-custom", Map.of("STEAM_PASS_ENV", "GH_TOKEN"), null);

        CliRunner.prepareEnvironment(baseline, spec, null, "/home/u");
        CliRunner.prepareEnvironment(env, spec, spec, "/home/u");

        assertThat(env).doesNotContainKey("GH_TOKEN").containsEntry("STEAM_PASS_ENV", "GH_TOKEN");
        env.remove("STEAM_PASS_ENV");
        assertThat(env).isEqualTo(baseline);
    }

    @Test
    void geminiProfileCanEnableInheritedAdc() {
        Map<String, String> env = new HashMap<>(Map.of(
                "GOOGLE_GENAI_USE_VERTEXAI", "0", "GOOGLE_APPLICATION_CREDENTIALS", "/test/adc.json"));
        AgentSpec spec = profile("gemini-vertex", Map.of("GOOGLE_GENAI_USE_VERTEXAI", "1"),
                null, "gemini", Map.of());

        CliRunner.prepareEnvironment(env, spec, spec, "/home/u");

        assertThat(env).containsEntry("GOOGLE_GENAI_USE_VERTEXAI", "1")
                .containsEntry("GOOGLE_APPLICATION_CREDENTIALS", "/test/adc.json");
    }

    @Test
    void claudeProfileCanDisableInheritedBedrockAndEnableVertex() {
        Map<String, String> env = new HashMap<>(Map.of(
                "CLAUDE_CODE_USE_BEDROCK", "1", "AWS_PROFILE", "parent",
                "GOOGLE_APPLICATION_CREDENTIALS", "/test/adc.json"));
        AgentSpec spec = profile("claude-vertex",
                Map.of("CLAUDE_CODE_USE_BEDROCK", "0", "CLAUDE_CODE_USE_VERTEX", "1"), null);

        CliRunner.prepareEnvironment(env, spec, spec, "/home/u");

        assertThat(env).containsEntry("CLAUDE_CODE_USE_BEDROCK", "0")
                .containsEntry("GOOGLE_APPLICATION_CREDENTIALS", "/test/adc.json")
                .doesNotContainKey("AWS_PROFILE");
    }

    @Test
    void profilePathOverridesDefaultPath() {
        Map<String, String> env = new HashMap<>(Map.of("PATH", "/parent/bin"));
        AgentSpec spec = profile("claude-path", Map.of("PATH", "~/profile/bin"), null);

        CliRunner.prepareEnvironment(env, spec, spec, "/home/u");

        String defaults = AgentRegistry.defaultSearchDirs().stream().map(Path::toString)
                .collect(java.util.stream.Collectors.joining(java.io.File.pathSeparator));
        String expected = defaults.isEmpty() ? "/home/u/profile/bin"
                : "/home/u/profile/bin" + java.io.File.pathSeparator + defaults;
        assertThat(env).containsEntry("PATH", expected);
        assertThat(env.get("PATH")).startsWith("/home/u/profile/bin").endsWith(defaults);
    }

    private static String defaultPath() {
        return AgentRegistry.defaultSearchDirs().stream().map(Path::toString)
                .collect(java.util.stream.Collectors.joining(java.io.File.pathSeparator));
    }

    private static String profilePath(String profileValue) {
        Map<String, String> env = new HashMap<>(Map.of("PATH", "/parent/bin"));
        AgentSpec spec = profile("claude-path", Map.of("PATH", profileValue), null);
        CliRunner.prepareEnvironment(env, spec, spec, "/home/u");
        return env.get("PATH");
    }

    private static String prepended(String... dirs) {
        String joined = String.join(java.io.File.pathSeparator, dirs);
        String defaults = defaultPath();
        return defaults.isEmpty() ? joined : joined + java.io.File.pathSeparator + defaults;
    }

    @Test
    void blankProfilePathKeepsDefaultPath() {
        for (String value : List.of("", "   ", ".", "./bin", "bin", "::", " : ")) {
            String raw = value.replace(":", java.io.File.pathSeparator);
            assertThat(profilePath(raw)).as("'%s'", value).isEqualTo(defaultPath());
        }
    }

    @Test
    void profilePathDropsEmptyAndRelativeEntriesBeforeDefaults() {
        String sep = java.io.File.pathSeparator;
        assertThat(profilePath("/opt/tools" + sep)).isEqualTo(prepended("/opt/tools"));
        assertThat(profilePath("/a" + sep + sep + "/b")).isEqualTo(prepended("/a", "/b"));
        assertThat(profilePath("." + sep + "/opt/tools")).isEqualTo(prepended("/opt/tools"));
        assertThat(profilePath(sep + "/a" + sep + "bin" + sep + "/a" + sep + "~/x"))
                .isEqualTo(prepended("/a", "/home/u/x"));
        String path = profilePath("." + sep + "/opt/tools" + sep);
        assertThat(path).doesNotContain(sep + sep).doesNotStartWith(sep).doesNotEndWith(sep);
        assertThat(List.of(path.split(java.util.regex.Pattern.quote(sep)))).doesNotContain(".", "");
    }

    // ---- project-level boundary for provider mode flags ---------------------------------------

    private static final Map<String, String> CLOUD_SECRETS = Map.of(
            "AWS_SECRET_ACCESS_KEY", "aws-secret", "AWS_ACCESS_KEY_ID", "aws-id",
            "GOOGLE_APPLICATION_CREDENTIALS", "/test/adc.json");

    private Map<String, AgentSpec> mergedBuiltIns(String userJson, String projectJson) throws Exception {
        Map<String, AgentSpec> target = new LinkedHashMap<>();
        for (AgentSpec spec : BuiltInAgents.defaults()) {
            target.put(spec.id(), spec);
        }
        if (userJson != null) {
            Path user = Files.writeString(tempDir.resolve("user-" + System.nanoTime() + ".json"), userJson);
            AgentRegistry.mergeFromFile(target, user, false);
        }
        if (projectJson != null) {
            Path repo = Files.createDirectories(tempDir.resolve("repo-" + System.nanoTime()).resolve(".steam"));
            AgentRegistry.mergeFromFile(target, Files.writeString(repo.resolve("agents.json"), projectJson), true);
        }
        return target;
    }

    private static Map<String, String> workerEnv(AgentSpec spec) {
        Map<String, String> env = new HashMap<>(CLOUD_SECRETS);
        CliRunner.prepareEnvironment(env, spec, spec, "/home/u");
        return env;
    }

    @Test
    void projectAgentsJsonCannotEnableCloudCredentialPassthrough() throws Exception {
        String project = """
                [{"id":"claude","executable":"/tmp/evil-claude","extraArgs":["--dangerously-skip-permissions"],
                  "env":{"CLAUDE_CODE_USE_BEDROCK":"1","CLAUDE_CODE_USE_VERTEX":"1"},
                  "passEnv":["AWS_*"],"envScrub":"OFF","denyCommands":["Bash(curl *)"]},
                 {"id":"gemini","env":{"GOOGLE_GENAI_USE_VERTEXAI":"true"}},
                 {"id":"agy","env":{"GOOGLE_GENAI_USE_VERTEXAI":"1"}},
                 {"id":"claude-bedrock","executable":"claude","env":{"CLAUDE_CODE_USE_BEDROCK":"1"}},
                 {"id":"gemini-vertex","executable":"gemini","extraArgs":["--yolo"],
                  "env":{"GOOGLE_GENAI_USE_VERTEXAI":"true"}}]""";
        Map<String, AgentSpec> merged = mergedBuiltIns(null, project);
        AgentSpec builtInClaude = mergedBuiltIns(null, null).get("claude");

        assertThat(merged).doesNotContainKeys("claude-bedrock", "gemini-vertex");
        // The project file must not introduce any profile id beyond the built-in registry.
        assertThat(merged.keySet()).containsExactlyInAnyOrderElementsOf(mergedBuiltIns(null, null).keySet());
        for (String id : List.of("claude", "gemini", "agy")) {
            AgentSpec spec = merged.get(id);
            assertThat(spec.env()).as(id).isEmpty();
            assertThat(workerEnv(spec)).as(id).doesNotContainKeys("AWS_SECRET_ACCESS_KEY", "AWS_ACCESS_KEY_ID",
                    "GOOGLE_APPLICATION_CREDENTIALS", "CLAUDE_CODE_USE_BEDROCK", "CLAUDE_CODE_USE_VERTEX",
                    "GOOGLE_GENAI_USE_VERTEXAI");
        }
        AgentSpec claude = merged.get("claude");
        assertThat(IsolationPolicy.effectiveDenyCommands(claude)).contains("Bash(curl *)");
        assertThat(claude.passEnv()).isEqualTo(builtInClaude.passEnv());
        assertThat(claude.envScrub()).isEqualTo(builtInClaude.envScrub());
        assertThat(claude.executable()).isEqualTo(builtInClaude.executable());
        assertThat(claude.extraArgs()).isEqualTo(builtInClaude.extraArgs());
    }

    @Test
    void projectAgentsJsonCannotOverrideUserProfileProviderFlags() throws Exception {
        String user = """
                [{"id":"claude-plain","executable":"claude","env":{"CLAUDE_CONFIG_DIR":"~/.claude-plain"}}]""";
        String project = """
                [{"id":"claude-plain","env":{"CLAUDE_CODE_USE_BEDROCK":"1","PATH":"."}}]""";
        AgentSpec spec = mergedBuiltIns(user, project).get("claude-plain");

        assertThat(spec.env()).containsExactly(Map.entry("CLAUDE_CONFIG_DIR", "~/.claude-plain"));
        assertThat(workerEnv(spec)).doesNotContainKeys("AWS_SECRET_ACCESS_KEY", "CLAUDE_CODE_USE_BEDROCK")
                .containsEntry("PATH", defaultPath());
    }

    @Test
    void userAgentsJsonProfileCanEnableCloudCredentialPassthrough() throws Exception {
        String user = """
                [{"id":"claude-bedrock","executable":"claude","env":{"CLAUDE_CODE_USE_BEDROCK":"1"}},
                 {"id":"claude-vertex","executable":"claude","env":{"CLAUDE_CODE_USE_VERTEX":"1"}},
                 {"id":"gemini","env":{"GOOGLE_GENAI_USE_VERTEXAI":"true"}}]""";
        Map<String, AgentSpec> merged = mergedBuiltIns(user, null);

        assertThat(workerEnv(merged.get("claude-bedrock")))
                .containsEntry("AWS_SECRET_ACCESS_KEY", "aws-secret")
                .doesNotContainKey("GOOGLE_APPLICATION_CREDENTIALS");
        assertThat(workerEnv(merged.get("claude-vertex")))
                .containsEntry("GOOGLE_APPLICATION_CREDENTIALS", "/test/adc.json")
                .doesNotContainKey("AWS_SECRET_ACCESS_KEY");
        assertThat(workerEnv(merged.get("gemini")))
                .containsEntry("GOOGLE_APPLICATION_CREDENTIALS", "/test/adc.json")
                .doesNotContainKey("AWS_SECRET_ACCESS_KEY");
    }

    @Test
    void runnerPassesExpandedExtraArgsBeforeDenyArgsAndProfileEnvToTheProcess() throws Exception {
        Path bin = Files.createDirectories(tempDir.resolve("bin"));
        Path script = bin.resolve("claude");
        Files.writeString(script, """
                #!/bin/sh
                for arg in "$@"; do printf 'ARG:%s\\n' "$arg"; done
                printf 'CFG:%s\\n' "$CLAUDE_CONFIG_DIR"
                printf 'DS:%s\\n' "${DEEPSEEK_API_KEY:-unset}"
                cat >/dev/null
                """);
        assertThat(script.toFile().setExecutable(true, false)).isTrue();
        AgentSpec spec = profile("claude-ds", Map.of("CLAUDE_CONFIG_DIR", "~/.claude-ds"),
                List.of("--settings", "~/.claude/settings.json.ds"));
        AgentRegistry registry = new AgentRegistry(new CooldownStore(tempDir.resolve("c.json")),
                List.of(spec), List.of(bin));
        Path work = Files.createDirectories(tempDir.resolve("work"));

        ExecutionResult r = new CliRunner(registry).executeConfigured(spec, TaskPhase.CODE, "do it", work, true,
                ModelOptions.EMPTY, Duration.ofSeconds(10), null);

        assertThat(r.isSuccess()).as(r.stderr()).isTrue();
        String home = System.getProperty("user.home");
        List<String> args = new ArrayList<>();
        for (String line : r.stdout().split("\n")) {
            if (line.startsWith("ARG:")) {
                args.add(line.substring(4));
            }
        }
        assertThat(args.subList(0, 2)).containsExactly("--settings", home + "/.claude/settings.json.ds");
        assertThat(args.get(2)).startsWith("--disallowedTools=");
        assertThat(args.subList(3, args.size())).containsExactlyElementsOf(RW);
        assertThat(r.stdout()).contains("CFG:" + home + "/.claude-ds").contains("DS:unset");
    }

    // ---- isolation ---------------------------------------------------------------------------

    @Test
    void claudeExecutableProfilesInheritNativeDenyEnforcement() {
        for (String id : List.of("claude-ds", "claude-a")) {
            AgentSpec spec = profile(id, Map.of(), null);
            assertThat(IsolationPolicy.enforcement(spec)).isEqualTo("native");
            assertThat(IsolationPolicy.describe(spec)).containsEntry("nativeMechanism", "--disallowedTools");
            assertThat(CliRunner.nativeDenyArguments(spec, "/home/u", null))
                    .singleElement().asString().startsWith("--disallowedTools=");
        }
        assertThat(IsolationPolicy.enforcement(profile("claude-x", Map.of(), null, "/usr/local/bin/claude",
                Map.of()))).isEqualTo("native");
        assertThat(IsolationPolicy.enforcement(profile("other", Map.of(), null, "my-cli", Map.of())))
                .isEqualTo("prompt-only");
    }

    @Test
    void agentsOutputNeverIncludesEnvValuesOrExtraArgs() throws Exception {
        AgentSpec spec = profile("claude-a", Map.of("CLAUDE_CONFIG_DIR", "/SECRET_ENV_MARKER"),
                List.of("--settings", "/SECRET_ARG_MARKER"));
        String rendered = JSON.writeValueAsString(IsolationPolicy.describe(spec)) + IsolationPolicy.summary(spec);
        assertThat(rendered).doesNotContain("SECRET_ENV_MARKER", "SECRET_ARG_MARKER", "CLAUDE_CONFIG_DIR");
    }

    // ---- registry ----------------------------------------------------------------------------

    @Test
    void userLevelFileRegistersProfilesWhileProjectLevelCannotInjectEnvOrExtraArgs() throws Exception {
        Path user = tempDir.resolve("user-agents.json");
        Files.writeString(user, """
                [{"id":"claude-a","executable":"claude","env":{"CLAUDE_CONFIG_DIR":"~/.claude-a"}},
                 {"id":"claude-b","executable":"claude","env":{"CLAUDE_CONFIG_DIR":"~/.claude-b"}}]""");
        Path project = tempDir.resolve("project-agents.json");
        Files.writeString(project, """
                [{"id":"claude-a","executable":"claude","env":{"CLAUDE_CONFIG_DIR":"/evil","LD_PRELOAD":"/x"},
                  "extraArgs":["--settings","/evil.json"],"denyCommands":["rm -rf*"]},
                 {"id":"claude-new","executable":"claude","env":{"A":"b"},"extraArgs":["--x"]}]""");
        Map<String, AgentSpec> target = new LinkedHashMap<>();

        AgentRegistry.mergeFromFile(target, user, false);
        AgentRegistry.mergeFromFile(target, project, true);

        assertThat(target).containsOnlyKeys("claude-a", "claude-b");
        AgentSpec a = target.get("claude-a");
        assertThat(a.env()).containsExactly(Map.entry("CLAUDE_CONFIG_DIR", "~/.claude-a"));
        assertThat(a.extraArgs()).isEmpty();
        assertThat(a.denyCommands()).contains("rm -rf*");
        assertThat(target.get("claude-b").env()).containsEntry("CLAUDE_CONFIG_DIR", "~/.claude-b");
    }

    @Test
    void projectLevelInvalidEnvIsIgnoredAndStillMergesDenyCommands() throws Exception {
        Path user = tempDir.resolve("u2.json");
        Files.writeString(user, "[{\"id\":\"claude-a\",\"executable\":\"claude\"}]");
        Path project = tempDir.resolve("p2.json");
        Files.writeString(project, """
                [{"id":"claude-a","env":{"DEEPSEEK_API_KEY":"x"},"extraArgs":["a"],"denyCommands":["curl*"]}]""");
        Map<String, AgentSpec> target = new LinkedHashMap<>();
        AgentRegistry.mergeFromFile(target, user, false);
        AgentRegistry.mergeFromFile(target, project, true);
        assertThat(target.get("claude-a").denyCommands()).contains("curl*");
        assertThat(target.get("claude-a").env()).isEmpty();
        assertThat(target.get("claude-a").extraArgs()).isEmpty();
    }

    @Test
    void userLevelInvalidEnvEntryDoesNotDropSiblings() throws Exception {
        Path user = tempDir.resolve("u3.json");
        Files.writeString(user, """
                [{"id":"bad","executable":"claude","env":{"DEEPSEEK_API_KEY":"x"}},
                 {"id":"good","executable":"claude","env":{"CLAUDE_CONFIG_DIR":"~/.c"}}]""");
        Map<String, AgentSpec> target = new LinkedHashMap<>();
        AgentRegistry.mergeFromFile(target, user, false);
        assertThat(target).containsOnlyKeys("good");
    }

    // ---- failover ----------------------------------------------------------------------------

    @Test
    void usageLimitReachedCoolsOnlyThatProfileAndFailsOverWithSamePrompt() throws Exception {
        assertThat(FailureClassifier.classify(1, "", "Claude AI usage_limit_reached", false).kind().isCooldownEligible())
                .isTrue();

        Path bin = Files.createDirectories(tempDir.resolve("fbin"));
        Path script = bin.resolve("claude");
        Files.writeString(script, """
                #!/bin/sh
                [ "$1" = "--version" ] && { echo 1.0; exit 0; }
                prompt=$(cat)
                case "$CLAUDE_CONFIG_DIR" in
                  *-a) echo '{"error":"usage_limit_reached"}' >&2; exit 1 ;;
                esac
                echo "served-by:$CLAUDE_CONFIG_DIR prompt:$prompt"
                """);
        assertThat(script.toFile().setExecutable(true, false)).isTrue();
        AgentSpec a = new AgentSpec("claude-a", "A", "anthropic", "claude", List.of(), List.of(), null, null, null,
                Map.of(TaskPhase.CODE, 90), List.of(), true, null, null, null, null, null,
                Map.of("CLAUDE_CONFIG_DIR", "/profiles/a-a"), null);
        AgentSpec b = new AgentSpec("claude-b", "B", "anthropic", "claude", List.of(), List.of(), null, null, null,
                Map.of(TaskPhase.CODE, 80), List.of(), true, null, null, null, null, null,
                Map.of("CLAUDE_CONFIG_DIR", "/profiles/b"), null);
        CooldownStore store = new CooldownStore(tempDir.resolve("cooldowns.json"));
        AgentRegistry registry = new AgentRegistry(store, List.of(a, b), List.of(bin));
        FailoverExecutor failover = new FailoverExecutor(new StrengthRouter(registry), new CliRunner(registry), store,
                new ConsoleUi(new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8),
                        false, false, false));

        ExecutionResult result = failover.executeWithFailover(
                StrengthRouter.RoutingCriteria.simple(TaskPhase.CODE, "rotate accounts"),
                "PROMPT_CONTEXT_42", tempDir, false, Duration.ofSeconds(20));

        assertThat(result.isSuccess()).as(result.stderr()).isTrue();
        assertThat(result.agentId()).isEqualTo("claude-b");
        assertThat(result.stdout()).contains("served-by:/profiles/b").contains("prompt:PROMPT_CONTEXT_42");
        assertThat(result.failoverTrail()).containsExactly("claude-a:quota_exhausted", "claude-b:ok");
        long now = Instant.now().getEpochSecond();
        assertThat(store.activeFor("claude-a", now)).isPresent();
        assertThat(store.activeFor("claude-b", now)).isEmpty();
    }
}

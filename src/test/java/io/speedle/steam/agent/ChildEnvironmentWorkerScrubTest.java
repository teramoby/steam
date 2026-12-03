package io.speedle.steam.agent;

import static org.assertj.core.api.Assertions.assertThat;

import io.speedle.steam.model.AgentSpec;
import io.speedle.steam.model.AgentSpec.EnvScrub;
import io.speedle.steam.util.ChildEnvironment;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ChildEnvironmentWorkerScrubTest {
    private static final String SYNTHETIC = "synthetic-not-a-secret";

    @TempDir
    Path tmp;

    private static Map<String, String> env(String... names) {
        Map<String, String> env = new HashMap<>();
        for (String n : names) {
            env.put(n, SYNTHETIC);
        }
        return env;
    }

    @Test
    void stripsCredentialClasses() {
        Map<String, String> env = env("DEEPSEEK_API_KEY", "GH_TOKEN", "GITHUB_TOKEN", "NPM_TOKEN",
                "ARK_API_KEY", "AWS_ACCESS_KEY_ID", "AWS_PROFILE", "CF_API_TOKEN", "CLOUDFLARE_ACCOUNT_ID",
                "SSH_AUTH_SOCK", "MY_SERVICE_TOKEN", "X_API_KEY", "DB_PASSWORD", "SOME_SECRET_VALUE",
                "OPENAI_API_KEY", "gh_token");
        ChildEnvironment.scrubForWorker(env, List.of());
        assertThat(env).isEmpty();
    }

    @Test
    void keepsToolchainAndUnrelatedVariables() {
        Map<String, String> env = env("PATH", "HOME", "USER", "LANG", "LC_ALL", "TMPDIR", "JAVA_HOME",
                "XDG_CONFIG_HOME", "TOKENIZERS_PARALLELISM", "STEAM_TEST_OTHER", "MAVEN_OPTS",
                "__CF_USER_TEXT_ENCODING", "GIT_AUTHOR_NAME");
        Map<String, String> before = new HashMap<>(env);
        ChildEnvironment.scrubForWorker(env, List.of());
        assertThat(env).isEqualTo(before);
    }

    @Test
    void passEnvKeepsNamedVariablesOnly() {
        Map<String, String> env = env("ANTHROPIC_API_KEY", "ANTHROPIC_BASE_URL", "OPENAI_API_KEY", "GH_TOKEN");
        ChildEnvironment.scrubForWorker(env, List.of("anthropic_*"));
        assertThat(env).containsOnlyKeys("ANTHROPIC_API_KEY", "ANTHROPIC_BASE_URL");
    }

    @Test
    void globalPassEnvIsHonouredForNamesAndGlobs() {
        Map<String, String> env = env("MY_PROVIDER_KEY", "OTHER_TOKEN", "EXTRA_TOKEN_A", "GH_TOKEN");
        env.put("STEAM_PASS_ENV", " MY_PROVIDER_KEY , EXTRA_*");
        ChildEnvironment.scrubForWorker(env, List.of());
        assertThat(env).containsOnlyKeys("MY_PROVIDER_KEY", "EXTRA_TOKEN_A", "STEAM_PASS_ENV");
    }

    @Test
    void intakeKeyIsAlwaysRemoved() {
        for (List<String> pass : List.of(List.of("DEEPSEEK_*"), List.of("*"), List.of("deepseek_api_key"))) {
            Map<String, String> env = env("DEEPSEEK_API_KEY", "deepseek_api_key");
            env.put("STEAM_PASS_ENV", "DEEPSEEK_API_KEY,DEEPSEEK_*");
            ChildEnvironment.scrubForWorker(env, pass);
            assertThat(env).doesNotContainKeys("DEEPSEEK_API_KEY", "deepseek_api_key");
        }
        AgentSpec off = new AgentSpec("custom", "Custom", "v", "custom", List.of(), List.of(), null, null, null, null, null, true, null, null, null, null, EnvScrub.OFF);
        Map<String, String> env = env("DEEPSEEK_API_KEY", "GH_TOKEN");
        IsolationPolicy.scrubWorkerEnvironment(off, env);
        assertThat(env).containsOnlyKeys("GH_TOKEN");
    }

    @Test
    void builtInPassEnvIsPerAgent() {
        AgentSpec claude = BuiltInAgents.defaults().stream().filter(a -> a.id().equals("claude")).findFirst().orElseThrow();
        Map<String, String> env = env("ANTHROPIC_API_KEY", "CLAUDE_CODE_OAUTH_TOKEN", "OPENAI_API_KEY", "AWS_SECRET_ACCESS_KEY");
        IsolationPolicy.scrubWorkerEnvironment(claude, env);
        assertThat(env).containsOnlyKeys("ANTHROPIC_API_KEY", "CLAUDE_CODE_OAUTH_TOKEN");
    }

    @Test
    void claudeKeepsAwsOnlyWhenBedrockIsEnabled() {
        AgentSpec claude = BuiltInAgents.defaults().stream().filter(a -> a.id().equals("claude")).findFirst().orElseThrow();
        Map<String, String> env = env("AWS_SECRET_ACCESS_KEY");
        env.put("CLAUDE_CODE_USE_BEDROCK", "1");
        IsolationPolicy.scrubWorkerEnvironment(claude, env);
        assertThat(env).containsKey("AWS_SECRET_ACCESS_KEY");
    }

    @Test
    void prepareEnvironmentKeepsPathAndRemovesNestedClaudeMarker() {
        AgentSpec claude = BuiltInAgents.defaults().getFirst();
        Map<String, String> env = env("GH_TOKEN", "CLAUDECODE");
        CliRunner.prepareEnvironment(env, claude);
        assertThat(env).doesNotContainKeys("GH_TOKEN", "CLAUDECODE");
        assertThat(env.get("PATH")).isNotBlank();
        assertThat(env).containsEntry("NO_COLOR", "1");
    }

    @Test
    void coordinatorEnvironmentKeepsLightScrub() {
        Map<String, String> env = env("GH_TOKEN", "DEEPSEEK_API_KEY");
        CliRunner.prepareEnvironment(env);
        assertThat(env).containsKey("GH_TOKEN").doesNotContainKey("DEEPSEEK_API_KEY");
    }

    @Test
    void realChildProcessLosesTokensButKeepsToolchain() throws Exception {
        Assumptions.assumeTrue(Files.isExecutable(Path.of("/bin/sh")));
        Path script = tmp.resolve("probe.sh");
        Files.writeString(script, "#!/bin/sh\n"
                + "[ -n \"${GH_TOKEN+x}\" ] && printf 1 || printf 0\n"
                + "[ \"${STEAM_TEST_OTHER:-}\" = keep ] && printf 1 || printf 0\n"
                + "command -v git >/dev/null && printf 1 || printf 0\n");
        ProcessBuilder pb = new ProcessBuilder("/bin/sh", script.toString());
        pb.environment().put("GH_TOKEN", SYNTHETIC);
        pb.environment().put("STEAM_TEST_OTHER", "keep");
        CliRunner.prepareEnvironment(pb.environment(), base());
        Process p = pb.start();
        p.getOutputStream().close();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(p.waitFor(10, TimeUnit.SECONDS)).isTrue();
        assertThat(out).startsWith("01");
        assertThat(out).doesNotContain(SYNTHETIC);
    }

    static AgentSpec base() {
        return new AgentSpec("custom", "Custom", "v", "custom", List.of(), List.of(), null, null, null,
                null, null, true);
    }
}

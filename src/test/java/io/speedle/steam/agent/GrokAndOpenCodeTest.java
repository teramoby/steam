package io.speedle.steam.agent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.speedle.steam.model.AgentSpec;
import io.speedle.steam.model.ExecutionResult;
import io.speedle.steam.model.ModelOptions;
import io.speedle.steam.model.ReviewVerdict;
import io.speedle.steam.model.TaskPhase;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class GrokAndOpenCodeTest {
    private static final String OPENAI = "synthetic-openai-value";
    private static final String XAI = "synthetic-xai-value";
    private static final String VERDICT = "{\"decision\":\"APPROVE\",\"summary\":\"ok\",\"issues\":[]}";
    private static final Map<String, String> HOST = Map.of(
            "OPENAI_API_KEY", OPENAI, "XAI_API_KEY", XAI,
            "ANTHROPIC_API_KEY", "synthetic-anthropic", "GEMINI_API_KEY", "synthetic-gemini",
            "GH_TOKEN", "synthetic-github", "DEEPSEEK_API_KEY", "synthetic-deepseek",
            "STEAM_PASS_ENV", "OPENAI_*,ANTHROPIC_*,GH_TOKEN");

    @TempDir Path dir;

    @Test
    void assemblesNativeModesAndKeepsTheCliDefaultsWhenNoModelIsSelected() {
        AgentRegistry registry = registry();
        AgentSpec grok = registry.findSpec("grok-build").orElseThrow();
        AgentSpec opencode = registry.findSpec("opencode").orElseThrow();
        assertThat(grok.id()).isEqualTo("grok");
        assertThat(grok.executable()).isEqualTo("grok");
        assertThat(opencode.executable()).isEqualTo("opencode");
        assertThat(argv(grok, false, null)).containsExactly("grok", "--disable-web-search",
                "--permission-mode", "plan", "--single", "one prompt\nwith two lines");
        assertThat(argv(grok, true, "example-model")).containsExactly("grok", "--model", "example-model",
                "--disable-web-search", "--permission-mode", "acceptEdits",
                "--allow", "Write", "--allow", "Edit", "--single", "one prompt\nwith two lines");
        assertThat(argv(opencode, false, "openai/example-model")).containsExactly("opencode", "--standalone", "run",
                "-m", "openai/example-model", "--archived", "--agent", "plan", "one prompt\nwith two lines");
        assertThat(argv(opencode, true, null)).containsExactly("opencode", "--standalone", "run",
                "--archived", "--agent", "build", "one prompt\nwith two lines");
    }

    @Test
    void grokCodingAllowsCaseSensitiveWriteAndEditAndReadOnlyDoesNot() {
        AgentSpec grok = registry().findSpec("grok").orElseThrow();
        assertThat(grok.writeArgs()).containsSequence("--permission-mode", "acceptEdits")
                .containsSequence("--allow", "Write")
                .containsSequence("--allow", "Edit")
                .doesNotContain("--always-approve", "Bash", "write", "edit");
        assertThat(grok.readOnlyArgs()).containsSequence("--permission-mode", "plan")
                .doesNotContain("--allow", "Write", "Edit", "write", "edit", "acceptEdits", "--always-approve", "Bash");
        assertThat(argv(grok, true, null)).containsSequence("--allow", "Write").containsSequence("--allow", "Edit")
                .doesNotContain("--always-approve", "Bash", "write", "edit");
        assertThat(argv(grok, false, null)).containsSequence("--permission-mode", "plan")
                .doesNotContain("--allow", "Write", "Edit", "write", "edit", "acceptEdits", "--always-approve");
    }

    @Test
    void scopedKeysAreNotSharedAcrossProvidersOrPhasesEvenWithPassEnv() {
        AgentSpec grok = registry().findSpec("grok").orElseThrow();
        AgentSpec opencode = registry().findSpec("opencode").orElseThrow();
        for (boolean worker : List.of(false, true)) {
            Map<String, String> grokEnv = new HashMap<>(HOST);
            CliRunner.prepareEnvironment(grokEnv, worker ? grok : null, grok, "/home/test", null);
            assertThat(grokEnv).containsEntry("XAI_API_KEY", XAI).doesNotContainKeys("OPENAI_API_KEY",
                    "ANTHROPIC_API_KEY", "GEMINI_API_KEY", "GH_TOKEN", "DEEPSEEK_API_KEY", "STEAM_PASS_ENV");
            for (String model : List.of("openai/example-model", "anthropic/example-model", "")) {
                Map<String, String> env = new HashMap<>(HOST);
                CliRunner.prepareEnvironment(env, worker ? opencode : null, opencode, "/home/test", model);
                assertThat(env).doesNotContainKeys("XAI_API_KEY", "ANTHROPIC_API_KEY", "GEMINI_API_KEY",
                        "GH_TOKEN", "DEEPSEEK_API_KEY", "STEAM_PASS_ENV");
                if (model.startsWith("openai/")) {
                    assertThat(env).containsEntry("OPENAI_API_KEY", OPENAI);
                } else {
                    assertThat(env).doesNotContainKey("OPENAI_API_KEY");
                }
            }
        }
    }

    @Test
    void anOpenCodeProfileCannotBroadenItsCredentialScopeAfterScrubbing() {
        AgentSpec base = registry().findSpec("opencode").orElseThrow();
        AgentSpec profile = new AgentSpec(base.id(), base.displayName(), base.vendor(), base.executable(),
                base.readOnlyArgs(), base.writeArgs(), base.versionArgs(), base.modelFlag(), "openai/example-model",
                base.strengths(), base.specialties(), true, null, null, null, List.of("*"), AgentSpec.EnvScrub.OFF,
                Map.of("ANTHROPIC_API_KEY", "profile-anthropic", "GITHUB_TOKEN", "profile-github",
                        "OPENAI_API_KEY", "profile-openai"), List.of());
        Map<String, String> env = new HashMap<>(HOST);
        CliRunner.prepareEnvironment(env, profile, profile, "/home/test");
        assertThat(env).containsEntry("OPENAI_API_KEY", "profile-openai")
                .doesNotContainKeys("XAI_API_KEY", "ANTHROPIC_API_KEY", "GITHUB_TOKEN", "GH_TOKEN");
    }

    @Test
    void finalTextReachesStrictReviewAndMalformedRepliesRemainInvalid() throws IOException {
        for (String id : List.of("grok", "opencode")) {
            install(id, "printf 'diagnostic\\n' >&2\nprintf '%s\\n' \"$STEAM_TEST_REPLY\"\n");
            ExecutionResult valid = runReview(id, VERDICT, null);
            assertThat(valid.isSuccess()).isTrue();
            assertThat(valid.stderr()).isEqualTo("diagnostic\n");
            assertThat(ReviewVerdict.parseStrict(valid.stdout()).isApproved()).isTrue();
            for (String malformed : List.of("```json\n" + VERDICT + "\n```", VERDICT + "\n" + VERDICT,
                    VERDICT.replace("\"APPROVE\"", "\"APPROVE\",\"decision\":\"REVISE\""),
                    "extra text\n" + VERDICT)) {
                ExecutionResult result = runReview(id, malformed, null);
                assertThat(result.stdout().strip()).isEqualTo(malformed);
                assertThatThrownBy(() -> ReviewVerdict.parseStrict(result.stdout()))
                        .isInstanceOf(IllegalArgumentException.class);
            }
        }
    }

    @Test
    void credentialTransportIsEnvironmentOnlyAndEchoesAreNotExposed() throws IOException {
        install("opencode", """
                [ -n "$OPENAI_API_KEY" ] || exit 20
                [ -z "$XAI_API_KEY$ANTHROPIC_API_KEY$GEMINI_API_KEY$GH_TOKEN$DEEPSEEK_API_KEY" ] || exit 21
                for arg in "$@"; do
                  case "$arg" in *"$OPENAI_API_KEY"*) exit 22;; esac
                done
                printf '%s\\n' "$OPENAI_API_KEY" >&2
                printf '%s\\n%s\\n' "$OPENAI_API_KEY" "$STEAM_TEST_REPLY"
                """);
        List<String> live = new ArrayList<>();
        ExecutionResult result = runReview("opencode", VERDICT, live);
        assertThat(result.exitCode()).isZero();
        assertThat(result.stdout()).contains("[credential redacted]").doesNotContain(OPENAI);
        assertThat(result.stderr()).contains("[credential redacted]").doesNotContain(OPENAI);
        assertThat(live).noneMatch(line -> line.contains(OPENAI));
        assertThatThrownBy(() -> ReviewVerdict.parseStrict(result.stdout()))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private AgentRegistry registry() {
        return new AgentRegistry(new CooldownStore(dir.resolve("cooldowns.json")), BuiltInAgents.defaults(), List.of(dir));
    }

    private static List<String> argv(AgentSpec spec, boolean write, String model) {
        List<String> template = write ? spec.writeArgs() : spec.readOnlyArgs();
        return CliRunner.buildCommand(Path.of(spec.executable()), template,
                ProviderArguments.forOptions(spec, new ModelOptions(model, null)).tokens(),
                List.of(), "one prompt\nwith two lines");
    }

    private void install(String id, String body) throws IOException {
        Path script = dir.resolve(id);
        Files.writeString(script, "#!/bin/sh\n" + body);
        assertThat(script.toFile().setExecutable(true)).isTrue();
    }

    private ExecutionResult runReview(String id, String reply, List<String> live) {
        Map<String, String> env = new HashMap<>(HOST);
        env.put("STEAM_TEST_REPLY", reply);
        AgentRegistry registry = registry();
        return new CliRunner(registry, env).execute(registry.findSpec(id).orElseThrow(),
                TaskPhase.REVIEW, "review this diff", dir, false, "opencode".equals(id) ? "openai/example-model" : null,
                Duration.ofSeconds(5), live == null ? null : live::add);
    }
}

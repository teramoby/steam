package io.speedle.steam.agent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.speedle.steam.agent.IsolationPolicy.CredentialScope;
import io.speedle.steam.model.AgentSpec;
import io.speedle.steam.model.ExecutionResult;
import io.speedle.steam.model.FailureKind;
import io.speedle.steam.model.ModelOptions;
import io.speedle.steam.model.ReviewVerdict;
import io.speedle.steam.model.TaskPhase;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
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
            "OPENAI_API_KEY", OPENAI, "XAI_API_KEY", XAI, "GROK_API_KEY", "synthetic-grok-value",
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
            CliRunner.prepareEnvironment(grokEnv, worker ? grok : null, grok, "/home/test");
            assertThat(grokEnv).containsEntry("XAI_API_KEY", XAI).doesNotContainKeys("OPENAI_API_KEY",
                    "ANTHROPIC_API_KEY", "GEMINI_API_KEY", "GH_TOKEN", "DEEPSEEK_API_KEY", "STEAM_PASS_ENV");
            for (boolean openAiSelected : List.of(false, true)) {
                Map<String, String> env = new HashMap<>(HOST);
                CliRunner.prepareEnvironment(env, worker ? opencode : null, opencode, "/home/test",
                        CredentialScope.OPENCODE, openAiSelected);
                assertThat(env).doesNotContainKeys("XAI_API_KEY", "ANTHROPIC_API_KEY", "GEMINI_API_KEY",
                        "GH_TOKEN", "DEEPSEEK_API_KEY", "STEAM_PASS_ENV");
                if (openAiSelected) {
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
        CliRunner.prepareEnvironment(env, profile, profile, "/home/test", CredentialScope.OPENCODE, true);
        assertThat(env).containsEntry("OPENAI_API_KEY", "profile-openai")
                .doesNotContainKeys("XAI_API_KEY", "ANTHROPIC_API_KEY", "GITHUB_TOKEN", "GH_TOKEN");
    }

    @Test
    void customProfilesAndBuiltInWrappersKeepOnlyTheirOwnKeysAndProbesKeepNone() throws IOException {
        String script = """
                [ -z "$ANTHROPIC_API_KEY$GEMINI_API_KEY$GH_TOKEN$GITHUB_TOKEN$DEEPSEEK_API_KEY$STEAM_PASS_ENV" ] || exit 21
                if [ "$1" = "--version" ]; then
                  [ -z "$OPENAI_API_KEY$XAI_API_KEY$GROK_API_KEY" ] || exit 22
                  printf 'isolated version\\n'
                else
                  case "$0" in
                    */opencode*) [ -n "$OPENAI_API_KEY" ] && [ -z "$XAI_API_KEY$GROK_API_KEY" ] || exit 23
                                 printf 'echo=%s\\n' "$OPENAI_API_KEY" ;;
                    *) [ -n "$XAI_API_KEY" ] && [ -z "$OPENAI_API_KEY" ] || exit 24
                       printf 'echo=%s\\n' "$XAI_API_KEY" ;;
                  esac
                fi
                """;
        for (String binary : List.of("grok", "opencode", "grok-wrapper", "opencode-wrapper")) {
            install(binary, script);
            boolean opencode = binary.startsWith("opencode");
            String provider = opencode ? "opencode" : "grok";
            String id = binary.endsWith("-wrapper") ? provider : provider + "-work";
            AgentSpec base = registry().findSpec(provider).orElseThrow();
            AgentSpec profile = new AgentSpec(id, base.displayName(), "custom-vendor", dir.resolve(binary).toString(),
                    base.readOnlyArgs(), base.writeArgs(), base.versionArgs(), base.modelFlag(),
                    opencode ? "openai/example-model" : null, base.strengths(), base.specialties(), true,
                    null, null, null, List.of("*"), AgentSpec.EnvScrub.OFF,
                    Map.of("GITHUB_TOKEN", "synthetic-profile-github"), List.of());
            for (TaskPhase phase : List.of(TaskPhase.CODE, TaskPhase.PLAN)) {
                ExecutionResult result = run(profile, phase, "prompt", null, HOST, null);
                assertThat(result.exitCode()).isZero();
                assertThat(result.stdout()).isEqualTo("echo=[credential redacted]\n");
            }
            assertThat(AgentRegistry.probeVersion(registry().resolveExecutable(profile).orElseThrow(), profile, HOST))
                    .isEqualTo("isolated version");
        }

        // An ID prefix alone must not switch an unrelated CLI's environment policy.
        AgentSpec unrelated = registry().findSpec("claude").orElseThrow().withId("opencode-work");
        Map<String, String> env = new HashMap<>(HOST);
        CliRunner.prepareEnvironment(env, null, unrelated, "/home/test");
        assertThat(env).containsEntry("ANTHROPIC_API_KEY", "synthetic-anthropic");
    }

    @Test
    void openCodeUsesOnlyAnUnambiguousModelFromItsFinalArgv() throws IOException {
        install("opencode", """
                if [ -n "$OPENAI_API_KEY" ]; then printf 'key present\\n'; else printf 'key absent\\n'; fi
                """);
        List<String> defaults = List.of("--standalone", "run", "--archived", "--agent", "plan", "{prompt}");
        assertOpenAiKey(openCodeProfile(defaults, "-m", "openai/example", List.of()), null, true);
        assertOpenAiKey(openCodeProfile(defaults, "-m", "anthropic/example", List.of()), "openai/role-model", true);
        assertOpenAiKey(openCodeProfile(List.of("run", "--model=anthropic/saved", "{prompt}"),
                "-m", null, List.of()), "openai/role-model", true);
        assertOpenAiKey(openCodeProfile(List.of("run", "--model", "openai/template", "{prompt}"),
                null, null, List.of()), null, true);
        assertOpenAiKey(openCodeProfile(defaults, null, null, List.of("--model=openai/extra")), null, true);
        assertOpenAiKey(openCodeProfile(defaults, null, null, List.of("-m", "openai/extra")), null, true);
        assertOpenAiKey(openCodeProfile(defaults, "-m", "openai/example", List.of()).withPassEnv(List.of()),
                null, false);

        assertOpenAiKey(openCodeProfile(defaults, null, null, List.of()), null, false);
        assertOpenAiKey(openCodeProfile(defaults, "-m", "openai/example", List.of()), "anthropic/role-model", false);
        assertOpenAiKey(openCodeProfile(defaults, "-m", "anthropic/example", List.of("--thinking")), null, false);
        assertOpenAiKey(openCodeProfile(List.of("run", "--title", "Review", "--file=input.txt", "--thinking",
                "--", "{prompt}"), null, null, List.of()), null, false);
        assertOpenAiKey(openCodeProfile(List.of("run", "--", "--model=openai/not-a-flag", "{prompt}"),
                null, null, List.of()), null, false);
        assertOpenAiKey(openCodeProfile(List.of("run", "--model=openai/stdin"),
                null, null, List.of()), null, true);
        assertOpenAiKey(openCodeProfile(defaults, "-m", "openai/example", List.of("--dir", "~/project",
                "--title=--model=anthropic/literal", "--format", "default", "--variant=high",
                "--session", "session-id", "--thinking", "--archived=false")), null, true);
        assertOpenAiKey(openCodeProfile(defaults, null, null, List.of("--title=--model=openai/literal")),
                null, false);
    }

    @Test
    void openCodeAcceptsLoggingFlagsAndAttachedModelAndWorktreeWithoutConsumingThePrompt() throws IOException {
        install("opencode", """
                if [ -n "$OPENAI_API_KEY" ]; then printf 'key present\\n'; else printf 'key absent\\n'; fi
                printf '<%s>\\n' "$@"
                """);
        AgentSpec profile = openCodeProfile(List.of("--standalone",
                "run", "--print-logs", "--log-level", "INFO", "--worktree", "-mopenai/example",
                "-c", "--share", "--format=json", "-f", "input.txt", "{prompt}"),
                null, null, List.of());
        String prompt = "--model=anthropic/from-prompt";
        ExecutionResult result = run(profile, TaskPhase.REVIEW, prompt, null, HOST, null);
        assertThat(result.isSuccess()).isTrue();
        assertThat(result.stdout().lines()).containsExactly("key present",
                "<--standalone>", "<run>", "<--print-logs>", "<--log-level>", "<INFO>", "<--worktree>",
                "<-m>", "<openai/example>", "<-c>", "<--share>", "<--format=json>", "<-f>", "<input.txt>", "<-->",
                "<" + prompt + ">");

        AgentSpec shortForms = openCodeProfile(List.of("run", "--worktree", "review", "-w", "-fa.txt", "-sabc",
                "-w=two", "--worktree", "--format=json", "-mopenai/example", "{prompt}"), null, null, List.of());
        ExecutionResult shorts = run(shortForms, TaskPhase.REVIEW, prompt, null, HOST, null);
        assertThat(shorts.isSuccess()).isTrue();
        assertThat(shorts.stdout().lines()).containsExactly("key present", "<run>", "<--worktree>", "<review>",
                "<-w>", "<-f>", "<a.txt>", "<-s>", "<abc>", "<-w=two>", "<--worktree>", "<--format=json>",
                "<-m>", "<openai/example>", "<-->", "<" + prompt + ">");

        // A following separator or placeholder is never a worktree name.
        assertConfigurationError(openCodeProfile(List.of("run", "--worktree", "--", "{prompt}", "--format=json"),
                null, null, List.of()), null, "keep the OpenCode prompt last");

        AgentSpec namedWorktree = openCodeProfile(List.of("--print-logs", "--log-level=DEBUG", "run", "{prompt}"),
                "-m", "openai/example", List.of("--worktree=review"));
        ExecutionResult named = run(namedWorktree, TaskPhase.REVIEW, prompt, null, HOST, null);
        assertThat(named.isSuccess()).isTrue();
        assertThat(named.stdout().lines()).containsExactly("key present", "<--print-logs>", "<--log-level=DEBUG>", "<run>",
                "<--worktree=review>", "<-m>", "<openai/example>", "<-->", "<" + prompt + ">");

        AgentSpec noSelector = openCodeProfile(List.of("run", "--worktree=--model=openai/not-a-selector",
                "{prompt}"), null, null, List.of());
        ExecutionResult noKey = run(noSelector, TaskPhase.REVIEW, "--model=openai/from-prompt", null, HOST, null);
        assertThat(noKey.isSuccess()).isTrue();
        assertThat(noKey.stdout().lines()).containsExactly("key absent", "<run>",
                "<--worktree=--model=openai/not-a-selector>", "<-->", "<--model=openai/from-prompt>");
    }

    @Test
    void openCodeRejectsNonFinalPromptsRegardlessOfProvider() throws IOException {
        install("opencode", "printf 'started' > \"$0.started\"\nexit 1\n");
        assertConfigurationError(openCodeProfile(List.of("run", "{prompt}", "--format=json"),
                null, null, List.of()), null, "keep the OpenCode prompt last");
        assertConfigurationError(openCodeProfile(List.of("run", "{prompt}", "--format=json"),
                "-m", "anthropic/example", List.of()), null, "keep the OpenCode prompt last");
        assertConfigurationError(openCodeProfile(List.of("run", "{prompt}", "--format=json"),
                "-m", "openai/example", List.of()), null, "keep the OpenCode prompt last");
        assertConfigurationError(openCodeProfile(List.of("run", "{prompt}", "--format=json"),
                null, null, List.of("--model=openai/extra")), null, "keep the OpenCode prompt last");
    }

    @Test
    void openCodeNormalizesAttachedShortOptionsAndWorktreeAliasBeforeTheChild() throws IOException {
        install("opencode", "printf '<%s>\\n' \"$@\"\n");
        AgentSpec profile = openCodeProfile(List.of("run", "-w", "-fin.txt", "-sid", "-manthropic/x", "{prompt}"),
                null, null, List.of());
        ExecutionResult result = run(profile, TaskPhase.REVIEW, "p", null, HOST, null);
        assertThat(result.stdout().lines()).containsExactly("<run>", "<-w>", "<-f>", "<in.txt>", "<-s>", "<id>",
                "<-m>", "<anthropic/x>", "<-->", "<p>");
    }

    @Test
    void invalidNamedOpenCodeProfilesReportConfigurationReasonsWithoutStartingTheChild() throws IOException {
        install("opencode", "printf 'started' > \"$0.started\"\nexit 1\n");
        List<String> defaults = List.of("--standalone", "run", "--archived", "--agent", "plan", "{prompt}");
        assertConfigurationError(openCodeProfile(List.of("run", "-m", "anthropic/template", "{prompt}"),
                null, "openai/bogus-default", List.of()), null, "configured OpenAI model is missing");
        assertConfigurationError(openCodeProfile(defaults, null, "openai/bogus-default", List.of()),
                null, "configured OpenAI model is missing");
        assertConfigurationError(openCodeProfile(defaults, "-m", "openai/example", List.of("--model=anthropic/extra")),
                null, "duplicate OpenCode model selectors");
        assertConfigurationError(openCodeProfile(List.of("run", "--model=anthropic/template", "{prompt}"),
                "-m", null, List.of("-m", "openai/extra")), null, "duplicate OpenCode model selectors");
        assertConfigurationError(openCodeProfile(defaults, "-m", "openai/example", List.of("--unrecognized")),
                null, "ambiguous OpenCode run arguments");
        assertConfigurationError(openCodeProfile(defaults, "-m", "openai/example", List.of("--title")),
                null, "missing a usable value");
        assertConfigurationError(openCodeProfile(defaults, "-m", "openai/example", List.of("--model=--flag")),
                null, "missing a usable value");
        assertConfigurationError(openCodeProfile(defaults, null, null, List.of("--unrecognized", "--model=openai/extra")),
                null, "ambiguous OpenCode run arguments");
        assertConfigurationError(openCodeProfile(List.of("run", "-m", "openai/example", "{prompt}", "--model=other/example"),
                null, null, List.of()), null, "move the OpenCode model selector before the prompt");
        assertConfigurationError(openCodeProfile(List.of("run", "{prompt}", "-m", "openai/example"),
                "-m", null, List.of()), "openai/role-model", "move the OpenCode model selector before the prompt");
        assertConfigurationError(openCodeProfile(List.of("run", "{prompt}", "--model=openai/example"),
                null, null, List.of()), null, "move the OpenCode model selector before the prompt");
        assertConfigurationError(openCodeProfile(List.of("run", "--worktree", "-mopenai/example",
                "-manthropic/other", "{prompt}"), null, null, List.of()), null, "duplicate OpenCode model selectors");
        assertConfigurationError(openCodeProfile(List.of("run", "{prompt}", "-mopenai/example"),
                null, null, List.of()), null, "move the OpenCode model selector before the prompt");
        assertConfigurationError(openCodeProfile(List.of("run", "--log-level", "-mopenai/example", "{prompt}"),
                null, null, List.of()), null, "missing a usable value");
        assertConfigurationError(openCodeProfile(List.of("run", "--worktree", "--unknown", "-mopenai/example",
                "{prompt}"), null, null, List.of()), null, "ambiguous OpenCode run arguments");
        assertConfigurationError(openCodeProfile(List.of("run", "--attach", "http://localhost:4096",
                "-mopenai/example", "{prompt}"), null, null, List.of()), null, "ambiguous OpenCode run arguments");
        // After run, --standalone is accepted only bare, like the pre-run handling; other booleans keep =false.
        assertConfigurationError(openCodeProfile(defaults, "-m", "openai/example", List.of("--standalone=false")),
                null, "ambiguous OpenCode run arguments");
        assertConfigurationError(openCodeProfile(defaults, null, null, List.of("--standalone=false")),
                null, "ambiguous OpenCode run arguments");
        assertConfigurationError(openCodeProfile(List.of("run", "--standalone=false", "--archived", "{prompt}"),
                null, null, List.of()), null, "ambiguous OpenCode run arguments");
        assertConfigurationError(openCodeProfile(List.of("run", "--standalone=true", "-mopenai/example", "{prompt}"),
                null, null, List.of()), null, "ambiguous OpenCode run arguments");
        assertThat(CliRunner.openCodeConfigurationError(openCodeProfile(List.of("run", "--standalone=false",
                "{prompt}"), null, null, List.of()), dir.resolve("opencode"))).contains("ambiguous OpenCode run arguments");
        assertThat(CliRunner.openCodeConfigurationError(openCodeProfile(List.of("run", "--standalone",
                "--archived=false", "{prompt}"), null, null, List.of()), dir.resolve("opencode"))).isNull();
        assertThat(dir.resolve("opencode.started")).doesNotExist();
    }

    @Test
    void mismatchedBuiltInProviderIdsDoNotStartAnInvocationOrVersionProbe() throws IOException {
        List<String> binaries = new ArrayList<>(BuiltInAgents.defaults().stream().map(AgentSpec::executable).toList());
        binaries.addAll(List.of("Claude-Code.EXE", "cursor-cli", "grok-build"));
        for (String binary : binaries) {
            install(binary, "printf 'started' > \"$0.started\"\nprintf '401 Unauthorized' >&2\nexit 1\n");
            for (String id : List.of("grok", "opencode")) {
                if (binary.equals(id) || (id.equals("grok") && binary.equals("grok-build"))) continue;
                List<String> args = List.of("run", "{prompt}");
                AgentSpec profile = new AgentSpec(id, "Mismatched", "custom-vendor", binary,
                        args, args, List.of("--version"), "-m", null, Map.of(), List.of(), true);
                ExecutionResult result = assertConfigurationError(profile, null,
                        "does not match the executable's provider");
                assertThat(AgentRegistry.probeVersion(dir.resolve(binary), profile, HOST)).isEmpty();
                AgentSpec wrapper = new AgentSpec(id, "Wrapper", "custom-vendor", "unknown-wrapper",
                        args, args, List.of("--version"), "-m", null, Map.of(), List.of(), true);
                assertThat(AgentRegistry.probeVersion(dir.resolve(binary), wrapper, HOST)).isEmpty();
                AgentRegistry registry = new AgentRegistry(new CooldownStore(dir.resolve("cooldowns.json")),
                        List.of(profile), List.of(dir));
                for (var health : List.of(registry.inspectFast().getFirst(), registry.inspectWithVersions().getFirst())) {
                    assertThat(health.installed()).isTrue();
                    assertThat(health.isHealthy(Instant.now().getEpochSecond())).isFalse();
                    assertThat(health.version()).isEmpty();
                    assertThat(health.configurationError()).isEqualTo(result.stderr());
                }
            }
            assertThat(dir.resolve(binary + ".started")).doesNotExist();
        }
    }

    @Test
    void legacyBuiltInCombinationsRemainUnscoped() {
        AgentSpec claude = registry().findSpec("claude").orElseThrow();
        assertThat(CredentialScope.resolve(claude, dir.resolve("kiro-cli"))).isEqualTo(CredentialScope.UNSCOPED);
        assertThat(CredentialScope.resolve(claude.withId("grok-work"), dir.resolve("codex")))
                .isEqualTo(CredentialScope.UNSCOPED);
    }

    @Test
    void aMatchingProviderAliasKeepsItsScope() {
        AgentSpec grok = registry().findSpec("grok").orElseThrow().withId("grok-build");
        assertThat(CredentialScope.resolve(grok, dir.resolve("Grok-Build.EXE"))).isEqualTo(CredentialScope.GROK);
    }

    @Test
    void openCodeRejectsAnUnsafePromptSeparatorEvenWithoutAnExplicitOpenAiModel() throws IOException {
        install("opencode", "printf 'started' > \"$0.started\"\n");
        for (String flag : List.of("-m", "--model", "--title", "--file", "-s", "--log-level")) {
            for (List<String> template : List.of(List.of("run", flag, "{prompt}"),
                    List.of("run", flag, "--", "{prompt}"))) {
                assertConfigurationError(openCodeProfile(template, null, null, List.of()), null,
                        "missing a usable value");
            }
        }
        assertConfigurationError(openCodeProfile(List.of("run", "--unknown", "{prompt}"), null, null, List.of()),
                null, "ambiguous OpenCode run arguments");
        assertConfigurationError(openCodeProfile(List.of("run", "--title", "{prompt}"), "-m", "anthropic/example",
                List.of()), null, "missing a usable value");
        assertThat(dir.resolve("opencode.started")).doesNotExist();
    }

    @Test
    void openCodeReceivesThePromptLiterallyAfterOneOptionSeparator() throws IOException {
        install("opencode", """
                if [ -n "$OPENAI_API_KEY" ]; then printf 'key present\\n'; else printf 'key absent\\n'; fi
                printf '<%s>\\n' "$@"
                """);
        for (List<String> template : List.of(List.of("run", "--agent", "plan", "{prompt}"),
                List.of("run", "--agent", "plan", "--", "{prompt}"))) {
            AgentSpec noModel = openCodeProfile(template, null, null, List.of());
            ExecutionResult fromPrompt = run(noModel, TaskPhase.REVIEW, "--model=openai/from-prompt", null, HOST, null);
            assertThat(fromPrompt.exitCode()).isZero();
            assertThat(fromPrompt.stdout()).isEqualTo("key absent\n<run>\n<--agent>\n<plan>\n<-->\n"
                    + "<--model=openai/from-prompt>\n");

            AgentSpec explicitModel = openCodeProfile(template, "-m", "openai/example", List.of());
            for (String prompt : List.of("--model=anthropic/from-prompt", "one prompt\nwith two lines")) {
                ExecutionResult result = run(explicitModel, TaskPhase.REVIEW, prompt, null, HOST, null);
                assertThat(result.exitCode()).isZero();
                assertThat(result.stdout()).isEqualTo("key present\n<run>\n<-m>\n<openai/example>\n"
                        + "<--agent>\n<plan>\n<-->\n<" + prompt + ">\n");
            }
        }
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
                printf '{"decision":"APPROVE","summary":"echo=%s","issues":[]}\\n' "$OPENAI_API_KEY"
                """);
        List<String> live = new ArrayList<>();
        ExecutionResult result = runReview("opencode", VERDICT, live);
        assertRedactedReview(result);
        assertThat(live).containsExactly("[opencode] " + VERDICT.replace("ok", "echo=[credential redacted]"));
    }

    @Test
    void redactedDiagnosticsStillClassifyProviderFailuresAndStderrEchoesBlockApprovals() throws IOException {
        install("opencode", """
                printf 'Error: HTTP 429 for \\033[31m%s\\033[0m. Retry after 45s\\n' "$OPENAI_API_KEY"
                exit 1
                """);
        var rateLimit = runReview("opencode", VERDICT, null);
        assertThat(rateLimit.failureKind()).isEqualTo(FailureKind.RATE_LIMITED);
        assertThat(rateLimit.suggestedCooldownSec()).isEqualTo(45);
        assertThat(rateLimit.stdout()).isEqualTo("Error: HTTP 429 for [credential redacted]. Retry after 45s\n");

        install("opencode", """
                printf '401 Unauthorized: invalid API key %s\\n' "$OPENAI_API_KEY" >&2
                exit 1
                """);
        var auth = runReview("opencode", VERDICT, null);
        assertThat(auth.failureKind()).isEqualTo(FailureKind.AUTH_REQUIRED);
        assertThat(auth.stdout()).isEmpty();
        assertThat(auth.stderr()).isEqualTo("401 Unauthorized: invalid API key [credential redacted]\n");

        install("opencode", """
                printf 'diagnostic for %s\\n' "$OPENAI_API_KEY" >&2
                printf '%s\\n' "$STEAM_TEST_REPLY"
                """);
        var tainted = runReview("opencode", VERDICT, null);
        assertRedactedReview(tainted);
    }

    @Test
    void literalRedactionMarkerCanBeQuotedInAValidVerdictAndDiagnostics() throws IOException {
        install("opencode", """
                printf 'documented placeholder: [credential redacted]\\n' >&2
                printf '%s\\n' "$STEAM_TEST_REPLY"
                """);
        assertThat(runReview("opencode", VERDICT, null).stdout()).isEqualTo(VERDICT + "\n");
        String quote = VERDICT.replace("ok", "the docs show \\\"[credential redacted]\\\"");
        var result = runReview("opencode", quote, null);
        assertThat(result.isSuccess()).isTrue();
        assertThat(result.stdout()).isEqualTo(quote + "\n");
        assertThat(ReviewVerdict.parseStrict(result.stdout()).summary())
                .isEqualTo("the docs show \"[credential redacted]\"");
    }

    @Test
    void redactionIsDetectedEvenWhenTheReplacementIsTextuallyIdentical() throws IOException {
        install("opencode", "printf '%s\\n' \"$OPENAI_API_KEY\" >&2\nprintf '%s\\n' \"$STEAM_TEST_REPLY\"\n");
        var spec = registry().findSpec("opencode").orElseThrow();
        var env = Map.of("OPENAI_API_KEY", "[credential redacted]", "STEAM_TEST_REPLY", VERDICT);
        assertRedactedReview(run(spec, TaskPhase.REVIEW, "prompt", "openai/example", env, null));
    }

    @Test
    void maskedStderrDoesNotChangeNonReviewStdoutOrStatus() throws IOException {
        install("opencode", """
                printf 'diagnostic for %s\\n' "$OPENAI_API_KEY" >&2
                printf 'normal payload\\n'
                """);
        AgentSpec profile = openCodeProfile(List.of("run", "{prompt}"), "-m", "openai/example", List.of());
        for (TaskPhase phase : List.of(TaskPhase.CODE, TaskPhase.PLAN, TaskPhase.DESIGN)) {
            var result = run(profile, phase, "prompt", null, HOST, null);
            assertThat(result.isSuccess()).isTrue();
            assertThat(result.stdout()).isEqualTo("normal payload\n");
            assertThat(result.stderr()).isEqualTo("diagnostic for [credential redacted]\n");
        }
    }

    @Test
    void openCodeAcceptsStandaloneAfterRunWithAndWithoutOpenAiCredentials() throws IOException {
        install("opencode", """
                if [ -n "$OPENAI_API_KEY" ]; then printf 'key present\\n'; else printf 'key absent\\n'; fi
                printf '<%s>\\n' "$@"
                """);
        ExecutionResult plain = run(openCodeProfile(List.of("run", "--standalone", "--agent", "plan", "{prompt}"),
                null, null, List.of()), TaskPhase.REVIEW, "p", null, HOST, null);
        assertThat(plain.stdout().lines()).containsExactly("key absent", "<run>", "<--standalone>", "<--agent>",
                "<plan>", "<-->", "<p>");
        ExecutionResult openAi = run(openCodeProfile(List.of("run", "--standalone", "{prompt}"),
                "-m", "openai/example", List.of()), TaskPhase.REVIEW, "p", null, HOST, null);
        assertThat(openAi.stdout().lines()).containsExactly("key present", "<run>", "<-m>", "<openai/example>",
                "<--standalone>", "<-->", "<p>");
        ExecutionResult role = run(openCodeProfile(List.of("--standalone", "run", "--standalone", "{prompt}"),
                "-m", null, List.of()), TaskPhase.REVIEW, "p", "openai/role", HOST, null);
        assertThat(role.stdout().lines()).startsWith("key present");
        // Still fail-closed: a value-taking neighbour or a trailing option after the prompt is rejected.
        assertConfigurationError(openCodeProfile(List.of("run", "--standalone", "{prompt}", "--format=json"),
                null, null, List.of()), null, "keep the OpenCode prompt last");
    }

    @Test
    void healthCheckReportsUnsafeSavedOpenCodeArgvButNotModelOverridesOrWrappers() throws IOException {
        install("opencode", "printf 'v1\\n'\n");
        AgentSpec bad = openCodeProfile(List.of("run", "{prompt}", "--format=json"), null, null, List.of());
        AgentSpec badModel = openCodeProfile(List.of("run", "--unknown", "{prompt}"), null, null, List.of());
        AgentSpec good = openCodeProfile(List.of("--standalone", "run", "--standalone", "--agent", "plan", "{prompt}"),
                "-m", "anthropic/x", List.of());
        AgentSpec wrapperModel = openCodeProfile(List.of("run", "{prompt}"), "-m", "openai/example", List.of());
        for (AgentSpec spec : List.of(bad, badModel)) {
            var health = new AgentRegistry(new CooldownStore(dir.resolve("c1.json")), List.of(spec), List.of(dir))
                    .inspectFast().getFirst();
            assertThat(health.configurationError()).isNotNull();
            assertThat(health.isHealthy(Instant.now().getEpochSecond())).isFalse();
        }
        AgentSpec unusedAbsent = new AgentSpec("opencode", "OpenCode", "custom-vendor", "opencode",
                List.of(), List.of("run", "{prompt}"), List.of("--version"), "-m", "openai/example",
                Map.of(), List.of(), true);
        AgentSpec overridable = openCodeProfile(List.of("run", "-m", "openai/fixed", "{prompt}"),
                "-m", "openai/example", List.of());
        for (AgentSpec spec : List.of(good, wrapperModel, unusedAbsent, overridable)) {
            var health = new AgentRegistry(new CooldownStore(dir.resolve("c2.json")), List.of(spec), List.of(dir))
                    .inspectFast().getFirst();
            assertThat(health.configurationError()).isNull();
        }
    }

    @Test
    void healthCheckReportsDefinitiveTemplateErrorsEvenWithAnOpenAiDefaultModel() throws IOException {
        install("opencode", "printf 'v1\\n'\n");
        AgentSpec promptInMiddle = openCodeProfile(List.of("run", "{prompt}", "--format=json"),
                "-m", "openai/example", List.of());
        AgentSpec unknownFlag = openCodeProfile(List.of("run", "--unknown", "{prompt}"),
                "-m", "openai/example", List.of());
        AgentSpec fixedSelector = openCodeProfile(List.of("run", "-m", "openai/fixed", "{prompt}", "--format=json"),
                null, null, List.of());
        for (AgentSpec spec : List.of(promptInMiddle, unknownFlag, fixedSelector)) {
            var health = new AgentRegistry(new CooldownStore(dir.resolve("c3.json")), List.of(spec), List.of(dir))
                    .inspectFast().getFirst();
            assertThat(health.configurationError()).contains(spec.id());
            assertThat(health.isHealthy(Instant.now().getEpochSecond())).isFalse();
        }
        assertThat(CliRunner.openCodeConfigurationError(promptInMiddle, dir.resolve("opencode")))
                .contains("keep the OpenCode prompt last");
        assertThat(CliRunner.openCodeConfigurationError(unknownFlag, dir.resolve("opencode")))
                .contains("ambiguous OpenCode run arguments");

        // Default-model outcomes a role override can address stay healthy.
        AgentSpec bogusDefault = openCodeProfile(List.of("run", "-m", "anthropic/template", "{prompt}"),
                null, "openai/bogus-default", List.of());
        AgentSpec unusedEmpty = new AgentSpec("opencode", "OpenCode", "custom-vendor", "opencode",
                List.of("run", "{prompt}"), List.of(), List.of("--version"), "-m", "openai/example",
                Map.of(), List.of(), true);
        for (AgentSpec spec : List.of(bogusDefault, unusedEmpty)) {
            assertThat(CliRunner.openCodeConfigurationError(spec, dir.resolve("opencode"))).isNull();
        }
        AgentSpec overridable = openCodeProfile(List.of("run", "{prompt}"), "-m", "openai/example", List.of());
        assertThat(CliRunner.openCodeConfigurationError(overridable, dir.resolve("opencode"))).isNull();
        ExecutionResult role = run(overridable, TaskPhase.REVIEW, "p", "openai/role", HOST, null);
        assertThat(role.isSuccess()).isTrue();
    }

    @Test
    void onlySpecificTokenSettingSuffixesAreExemptFromSecretMasking() {
        for (String setting : List.of("STEAM_MAX_TOKENS", "MAX_TOKENS", "OPENAI_MIN_TOKENS", "LLM_TOKEN_COUNT",
                "PROFILE_TOKEN_LIMIT", "CACHE_TOKEN_ENABLED", "PROFILE_TOKENS_DISABLED", "TOKEN_BUDGET",
                "GOOGLE_APPLICATION_CREDENTIALS", "KUBECONFIG", "SAFE_SETTING_PATH", "AWS_REGION")) {
            assertThat(io.speedle.steam.util.ChildEnvironment.isSecretValueName(setting)).as(setting).isFalse();
        }
        for (String secret : List.of("MAX_API_KEY", "MAX_SERVICE_TOKEN", "MAX_PASSWORD", "SERVICE_TOKENS",
                "LIMIT_SECRET", "COUNT_ACCESS_KEY", "ENABLED_AUTH_TOKEN", "TOTAL_CREDENTIALS", "NUM_PASSWORD",
                "MAX_TOKENS_SECRET", "PROFILE_API_KEY", "DB_PASSWORD", "GH_TOKEN")) {
            assertThat(io.speedle.steam.util.ChildEnvironment.isSecretValueName(secret)).as(secret).isTrue();
        }
        Map<String, String> env = Map.of("MAX_API_KEY", "k", "MAX_SERVICE_TOKEN", "t1", "MAX_PASSWORD", "pw",
                "SERVICE_TOKENS", "t2", "STEAM_MAX_TOKENS", "4096", "LLM_TOKEN_COUNT", "12");
        assertThat(io.speedle.steam.util.ChildEnvironment.secretValues(env))
                .containsExactlyInAnyOrder("k", "t1", "pw", "t2");
    }

    @Test
    void numericThinkingAndOutputTokenSettingsAreNotMaskedInCliOutput() throws IOException {
        for (String setting : List.of("MAX_THINKING_TOKENS", "CLAUDE_CODE_MAX_OUTPUT_TOKENS", "MODEL_INPUT_TOKENS",
                "LLM_CONTEXT_TOKENS", "THINKING_TOKENS")) {
            assertThat(io.speedle.steam.util.ChildEnvironment.isSecretValueName(setting)).as(setting).isFalse();
        }
        for (String secret : List.of("SERVICE_TOKENS", "THINKING_TOKENS_SECRET", "OUTPUT_TOKEN_SECRET",
                "INPUT_API_KEY", "CONTEXT_PASSWORD")) {
            assertThat(io.speedle.steam.util.ChildEnvironment.isSecretValueName(secret)).as(secret).isTrue();
        }
        install("custom-cli", "printf 'think=%s out=%s p=%s v=%s n=0 10\\n' \"$MAX_THINKING_TOKENS\" "
                + "\"$CLAUDE_CODE_MAX_OUTPUT_TOKENS\" \"$DB_PASSWORD\" \"$SERVICE_TOKENS\"\n");
        Map<String, String> env = Map.of("MAX_THINKING_TOKENS", "0", "CLAUDE_CODE_MAX_OUTPUT_TOKENS", "1000",
                "DB_PASSWORD", "pw", "SERVICE_TOKENS", "s1");
        AgentSpec spec = new AgentSpec("custom-cli", "Custom", "custom-vendor", "custom-cli",
                List.of("{prompt}"), List.of("{prompt}"), List.of("--version"), null, null, Map.of(), List.of(),
                true, null, null, null, null, AgentSpec.EnvScrub.OFF, Map.of(), List.of());
        ExecutionResult result = run(spec, TaskPhase.PLAN, "p", null, env, null);
        assertThat(result.stdout()).isEqualTo("think=0 out=1000 p=[credential redacted] "
                + "v=[credential redacted] n=0 10\n");
    }

    @Test
    void unscopedCliOutputMasksShortSecretsButNotNumericSettings() throws IOException {
        install("custom-cli", "printf 'k=%s p=%s max=%s t=%s\\n' \"$PROFILE_API_KEY\" \"$DB_PASSWORD\" "
                + "\"$STEAM_MAX_TOKENS\" \"$GOOGLE_APPLICATION_CREDENTIALS\"\n");
        Map<String, String> env = Map.of("PROFILE_API_KEY", "k3y", "DB_PASSWORD", "pw",
                "STEAM_MAX_TOKENS", "4096", "GOOGLE_APPLICATION_CREDENTIALS", "/opt/creds.json");
        AgentSpec spec = new AgentSpec("custom-cli", "Custom", "custom-vendor", "custom-cli",
                List.of("{prompt}"), List.of("{prompt}"), List.of("--version"), null, null, Map.of(), List.of(),
                true, null, null, null, null, AgentSpec.EnvScrub.OFF, Map.of(), List.of());
        ExecutionResult result = run(spec, TaskPhase.PLAN, "p", null, env, null);
        assertThat(result.stdout()).isEqualTo(
                "k=[credential redacted] p=[credential redacted] max=4096 t=/opt/creds.json\n");
    }

    @Test
    void unscopedCliOutputMasksEveryCredentialShapedChildEnvironmentValueButNotOrdinarySettings() throws IOException {
        install("custom-cli", """
                printf 'out key=%s tok=%s region=%s path=%s creds=%s ack=%s\\n' "$ANTHROPIC_API_KEY" \\
                    "$PROFILE_SERVICE_TOKEN" "$AWS_REGION" "$SAFE_SETTING_PATH" "$GOOGLE_APPLICATION_CREDENTIALS" \\
                    "$STEAM_INBOX_ACK_SECRET"
                printf 'ansi \\033[31m%s\\033[0m\\n' "$ANTHROPIC_API_KEY"
                printf 'err key=%s model=%s\\n' "$ANTHROPIC_API_KEY" "$MODEL_NAME" >&2
                """);
        String key = "synthetic-anthropic-secret";
        String token = "synthetic-profile-token";
        String ack = "synthetic-ack-secret-value";
        Map<String, String> env = Map.of("ANTHROPIC_API_KEY", key, "AWS_REGION", "us-east-1",
                "SAFE_SETTING_PATH", "/opt/settings", "GOOGLE_APPLICATION_CREDENTIALS", "/opt/creds.json",
                "MODEL_NAME", "claude-example-model");
        AgentSpec spec = new AgentSpec("custom-cli", "Custom", "custom-vendor", "custom-cli",
                List.of("{prompt}"), List.of("{prompt}"), List.of("--version"), null, null, Map.of(), List.of(),
                true, null, null, null, null, AgentSpec.EnvScrub.OFF, Map.of("PROFILE_SERVICE_TOKEN", token),
                List.of());
        List<String> live = new ArrayList<>();
        ExecutionResult plan = run(spec, TaskPhase.PLAN, "p", null, env, live);
        assertThat(plan.isSuccess()).isTrue();
        assertThat(plan.stdout()).isEqualTo("out key=[credential redacted] tok=[credential redacted] "
                + "region=us-east-1 path=/opt/settings creds=/opt/creds.json ack=\nansi [credential redacted]\n");
        assertThat(plan.stderr()).isEqualTo("err key=[credential redacted] model=claude-example-model\n");
        assertThat(String.join("\n", live)).doesNotContain(key, token).contains("region=us-east-1");

        ExecutionResult code = new CliRunner(registry(), env).executeConfigured(spec, TaskPhase.CODE, "p", dir,
                true, ModelOptions.EMPTY, Duration.ofSeconds(5), null, null,
                new CliRunner.InboxAccess(dir.resolve("inbox"), dir.resolve("ack"), ack));
        assertThat(code.stdout()).contains("tok=[credential redacted]").contains("ack=[credential redacted]")
                .doesNotContain(token, ack);

        // A review that echoes a credential fails closed; ordinary settings alone do not.
        ExecutionResult echoed = run(spec, TaskPhase.REVIEW, "p", null, env, null);
        assertThat(echoed.failureKind()).isEqualTo(FailureKind.REVIEW_OUTPUT_REDACTED);
        assertThat(echoed.stdout()).isEmpty();
        assertThat(echoed.stderr()).doesNotContain(key, token);
        install("custom-cli", "printf '%s\\n' \"$AWS_REGION\"\n");
        ExecutionResult clean = run(spec, TaskPhase.REVIEW, "p", null, env, null);
        assertThat(clean.isSuccess()).isTrue();
        assertThat(clean.stdout()).isEqualTo("us-east-1\n");
    }

    private static void assertRedactedReview(ExecutionResult result) {
        assertThat(result.isSuccess()).isFalse();
        assertThat(result.failureKind()).isEqualTo(FailureKind.REVIEW_OUTPUT_REDACTED);
        assertThat(result.suggestedCooldownSec()).isZero();
        assertThat(result.stdout()).isEmpty();
        assertThat(result.stderr()).contains("Disable credential logging", "then retry").doesNotContain(OPENAI);
    }

    private ExecutionResult assertConfigurationError(AgentSpec spec, String roleModel, String reason) {
        ExecutionResult result = run(spec, TaskPhase.CODE, "prompt", roleModel, HOST, null);
        assertThat(result.isSuccess()).isFalse();
        assertThat(result.failureKind()).isEqualTo(FailureKind.CONFIGURATION_ERROR);
        assertThat(result.failureKind().isCooldownEligible()).isFalse();
        assertThat(result.suggestedCooldownSec()).isZero();
        assertThat(result.stderr()).contains(spec.id(), reason).doesNotContain("401", OPENAI);
        assertThat(result.stdout()).isEmpty();
        return result;
    }

    private static AgentSpec openCodeProfile(List<String> argv, String flag, String defaultModel, List<String> extraArgs) {
        return new AgentSpec("opencode-team", "OpenCode team", "custom-vendor", "opencode",
                argv, argv, List.of("--version"), flag, defaultModel, Map.of(), List.of(), true,
                null, null, null, null, AgentSpec.EnvScrub.DEFAULT, Map.of(), extraArgs);
    }

    private void assertOpenAiKey(AgentSpec spec, String roleModel, boolean expected) {
        ExecutionResult result = run(spec, TaskPhase.CODE, "prompt", roleModel, HOST, null);
        assertThat(result.exitCode()).isZero();
        assertThat(result.stdout()).isEqualTo(expected ? "key present\n" : "key absent\n");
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

    private static List<String> argvWithSlot(String... args) {
        return new ArrayList<>(java.util.Arrays.asList(args));
    }

    @Test
    void shortOptionCanonicalizationSplitsAttachedValuesOnlyInRecognizedOptionRegion() {
        List<String> cmd = argvWithSlot("opencode", "run", "-mopenai/gpt-x", "-fnotes.md", "--", null);
        CliRunner.normalizeOpenCodeShortOptions(cmd);
        assertThat(cmd).containsExactly("opencode", "run", "-m", "openai/gpt-x", "-f", "notes.md", "--", null);
    }

    @Test
    void shortOptionCanonicalizationNormalizesManagedNonOpenAiAndLeavesNoMarkerUntouched() {
        List<String> noMarker = argvWithSlot("opencode", "run", "-mopenai/gpt-x", "-fnotes.md");
        CliRunner.normalizeOpenCodeShortOptions(noMarker);
        assertThat(noMarker).containsExactly("opencode", "run", "-mopenai/gpt-x", "-fnotes.md");

        List<String> nonOpenAi = argvWithSlot("opencode", "run", "-manthropic/x", "-fnotes.md", "--", null);
        CliRunner.normalizeOpenCodeShortOptions(nonOpenAi);
        assertThat(nonOpenAi).containsExactly("opencode", "run", "-m", "anthropic/x", "-f", "notes.md",
                "--", null);
    }

    @Test
    void shortOptionCanonicalizationStopsAtUnknownOptionsPositionalsAndWorktreeValues() {
        List<String> unknown = argvWithSlot("opencode", "run", "-m", "openai/gpt-x", "--mystery", "-fdata", "--", null);
        CliRunner.normalizeOpenCodeShortOptions(unknown);
        assertThat(unknown).containsExactly("opencode", "run", "-m", "openai/gpt-x", "--mystery", "-fdata",
                "--", null);

        List<String> positional = argvWithSlot("opencode", "run", "-m", "openai/gpt-x", "text", "-sdata", null);
        CliRunner.normalizeOpenCodeShortOptions(positional);
        assertThat(positional).containsExactly("opencode", "run", "-m", "openai/gpt-x", "text", "-sdata", null);

        List<String> worktree = argvWithSlot("opencode", "run", "-m", "openai/gpt-x", "--worktree", "mfeature",
                "-fx.md", "--", null);
        CliRunner.normalizeOpenCodeShortOptions(worktree);
        assertThat(worktree).containsExactly("opencode", "run", "-m", "openai/gpt-x", "--worktree", "mfeature",
                "-f", "x.md", "--", null);
    }

    private void install(String id, String body) throws IOException {
        Path script = dir.resolve(id);
        Files.writeString(script, "#!/bin/sh\n" + body);
        assertThat(script.toFile().setExecutable(true)).isTrue();
    }

    private ExecutionResult runReview(String id, String reply, List<String> live) {
        Map<String, String> env = new HashMap<>(HOST);
        env.put("STEAM_TEST_REPLY", reply);
        return run(registry().findSpec(id).orElseThrow(), TaskPhase.REVIEW, "review this diff",
                "opencode".equals(id) ? "openai/example-model" : null, env, live);
    }

    private ExecutionResult run(AgentSpec spec, TaskPhase phase, String prompt, String model,
                                Map<String, String> env, List<String> live) {
        return new CliRunner(registry(), env).execute(spec, phase, prompt, dir, phase == TaskPhase.CODE, model,
                Duration.ofSeconds(5), live == null ? null : live::add);
    }
}

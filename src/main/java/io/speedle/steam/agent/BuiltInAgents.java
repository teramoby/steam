package io.speedle.steam.agent;

import io.speedle.steam.model.AgentSpec;
import io.speedle.steam.model.AgentSpec.EffortSpec;
import io.speedle.steam.model.AgentSpec.EffortSpec.Syntax;
import io.speedle.steam.model.TaskPhase;
import java.util.List;
import java.util.Map;

import static java.util.Map.entry;

/**
 * Curated built-in definitions for popular local LLM CLI tools, tuned with verified
 * non-interactive flags and capability strength profiles.
 */
public final class BuiltInAgents {
    static final String OPENAI_API_KEY = "OPENAI_API_KEY";
    private static final EffortSpec LEVEL_FLAG = new EffortSpec(Syntax.FLAG, "--effort",
            List.of("low", "medium", "high", "xhigh", "max"));

    private BuiltInAgents() {}

    /**
     * Environment variables each CLI needs for its own authentication. Worker processes keep
     * these and lose unrelated host credentials. Most users sign in through the CLI's own login
     * (keychain or config files) and need none of them.
     */
    private static final Map<String, List<String>> PASS_ENV = Map.of(
            "claude", List.of("ANTHROPIC_*", "CLAUDE_*"),
            "codex", List.of("OPENAI_*", "CODEX_*"),
            "kiro", List.of("KIRO_*"),
            "cursor", List.of("CURSOR_*"),
            "agy", List.of("GEMINI_API_KEY", "GOOGLE_API_KEY", "AGY_*", "ANTIGRAVITY_*"),
            "gemini", List.of("GEMINI_*", "GOOGLE_API_KEY", "GOOGLE_GENAI_*",
                    "GOOGLE_CLOUD_PROJECT", "GOOGLE_CLOUD_LOCATION"),
            "dsh", List.of("DSH_*"),
            "grok", List.of("XAI_API_KEY", "GROK_API_KEY"),
            "opencode", List.of(OPENAI_API_KEY));

    /** Built-in {@code passEnv} for {@code id}, or {@code null} when none is defined. */
    public static List<String> passEnvFor(String id) {
        return PASS_ENV.get(id);
    }

    public static List<AgentSpec> defaults() {
        return SPECS.stream().map(a -> a.withPassEnv(PASS_ENV.get(a.id()))).toList();
    }

    /** Identifies a normalized executable basename by its registered executable or known alias. */
    static String providerForExecutable(String basename) {
        for (AgentSpec spec : SPECS) {
            if (spec.executable().equals(basename)) return spec.id();
        }
        String id = AgentRegistry.canonicalId(basename);
        return isBuiltInId(id) ? id : "";
    }

    static boolean isBuiltInId(String id) {
        return SPECS.stream().anyMatch(spec -> spec.id().equals(id));
    }

    private static final List<AgentSpec> SPECS = specs();

    private static List<AgentSpec> specs() {
        return List.of(
                new AgentSpec(
                        "claude",
                        "Claude Code",
                        "anthropic",
                        "claude",
                        List.of("--permission-mode", "plan", "-p"),
                        List.of("--allowedTools", "Read,Edit,Write,Glob,Grep,Bash", "-p"),
                        List.of("--version"),
                        "--model",
                        null,
                        Map.ofEntries(
                                entry(TaskPhase.PLAN, 95),
                                entry(TaskPhase.DESIGN, 94),
                                entry(TaskPhase.CODE, 95),
                                entry(TaskPhase.REVIEW, 93),
                                entry(TaskPhase.EXPLORE, 88),
                                entry(TaskPhase.JUDGE, 95)
                        ),
                        List.of("architecture", "refactor", "java", "review", "complex-design"),
                        true, LEVEL_FLAG
                ),
                new AgentSpec(
                        "codex",
                        "OpenAI Codex CLI",
                        "openai",
                        "codex",
                        List.of("exec", "--skip-git-repo-check", "--sandbox", "read-only", "-"),
                        List.of("exec", "--skip-git-repo-check", "--sandbox", "workspace-write", "-"),
                        List.of("--version"),
                        "-m",
                        null,
                        Map.ofEntries(
                                entry(TaskPhase.CODE, 96),
                                entry(TaskPhase.REVIEW, 95),
                                entry(TaskPhase.PLAN, 91),
                                entry(TaskPhase.DESIGN, 90),
                                entry(TaskPhase.EXPLORE, 86),
                                entry(TaskPhase.JUDGE, 94)
                        ),
                        List.of("algorithms", "debugging", "review", "tests", "backend"),
                        true, new EffortSpec(Syntax.CODEX_CONFIG, null, List.of())
                ),
                new AgentSpec(
                        "kiro",
                        "Kiro CLI",
                        "aws-kiro",
                        "kiro-cli",
                        List.of("chat", "--v2", "--no-interactive", "--wrap", "never",
                                "--trust-tools=fs_read,grep,glob,code,introspect"),
                        List.of("chat", "--v2", "--no-interactive", "--wrap", "never",
                                "--trust-all-tools"),
                        List.of("--version"),
                        "--model",
                        null,
                        Map.ofEntries(
                                entry(TaskPhase.EXPLORE, 94),
                                entry(TaskPhase.CODE, 92),
                                entry(TaskPhase.REVIEW, 90),
                                entry(TaskPhase.PLAN, 89),
                                entry(TaskPhase.DESIGN, 87),
                                entry(TaskPhase.JUDGE, 89)
                        ),
                        List.of("fast-iteration", "explore", "code", "git", "shell"),
                        true, LEVEL_FLAG
                ),
                new AgentSpec(
                        "agy",
                        "Antigravity CLI",
                        "google-agy",
                        "agy",
                        List.of("--sandbox", "--print", "{prompt}"),
                        List.of("--sandbox", "--mode", "accept-edits", "--print", "{prompt}"),
                        List.of("--version"),
                        "--model",
                        null,
                        Map.ofEntries(
                                entry(TaskPhase.PLAN, 94),
                                entry(TaskPhase.DESIGN, 93),
                                entry(TaskPhase.EXPLORE, 93),
                                entry(TaskPhase.CODE, 91),
                                entry(TaskPhase.REVIEW, 90),
                                entry(TaskPhase.JUDGE, 92)
                        ),
                        List.of("planning", "architecture", "fullstack", "explore"),
                        true, LEVEL_FLAG
                ),
                new AgentSpec(
                        "gemini",
                        "Gemini CLI",
                        "google-gemini",
                        "gemini",
                        List.of("--skip-trust", "--approval-mode", "plan", "-p",
                                "Follow the instructions provided on stdin."),
                        List.of("--skip-trust", "--approval-mode", "yolo", "-p",
                                "Follow the instructions provided on stdin."),
                        List.of("--version"),
                        "-m",
                        null,
                        Map.ofEntries(
                                entry(TaskPhase.EXPLORE, 95),
                                entry(TaskPhase.PLAN, 91),
                                entry(TaskPhase.DESIGN, 90),
                                entry(TaskPhase.REVIEW, 89),
                                entry(TaskPhase.CODE, 88),
                                entry(TaskPhase.JUDGE, 90)
                        ),
                        List.of("large-context", "explore", "docs", "planning"),
                        true
                ),
                new AgentSpec(
                        "dsh",
                        "DeepSeek Harness",
                        "deepseek",
                        "dsh",
                        List.of("--profile", "headless", "--permission-mode", "plan",
                                "--approval-policy", "never", "-"),
                        List.of("--profile", "headless", "--permission-mode", "danger-full-access",
                                "--approval-policy", "never", "-"),
                        List.of("--version"),
                        null,
                        null,
                        Map.ofEntries(
                                entry(TaskPhase.CODE, 90),
                                entry(TaskPhase.PLAN, 89),
                                entry(TaskPhase.REVIEW, 88),
                                entry(TaskPhase.EXPLORE, 87),
                                entry(TaskPhase.DESIGN, 86),
                                entry(TaskPhase.JUDGE, 88)
                        ),
                        List.of("reasoning", "math", "chinese", "code"),
                        true, new EffortSpec(Syntax.DSH_PATCH, null, List.of())
                ),
                new AgentSpec(
                        "cursor",
                        "Cursor CLI",
                        "cursor",
                        "cursor-agent",
                        List.of("--trust", "--print", "--output-format", "text", "--mode", "plan", "{prompt}"),
                        List.of("--trust", "--force", "--print", "--output-format", "text", "{prompt}"),
                        List.of("--version"),
                        "--model",
                        null,
                        Map.ofEntries(
                                entry(TaskPhase.PLAN, 92),
                                entry(TaskPhase.DESIGN, 91),
                                entry(TaskPhase.CODE, 95),
                                entry(TaskPhase.REVIEW, 92),
                                entry(TaskPhase.EXPLORE, 90),
                                entry(TaskPhase.JUDGE, 92)
                        ),
                        List.of("code", "refactor", "fullstack", "tests", "ide-edit"),
                        true, new EffortSpec(Syntax.MODEL_PARAMETER, null, List.of())
                ),
                new AgentSpec(
                        "grok",
                        "Grok Build",
                        "xai",
                        "grok",
                        List.of("--disable-web-search", "--permission-mode", "plan", "--single", "{prompt}"),
                        // Headless acceptEdits exits 0 but still cancels file tools unless each one is
                        // pre-approved by its case-sensitive name. Write and Edit only; no Bash or --always-approve.
                        List.of("--disable-web-search", "--permission-mode", "acceptEdits",
                                "--allow", "Write", "--allow", "Edit", "--single", "{prompt}"),
                        List.of("--version"),
                        "--model",
                        null,
                        Map.ofEntries(
                                entry(TaskPhase.PLAN, 88),
                                entry(TaskPhase.DESIGN, 88),
                                entry(TaskPhase.CODE, 92),
                                entry(TaskPhase.REVIEW, 89),
                                entry(TaskPhase.EXPLORE, 88),
                                entry(TaskPhase.JUDGE, 88)
                        ),
                        List.of("code", "debugging", "tests"),
                        true
                ),
                new AgentSpec(
                        "opencode",
                        "OpenCode",
                        "opencode",
                        "opencode",
                        List.of("--standalone", "run", "--archived", "--agent", "plan", "{prompt}"),
                        List.of("--standalone", "run", "--archived", "--agent", "build", "{prompt}"),
                        List.of("--version"),
                        "-m",
                        null,
                        Map.ofEntries(
                                entry(TaskPhase.PLAN, 89),
                                entry(TaskPhase.DESIGN, 89),
                                entry(TaskPhase.CODE, 92),
                                entry(TaskPhase.REVIEW, 89),
                                entry(TaskPhase.EXPLORE, 88),
                                entry(TaskPhase.JUDGE, 88)
                        ),
                        List.of("code", "refactor", "tests"),
                        true
                )
        );
    }
}

package io.speedle.steam.patrol;

import io.speedle.steam.agent.AgentRegistry;
import io.speedle.steam.agent.CliRunner;
import io.speedle.steam.agent.CooldownStore;
import io.speedle.steam.model.AgentSpec;
import io.speedle.steam.model.TaskPhase;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/** Optional advisory-only triage; do not load workspace agent definitions or expose raw artifact text. */
public final class PatrolSummarizer {
    private static final AgentSpec AGENT = new AgentSpec("claude", "Claude Code", "anthropic", "claude",
            List.of("--bare", "--permission-mode", "plan", "--tools", "", "--strict-mcp-config",
                    "--mcp-config", "{\"mcpServers\":{}}", "--no-session-persistence", "-p"),
            List.of(), List.of("--version"), "--model", "haiku", Map.of(), List.of(), true);

    public String summarize(PatrolReport report) {
        // The explicit-spec constructor reads neither ~/.config/steam/agents.json nor a workspace
        // agents.json, so user overrides cannot re-enable tools or replace this hardened spec.
        var registry = new AgentRegistry(new CooldownStore(), List.of(AGENT), AgentRegistry.defaultSearchDirs());
        // Run outside the inspected workspace, with tools, MCP and session persistence disabled.
        var result = new CliRunner(registry).execute(AGENT, TaskPhase.EXPLORE, prompt(report),
                Path.of(System.getProperty("java.io.tmpdir")), false, null, Duration.ofSeconds(30), null);
        return result.isSuccess() && !result.stdout().isBlank()
                ? result.stdout().strip() : "unavailable (requires Claude Code with Haiku access)";
    }

    static String prompt(PatrolReport report) {
        // Only inspector-generated labels and fixed action suggestions. No subjects, hold reasons,
        // PR titles, subprocess output, paths, run contents or environment values.
        String findings = report.findings().stream()
                .map(f -> f.severity() + " " + f.category() + ": " + f.suggestedAction())
                .distinct().collect(Collectors.joining("\n"));
        return """
                Suggest up to three concise manual triage steps based only on these Steam patrol findings.
                Do not use tools or take action. Do not claim that any checks or repairs were performed.

                """ + findings;
    }
}

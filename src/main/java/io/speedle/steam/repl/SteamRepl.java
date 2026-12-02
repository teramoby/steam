package io.speedle.steam.repl;

import io.speedle.steam.agent.AgentRegistry;
import io.speedle.steam.agent.CooldownStore;
import io.speedle.steam.agent.TeamConfigStore;
import io.speedle.steam.model.AgentHealth;
import io.speedle.steam.model.AgentSpec;
import io.speedle.steam.model.CooldownEntry;
import io.speedle.steam.model.ExecutionResult;
import io.speedle.steam.model.ModelOptions;
import io.speedle.steam.model.RaceOutcome;
import io.speedle.steam.model.ReviewVerdict;
import io.speedle.steam.model.TaskNode;
import io.speedle.steam.model.TaskPhase;
import io.speedle.steam.model.TaskPlan;
import io.speedle.steam.model.TeamConfig;
import io.speedle.steam.orchestrator.OrchestratorEngine;
import io.speedle.steam.util.ConsoleUi;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.jline.reader.EndOfFileException;
import org.jline.reader.LineReader;
import org.jline.reader.LineReaderBuilder;
import org.jline.reader.UserInterruptException;
import org.jline.reader.impl.completer.StringsCompleter;
import org.jline.terminal.Terminal;
import org.jline.terminal.TerminalBuilder;

/**
 * Interactive multi-turn orchestration shell (`steam` or `steam repl`).
 */
public final class SteamRepl {
    private static final List<String> SLASH_COMMANDS = List.of(
            "/help", "/agents", "/team", "/coordinator", "/workers",
            "/cooldowns", "/clear-cooldowns",
            "/prefer", "/ask", "/plan", "/direct", "/race", "/review", "/clear", "/quit"
    );

    private final Path workspace;
    private final TeamConfigStore teamStore = new TeamConfigStore();
    private final AgentRegistry registry;
    private final CooldownStore cooldownStore;
    private final OrchestratorEngine engine;
    private final ConsoleUi ui;
    private final Set<String> allowedAgents;
    private final Duration timeout;
    private final List<String> backupCoordinators;
    private final int maxParallelWorkers;
    private String preferredAgent;
    private boolean crossReviewEnabled;
    private String coordinatorAgent;
    private final LinkedHashSet<String> workerAgents;
    private final Map<String, ModelOptions> coordinatorOptions;
    private final Map<String, ModelOptions> workerOptions;

    public SteamRepl(
            Path workspace,
            AgentRegistry registry,
            CooldownStore cooldownStore,
            OrchestratorEngine engine,
            ConsoleUi ui,
            Set<String> allowedAgents,
            String initialPreferredAgent,
            boolean crossReviewEnabled,
            Duration timeout
    ) {
        this(workspace, registry, cooldownStore, engine, ui, allowedAgents,
                initialPreferredAgent, crossReviewEnabled, timeout, TeamConfig.autoDefaults());
    }

    public SteamRepl(
            Path workspace,
            AgentRegistry registry,
            CooldownStore cooldownStore,
            OrchestratorEngine engine,
            ConsoleUi ui,
            Set<String> allowedAgents,
            String initialPreferredAgent,
            boolean crossReviewEnabled,
            Duration timeout,
            TeamConfig team
    ) {
        this.workspace = workspace;
        this.registry = registry;
        this.cooldownStore = cooldownStore;
        this.engine = engine;
        this.ui = ui;
        this.allowedAgents = allowedAgents;
        this.preferredAgent = initialPreferredAgent;
        this.crossReviewEnabled = crossReviewEnabled;
        this.timeout = timeout;
        TeamConfig effective = team == null ? TeamConfig.autoDefaults() : team;
        this.coordinatorAgent = effective.isAutoCoordinator() ? null : effective.coordinator();
        this.backupCoordinators = new ArrayList<>(effective.backupCoordinators());
        this.workerAgents = new LinkedHashSet<>(effective.workers());
        this.maxParallelWorkers = Math.max(1, effective.maxParallelWorkers());
        this.coordinatorOptions = effective.coordinatorOptions();
        this.workerOptions = effective.workerOptions();
    }

    public int runLoop() {
        printWelcomeBanner();
        List<String> history = new ArrayList<>();

        if (System.console() == null) {
            return runNonTtyLoop(history);
        }

        try (Terminal terminal = TerminalBuilder.builder().system(true).encoding(StandardCharsets.UTF_8).build()) {
            LineReader reader = LineReaderBuilder.builder()
                    .terminal(terminal)
                    .completer(new StringsCompleter(SLASH_COMMANDS))
                    .build();

            while (true) {
                String promptLabel = preferredAgent == null ? "steam> " : "steam[" + preferredAgent + "]> ";
                String line;
                try {
                    line = reader.readLine(promptLabel);
                } catch (UserInterruptException e) {
                    continue;
                } catch (EndOfFileException e) {
                    break;
                }
                if (!handleTurn(line, history)) {
                    break;
                }
            }
            return 0;
        } catch (Exception e) {
            return runNonTtyLoop(history);
        }
    }

    private int runNonTtyLoop(List<String> history) {
        try (BufferedReader br = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) {
                if (!handleTurn(line, history)) {
                    break;
                }
            }
            return 0;
        } catch (Exception e) {
            ui.error("repl", e.getMessage());
            return 1;
        }
    }

    private boolean handleTurn(String rawLine, List<String> history) {
        if (rawLine == null) {
            return false;
        }
        String input = rawLine.trim();
        if (input.isEmpty()) {
            return true;
        }
        if (input.equalsIgnoreCase("/quit") || input.equalsIgnoreCase("/exit") || input.equalsIgnoreCase("exit")) {
            return false;
        }
        if (input.equalsIgnoreCase("/help")) {
            printHelp();
            return true;
        }
        if (input.equalsIgnoreCase("/clear")) {
            history.clear();
            System.out.println("已清空当前会话上下文。");
            return true;
        }
        if (input.equalsIgnoreCase("/agents")) {
            printAgentsSummary();
            return true;
        }
        if (input.equalsIgnoreCase("/cooldowns")) {
            long now = Instant.now().getEpochSecond();
            List<CooldownEntry> cds = cooldownStore.listActive(now);
            if (cds.isEmpty()) {
                System.out.println("当前没有处于熔断冷却中的 CLI。");
            } else {
                for (CooldownEntry c : cds) {
                    System.out.printf("- %s: %s (剩余 %ds) — %s%n",
                            c.agentId(), c.kind(), c.remainingSeconds(now), c.reason());
                }
            }
            return true;
        }
        if (input.equalsIgnoreCase("/clear-cooldowns")) {
            cooldownStore.clearAll();
            System.out.println("已清除所有 CLI 的熔断冷却记录。");
            return true;
        }
        if (input.equalsIgnoreCase("/team")) {
            printTeam();
            return true;
        }
        if (input.equals("/coordinator") || input.startsWith("/coordinator ")) {
            String arg = input.substring("/coordinator".length()).trim();
            if (arg.isEmpty()) {
                System.out.println("Coordinator: " + coordinatorLabel());
                return true;
            }
            boolean auto = arg.equalsIgnoreCase("auto") || arg.equalsIgnoreCase("none");
            String next = null;
            if (!auto) {
                next = knownAgent(arg);
                if (next == null) {
                    ui.error("coordinator", "未知的 CLI id: " + arg + "（未做任何修改）");
                    return true;
                }
            }
            if (!persistRoster(auto ? "auto" : next, null)) {
                return true;
            }
            coordinatorAgent = next;
            if (auto) {
                System.out.println("Coordinator 已恢复为 auto（按 PLAN 特长自动选择，429 时故障转移）。已保存到项目团队配置。");
            } else {
                System.out.println("Coordinator: " + formatMember(coordinatorAgent, coordinatorOptions)
                        + "（遇 429/配额耗尽会自动切换备用 Coordinator）。已保存到项目团队配置。");
            }
            return true;
        }
        if (input.equals("/workers") || input.startsWith("/workers ")) {
            String arg = input.substring("/workers".length()).trim();
            if (arg.isEmpty()) {
                System.out.println("Workers: " + workersLabel());
                return true;
            }
            List<String> next = new ArrayList<>();
            if (!arg.equalsIgnoreCase("auto") && !arg.equalsIgnoreCase("none") && !arg.equalsIgnoreCase("all")) {
                for (String part : arg.split(",")) {
                    if (part == null || part.isBlank()) {
                        continue;
                    }
                    String id = knownAgent(part);
                    if (id == null) {
                        ui.error("workers", "未知的 CLI id: " + part.trim() + "（未做任何修改）");
                        return true;
                    }
                    if (!next.contains(id)) {
                        next.add(id);
                    }
                }
                if (next.isEmpty()) {
                    ui.error("workers", "未提供有效的 Worker CLI id（未做任何修改）");
                    return true;
                }
            }
            if (!persistRoster(null, next)) {
                return true;
            }
            workerAgents.clear();
            workerAgents.addAll(next);
            System.out.println("Workers: " + workersLabel() + "。已保存到项目团队配置。");
            return true;
        }
        if (input.startsWith("/prefer")) {
            String arg = input.substring("/prefer".length()).trim();
            if (arg.isEmpty() || arg.equalsIgnoreCase("auto") || arg.equalsIgnoreCase("none")) {
                preferredAgent = null;
                System.out.println("已恢复为按特长自动路由。");
            } else {
                preferredAgent = arg.toLowerCase(Locale.ROOT);
                System.out.println("已优先指定 CLI: " + preferredAgent + "（遇限流仍会自动故障转移）");
            }
            return true;
        }

        try {
            OrchestratorEngine.OrchestrationOptions baseOpts = currentOptions(false);
            if (input.startsWith("/ask ")) {
                String q = input.substring(5).trim();
                ExecutionResult res = engine.ask(q, history, baseOpts);
                System.out.println(res.stdout().trim());
                recordTurn(history, q, res.stdout());
            } else if (input.startsWith("/plan ")) {
                String g = input.substring(6).trim();
                TaskPlan plan = engine.plan(g, history, baseOpts);
                System.out.println("规划模式: " + plan.mode() + " — " + plan.summary());
                for (TaskNode t : plan.tasks()) {
                    System.out.printf("  [%s] %s (files=%s, dependsOn=%s)%n",
                            t.id(), t.title(), t.targetFiles(), t.dependsOn());
                }
            } else if (input.startsWith("/direct ")) {
                String g = input.substring(8).trim();
                OrchestratorEngine.RunOutcome out = engine.run(g, history, currentOptions(true));
                System.out.println(out.finalAnswer());
                recordTurn(history, g, out.finalAnswer());
            } else if (input.startsWith("/race ")) {
                String g = input.substring(6).trim();
                RaceOutcome raceOut = engine.race(g, baseOpts);
                System.out.printf("🏆 胜出工具: %s (评审: %s)%n理由: %s%n",
                        raceOut.winnerAgentId(), raceOut.judgeAgentId(), raceOut.rationale());
                recordTurn(history, g, raceOut.rationale());
            } else if (input.equals("/review") || input.startsWith("/review ")) {
                String base = input.length() > 7 ? input.substring(7).trim() : null;
                ReviewVerdict v = engine.reviewCurrentChanges(base, baseOpts);
                System.out.printf("[%s by %s] %s%n", v.decision(), v.reviewerAgentId(), v.summary());
                for (String issue : v.issues()) {
                    System.out.println("  - " + issue);
                }
            } else {
                OrchestratorEngine.RunOutcome out = engine.run(input, history, baseOpts);
                System.out.println(out.finalAnswer());
                recordTurn(history, input, out.finalAnswer());
            }
        } catch (Exception e) {
            ui.error("steam", e.getMessage());
        }
        return true;
    }

    private OrchestratorEngine.OrchestrationOptions currentOptions(boolean direct) {
        return new OrchestratorEngine.OrchestrationOptions(
                allowedAgents,
                preferredAgent,
                crossReviewEnabled,
                true,
                direct,
                maxParallelWorkers,
                2,
                2,
                true,
                timeout,
                coordinatorAgent,
                new LinkedHashSet<>(workerAgents),
                List.copyOf(backupCoordinators),
                coordinatorOptions,
                workerOptions
        );
    }

    private static void recordTurn(List<String> history, String userText, String reply) {
        String compactReply = reply == null ? "" : reply.replaceAll("\\s+", " ").trim();
        if (compactReply.length() > 240) {
            compactReply = compactReply.substring(0, 237) + "...";
        }
        history.add("User: " + userText + " | Outcome: " + compactReply);
    }

    private void printWelcomeBanner() {
        long now = Instant.now().getEpochSecond();
        List<String> healthyNames = registry.inspectFast().stream()
                .filter(h -> h.isHealthy(now))
                .map(h -> h.spec().id())
                .toList();
        System.out.println("steam 0.1.0 — Coordinator-Worker 多 LLM CLI 协同编排终端");
        System.out.println("工作目录: " + workspace);
        System.out.println("Coordinator: " + coordinatorLabel());
        System.out.println("Workers: " + workersLabel());
        System.out.println("在线可用 CLI: " + (healthyNames.isEmpty() ? "(无)" : String.join(", ", healthyNames)));
        System.out.println("直接输入任务开始多工具协作，输入 /help 查看指令，/quit 退出。");
    }

    private void printTeam() {
        long now = Instant.now().getEpochSecond();
        System.out.println("Coordinator: " + coordinatorLabel());
        System.out.println("Failover: " + (backupCoordinators.isEmpty()
                ? "(auto among healthy CLIs)"
                : formatBackupCoordinators()));
        System.out.println("Workers: " + workersLabel() + "  maxParallel=" + maxParallelWorkers);
        List<AgentHealth> health = registry.inspectFast();
        for (AgentHealth h : health) {
            if (!workerAgents.isEmpty() && workerAgents.stream().noneMatch(id -> id.equalsIgnoreCase(h.spec().id()))) {
                continue;
            }
            String state = !h.installed() ? "MISSING"
                    : (h.cooldown() != null && h.cooldown().isActive(now) ? "COOLDOWN" : "READY");
            System.out.printf("  %-12s %-18s %-10s CODE=%d PLAN=%d REVIEW=%d %s%n",
                    h.spec().id(),
                    h.spec().displayName(),
                    state,
                    h.spec().strengthFor(TaskPhase.CODE),
                    h.spec().strengthFor(TaskPhase.PLAN),
                    h.spec().strengthFor(TaskPhase.REVIEW),
                    h.spec().specialties());
        }
    }

    private String coordinatorLabel() {
        if (coordinatorAgent == null || coordinatorAgent.isBlank()) {
            return "auto";
        }
        String primary = formatMember(coordinatorAgent, coordinatorOptions);
        if (backupCoordinators.isEmpty()) {
            return primary;
        }
        return primary + " (failover: " + formatBackupCoordinators() + ")";
    }

    private String workersLabel() {
        if (workerAgents.isEmpty()) {
            return "all healthy CLIs";
        }
        List<String> labels = new ArrayList<>(workerAgents.size());
        for (String id : workerAgents) {
            labels.add(formatMember(id, workerOptions));
        }
        return String.join(", ", labels);
    }

    private String formatBackupCoordinators() {
        List<String> labels = new ArrayList<>(backupCoordinators.size());
        for (String id : backupCoordinators) {
            labels.add(formatMember(id, coordinatorOptions));
        }
        return String.join(" -> ", labels);
    }

    private static String formatMember(String id, Map<String, ModelOptions> optionsByAgent) {
        String opt = formatModelOptions(optionsByAgent.get(id));
        if (opt.isEmpty()) {
            return id;
        }
        return id + " " + opt;
    }

    private static String formatModelOptions(ModelOptions opts) {
        if (opts == null) {
            return "";
        }
        String model = opts.model() == null ? "" : opts.model().trim();
        String effort = opts.effort() == null ? "" : opts.effort().trim();
        if (model.isEmpty() && effort.isEmpty()) {
            return "";
        }
        List<String> parts = new ArrayList<>(2);
        if (!model.isEmpty()) {
            parts.add("model=" + model);
        }
        if (!effort.isEmpty()) {
            parts.add("effort=" + effort);
        }
        return "(" + String.join(", ", parts) + ")";
    }

    private String knownAgent(String raw) {
        return registry.findSpec(raw.trim()).map(AgentSpec::id).orElse(null);
    }

    /**
     * Writes only the explicit roster edit into the project team.json. The base is the stored
     * project file (or the user-level roster when none exists), never the session team, so
     * one-shot CLI overrides and their model options are not persisted. A null argument leaves that
     * field as saved; coordinator "auto" or an empty workers list resets it to auto.
     */
    private boolean persistRoster(String coordinator, List<String> workers) {
        try {
            TeamConfig base = teamStore.loadProjectEditBase(workspace);
            TeamConfig updated = new TeamConfig(
                    coordinator != null ? coordinator : base.coordinator(),
                    base.backupCoordinators(),
                    workers != null ? workers : base.workers(),
                    base.maxParallelWorkers(),
                    base.coordinatorOptions(),
                    base.workerOptions());
            teamStore.saveProject(workspace, updated);
            return true;
        } catch (java.io.IOException | RuntimeException e) {
            ui.error("team", "保存项目团队配置失败，当前会话团队保持不变: " + e.getMessage());
            return false;
        }
    }

    private void printAgentsSummary() {
        long now = Instant.now().getEpochSecond();
        for (AgentHealth h : registry.inspectFast()) {
            String state = !h.installed() ? "MISSING"
                    : (h.cooldown() != null && h.cooldown().isActive(now)
                    ? "COOLDOWN(" + h.cooldown().remainingSeconds(now) + "s)"
                    : "READY");
            System.out.printf("  %-8s %-18s %-16s %s%n",
                    h.spec().id(), h.spec().displayName(), state,
                    h.resolvedPath() == null ? "-" : h.resolvedPath());
        }
    }

    private static void printHelp() {
        System.out.println("""
                可用交互命令:
                  直接输入自然语言     智能分流（提问走只读探查；开发指令走规划 + Git Worktree 实现 + 异构交叉审查 + 合入）
                  /ask <问题>          强制只读快速提问（自动故障转移）
                  /plan <目标>         仅预览 DAG 子任务拆解，不修改文件
                  /direct <修改指令>   跳过拆解，直接单任务在隔离 Worktree 实现 + 异构审查
                  /race <难题或需求>   多 CLI 并行在独立 Worktree 竞速实现，由独立裁判择优合入
                  /review [baseRef]    对当前工作区未提交变更或指定基准运行独立代码审查
                  /agents              查看本机已发现的 LLM CLI 与实时健康状态
                  /team                查看 Coordinator、故障转移链与 Workers 池（健康状态与特长分）
                  /coordinator <id|auto>  指定并保存 Coordinator（规划/探查/审查）到 .steam/team.json。auto 按 PLAN 特长选择
                  /workers <id1,id2|auto> 指定并保存 Worker 池到 .steam/team.json。auto 表示所有健康 CLI
                  /prefer <id|auto>    优先指定主用 CLI（如 /prefer kiro 或 /prefer auto）
                  /cooldowns           查看处于 429/配额熔断冷却中的 CLI
                  /clear-cooldowns     一键解除所有熔断冷却记录
                  /clear               清空当前多轮对话上下文
                  /quit                退出交互终端""");
    }
}

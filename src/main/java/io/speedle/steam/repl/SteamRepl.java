package io.speedle.steam.repl;

import io.speedle.steam.agent.AgentRegistry;
import io.speedle.steam.agent.CooldownStore;
import io.speedle.steam.agent.DeepSeekClient;
import io.speedle.steam.agent.IntakeAgent;
import io.speedle.steam.agent.PromptRulesLoader;
import io.speedle.steam.agent.TeamConfigStore;
import io.speedle.steam.agent.TerminalText;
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
import io.speedle.steam.orchestrator.TaskInboxStore;
import io.speedle.steam.model.CoordinatorTurn;
import io.speedle.steam.util.ConsoleUi;
import io.speedle.steam.util.TaskInboxText;
import io.speedle.steam.util.RagExtractor;
import java.io.BufferedReader;
import java.io.PrintStream;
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
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;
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
            "/help", "/agents", "/team", "/coordinator", "/workers", "/tell", "/inbox", "/withdraw",
            "/rules", "/cooldowns", "/clear-cooldowns",
            "/prefer", "/ask", "/plan", "/direct", "/run", "/race", "/review", "/clear", "/quit"
    );

    /** Starts the coordinator-worker run. Kept as a seam so tests can observe the handoff. */
    @FunctionalInterface
    interface RunStep {
        OrchestratorEngine.RunOutcome run(String goal, List<String> history,
                OrchestratorEngine.OrchestrationOptions opts) throws Exception;
    }

    /**
     * Run step that also reports the inbox registration of the run it started, so inbox commands
     * typed while that run is active address exactly that run with its in-process credential.
     */
    @FunctionalInterface
    interface TrackedRunStep {
        OrchestratorEngine.RunOutcome run(String goal, List<String> history,
                OrchestratorEngine.OrchestrationOptions opts,
                OrchestratorEngine.RunRegistrationListener onRegistered) throws Exception;
    }

    private static final String RUN_ACTIVE_MESSAGE = "A run is in progress; until it finishes only /tell, "
            + "/withdraw, /inbox, /help and /quit are available. / 运行进行中，结束前仅可使用 /tell、/withdraw、"
            + "/inbox、/help 与 /quit。";

    /** Inbox registration of the active run: its run ID and the in-process credential for that run only. */
    private record Registration(String runId, TaskInboxStore.OperatorCredential operator) {}

    /** The one engine run this REPL started. Created and retired only on the input thread. */
    private static final class ActiveRun {
        final String goal;
        final CompletableFuture<OrchestratorEngine.RunOutcome> done = new CompletableFuture<>();
        /**
         * One-shot: completed by the run thread with this run's inbox registration, or with null when
         * the run ends (normally, by failure, or without starting) before registering one.
         */
        final CompletableFuture<Registration> registered = new CompletableFuture<>();

        ActiveRun(String goal) {
            this.goal = goal;
        }
    }

    private static TrackedRunStep tracked(RunStep step) {
        return step == null ? null : (goal, history, opts, onRegistered) -> step.run(goal, history, opts);
    }

    private static TrackedRunStep engineStep(OrchestratorEngine engine) {
        return (goal, history, opts, onRegistered) -> engine.run(goal, history, opts, onRegistered);
    }

    /** Reads one confirmation line. Returns null at end of input. */
    @FunctionalInterface
    private interface LineSource {
        String read(String prompt);
    }

    private final IntakeAgent intake;
    private final TrackedRunStep runStep;
    private LineSource lines;
    /**
     * Piped (non-TTY) input: a turn that cannot run beside the active run waits for it, preserving
     * sequential batch behavior. Interactive terminals reject such turns instead. Input thread only.
     */
    private boolean serialInput;
    /** At most one active run; read and replaced only on the input thread. */
    private ActiveRun activeRun;
    /**
     * Set only while the JLine reader is live: the run thread prints its final answer through it
     * ({@code LineReader::printAbove}) so a line being typed at the prompt is redrawn, not overwritten.
     */
    private volatile Consumer<String> resultSink;
    private final Path workspace;
    private final TeamConfigStore teamStore = new TeamConfigStore();
    private final PromptRulesLoader rulesLoader;
    private final AgentRegistry registry;
    private final CooldownStore cooldownStore;
    private final OrchestratorEngine engine;
    private final ConsoleUi ui;
    private final Set<String> allowedAgents;
    private final Duration timeout;
    private final Duration stallTimeout;
    private final List<String> backupCoordinators;
    private final int maxParallelWorkers;
    private String preferredAgent;
    private boolean crossReviewEnabled;
    private String coordinatorAgent;
    private final LinkedHashSet<String> workerAgents;
    private final Map<String, ModelOptions> coordinatorOptions;
    private final Map<String, ModelOptions> workerOptions;
    private final Map<String, Integer> workerLimits;
    private final OrchestratorEngine.DesignGateMode designGateMode;
    private final int maxDesignRounds;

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
        this(workspace, registry, cooldownStore, engine, ui, allowedAgents,
                initialPreferredAgent, crossReviewEnabled, timeout, null, team);
    }

    public SteamRepl(
            Path workspace, AgentRegistry registry, CooldownStore cooldownStore, OrchestratorEngine engine,
            ConsoleUi ui, Set<String> allowedAgents, String initialPreferredAgent, boolean crossReviewEnabled,
            Duration timeout, Duration stallTimeout, TeamConfig team
    ) {
        this(workspace, registry, cooldownStore, engine, ui, allowedAgents,
                initialPreferredAgent, crossReviewEnabled, timeout, stallTimeout, team,
                OrchestratorEngine.DesignGateMode.AUTO, 3);
    }

    /**
     * CLI entry that propagates {@code --require-design} / {@code --skip-design} /
     * {@code --max-design-rounds} into interactive runs, along with the stall timeout.
     */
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
            TeamConfig team,
            OrchestratorEngine.DesignGateMode designGateMode,
            int maxDesignRounds
    ) {
        this(workspace, registry, cooldownStore, engine, ui, allowedAgents,
                initialPreferredAgent, crossReviewEnabled, timeout, null, team,
                designGateMode, maxDesignRounds);
    }

    public SteamRepl(
            Path workspace, AgentRegistry registry, CooldownStore cooldownStore, OrchestratorEngine engine,
            ConsoleUi ui, Set<String> allowedAgents, String initialPreferredAgent, boolean crossReviewEnabled,
            Duration timeout, Duration stallTimeout, TeamConfig team,
            OrchestratorEngine.DesignGateMode designGateMode, int maxDesignRounds
    ) {
        this(workspace, registry, cooldownStore, engine, ui, allowedAgents,
                initialPreferredAgent, crossReviewEnabled, timeout, team, createIntake(workspace),
                engineStep(engine), new PromptRulesLoader(),
                designGateMode, maxDesignRounds, stallTimeout);
    }

    /** A null intake keeps the original behavior without a DeepSeek key: every turn goes to the engine. */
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
            TeamConfig team,
            IntakeAgent intake
    ) {
        this(workspace, registry, cooldownStore, engine, ui, allowedAgents,
                initialPreferredAgent, crossReviewEnabled, timeout, team, intake,
                OrchestratorEngine.DesignGateMode.AUTO, 3);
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
            TeamConfig team,
            IntakeAgent intake,
            OrchestratorEngine.DesignGateMode designGateMode,
            int maxDesignRounds
    ) {
        this(workspace, registry, cooldownStore, engine, ui, allowedAgents,
                initialPreferredAgent, crossReviewEnabled, timeout, team, intake,
                engineStep(engine), new PromptRulesLoader(),
                designGateMode, maxDesignRounds, (Duration) null);
    }

    SteamRepl(
            Path workspace,
            AgentRegistry registry,
            CooldownStore cooldownStore,
            OrchestratorEngine engine,
            ConsoleUi ui,
            Set<String> allowedAgents,
            String initialPreferredAgent,
            boolean crossReviewEnabled,
            Duration timeout,
            TeamConfig team,
            IntakeAgent intake,
            RunStep runStep
    ) {
        this(workspace, registry, cooldownStore, engine, ui, allowedAgents,
                initialPreferredAgent, crossReviewEnabled, timeout, team, intake, runStep,
                new PromptRulesLoader(), OrchestratorEngine.DesignGateMode.AUTO, 3);
    }

    SteamRepl(
            Path workspace,
            AgentRegistry registry,
            CooldownStore cooldownStore,
            OrchestratorEngine engine,
            ConsoleUi ui,
            Set<String> allowedAgents,
            String initialPreferredAgent,
            boolean crossReviewEnabled,
            Duration timeout,
            TeamConfig team,
            IntakeAgent intake,
            RunStep runStep,
            OrchestratorEngine.DesignGateMode designGateMode,
            int maxDesignRounds
    ) {
        this(workspace, registry, cooldownStore, engine, ui, allowedAgents,
                initialPreferredAgent, crossReviewEnabled, timeout, team, intake, runStep,
                new PromptRulesLoader(), designGateMode, maxDesignRounds);
    }

    SteamRepl(
            Path workspace,
            AgentRegistry registry,
            CooldownStore cooldownStore,
            OrchestratorEngine engine,
            ConsoleUi ui,
            Set<String> allowedAgents,
            String initialPreferredAgent,
            boolean crossReviewEnabled,
            Duration timeout,
            TeamConfig team,
            IntakeAgent intake,
            RunStep runStep,
            PromptRulesLoader rulesLoader
    ) {
        this(workspace, registry, cooldownStore, engine, ui, allowedAgents,
                initialPreferredAgent, crossReviewEnabled, timeout, team, intake, runStep,
                rulesLoader, OrchestratorEngine.DesignGateMode.AUTO, 3);
    }

    SteamRepl(
            Path workspace,
            AgentRegistry registry,
            CooldownStore cooldownStore,
            OrchestratorEngine engine,
            ConsoleUi ui,
            Set<String> allowedAgents,
            String initialPreferredAgent,
            boolean crossReviewEnabled,
            Duration timeout,
            TeamConfig team,
            IntakeAgent intake,
            RunStep runStep,
            PromptRulesLoader rulesLoader,
            OrchestratorEngine.DesignGateMode designGateMode,
            int maxDesignRounds
    ) {
        this(workspace, registry, cooldownStore, engine, ui, allowedAgents,
                initialPreferredAgent, crossReviewEnabled, timeout, team, intake, tracked(runStep),
                rulesLoader, designGateMode, maxDesignRounds, (Duration) null);
    }

    /** Test seam: a REPL with no engine whose runs go through {@code runStep}. */
    SteamRepl(Path workspace, ConsoleUi ui, PromptRulesLoader rulesLoader, TrackedRunStep runStep) {
        this(workspace, null, null, null, ui, Set.of(), null, true, Duration.ofSeconds(5),
                TeamConfig.autoDefaults(), null, runStep, rulesLoader,
                OrchestratorEngine.DesignGateMode.AUTO, 3, (Duration) null);
    }

    private SteamRepl(
            Path workspace, AgentRegistry registry, CooldownStore cooldownStore, OrchestratorEngine engine,
            ConsoleUi ui, Set<String> allowedAgents, String initialPreferredAgent, boolean crossReviewEnabled,
            Duration timeout, TeamConfig team, IntakeAgent intake, TrackedRunStep runStep, PromptRulesLoader rulesLoader,
            OrchestratorEngine.DesignGateMode designGateMode, int maxDesignRounds,
            Duration stallTimeout
    ) {
        this.intake = intake;
        this.runStep = runStep;
        this.workspace = workspace;
        this.registry = registry;
        this.cooldownStore = cooldownStore;
        this.engine = engine;
        this.ui = ui;
        this.allowedAgents = allowedAgents;
        this.preferredAgent = initialPreferredAgent;
        this.crossReviewEnabled = crossReviewEnabled;
        this.timeout = timeout;
        this.stallTimeout = stallTimeout;
        this.rulesLoader = rulesLoader == null ? new PromptRulesLoader() : rulesLoader;
        TeamConfig effective = team == null ? TeamConfig.autoDefaults() : team;
        this.coordinatorAgent = effective.isAutoCoordinator() ? null : effective.coordinator();
        this.backupCoordinators = new ArrayList<>(effective.backupCoordinators());
        this.workerAgents = new LinkedHashSet<>(effective.workers());
        this.maxParallelWorkers = Math.max(1, effective.maxParallelWorkers());
        this.coordinatorOptions = effective.coordinatorOptions();
        this.workerOptions = effective.workerOptions();
        this.workerLimits = effective.workerLimits();
        this.designGateMode = designGateMode == null
                ? OrchestratorEngine.DesignGateMode.AUTO
                : designGateMode;
        this.maxDesignRounds = Math.max(1, maxDesignRounds);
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
            lines = prompt -> {
                try {
                    return reader.readLine(prompt);
                } catch (UserInterruptException e) {
                    return "";
                } catch (EndOfFileException e) {
                    return null;
                }
            };
            serialInput = false;
            // Background telemetry and the final answer go above the live prompt while it is editable.
            ui.attachLineSink(reader::printAbove);
            resultSink = reader::printAbove;
            try {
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
            } finally {
                try {
                    awaitActiveRun(history);
                } finally {
                    resultSink = null;
                    ui.detachLineSink();
                }
            }
            return 0;
        } catch (Exception e) {
            return runNonTtyLoop(history);
        }
    }

    private int runNonTtyLoop(List<String> history) {
        try (BufferedReader br = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8))) {
            return runLines(br, history);
        } catch (Exception e) {
            ui.error("repl", e.getMessage());
            return 1;
        }
    }

    /** Reads turns line by line. Confirmation prompts read from the same input. */
    int runLines(BufferedReader br, List<String> history) {
        lines = prompt -> {
            System.out.print(prompt);
            System.out.flush();
            try {
                return br.readLine();
            } catch (java.io.IOException e) {
                return null;
            }
        };
        serialInput = true;
        try {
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
        } finally {
            // End of input and /quit both wait for the started run, as the synchronous REPL did.
            awaitActiveRun(history);
        }
    }

    /**
     * Starts {@code goal} on a background run thread so the input thread keeps serving inbox
     * commands. At most one run is active; the run gets a history snapshot and the options computed
     * now, and its outcome is recorded into {@code history} only on the input thread.
     */
    private void startRun(String goal, List<String> history, OrchestratorEngine.OrchestrationOptions opts) {
        reconcileRun(history);
        if (activeRun != null) {
            System.out.println(RUN_ACTIVE_MESSAGE);
            return;
        }
        List<String> snapshot = List.copyOf(history);
        ActiveRun run = new ActiveRun(goal);
        Runnable body = () -> {
            try {
                OrchestratorEngine.RunOutcome out;
                try {
                    out = runStep.run(goal, snapshot, opts, (runId, operator) -> {
                        if (runId != null && operator != null) {
                            run.registered.complete(new Registration(runId, operator));
                        }
                    });
                } finally {
                    // Every exit of the run step releases inbox commands waiting for a registration.
                    run.registered.complete(null);
                }
                Consumer<String> sink = resultSink;
                if (sink != null) {
                    sink.accept(String.valueOf(out.finalAnswer()));
                } else {
                    System.out.println(out.finalAnswer());
                    System.out.flush();
                }
                run.done.complete(out);
            } catch (Throwable e) {
                try {
                    ui.error("steam", e.getMessage());
                } finally {
                    run.done.completeExceptionally(e);
                }
            }
        };
        activeRun = run;
        try {
            Thread.ofPlatform().name("steam-repl-run").daemon(true).start(body);
        } catch (RuntimeException | Error e) {
            activeRun = null;
            run.registered.complete(null);
            run.done.completeExceptionally(e);
            ui.error("steam", "Could not start the run: " + e.getMessage());
        }
    }

    /** Input thread only: retires a finished run and records its outcome in the session history. */
    private void reconcileRun(List<String> history) {
        ActiveRun run = activeRun;
        if (run == null || !run.done.isDone()) {
            return;
        }
        activeRun = null;
        if (!run.done.isCompletedExceptionally()) {
            OrchestratorEngine.RunOutcome out = run.done.join();
            recordTurn(history, run.goal, out.finalAnswer());
        }
    }

    /** Input thread only: waits for the active run, then reconciles it. */
    private void awaitActiveRun(List<String> history) {
        ActiveRun run = activeRun;
        if (run == null) {
            return;
        }
        if (!run.done.isDone()) {
            System.out.println("等待当前运行结束… / Waiting for the active run to finish...");
            System.out.flush();
        }
        try {
            run.done.join();
        } catch (RuntimeException ignored) {
            // The run thread already reported the failure.
        }
        reconcileRun(history);
    }

    private boolean runInProgress(List<String> history) {
        reconcileRun(history);
        return activeRun != null;
    }

    private boolean handleTurn(String rawLine, List<String> history) {
        if (rawLine == null) {
            return false;
        }
        reconcileRun(history);
        // The run active at dispatch, captured once: inbox commands keep addressing it even if it
        // completes while they are handled, and never re-reconcile into idle (latest-run) routing.
        ActiveRun dispatchRun = activeRun;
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
        String[] inboxCommand = input.split("\\s+", 3);
        if (inboxCommand[0].equals("/tell") || inboxCommand[0].equals("/inbox")
                || inboxCommand[0].equals("/withdraw")) {
            handleInboxCommand(inboxCommand, dispatchRun);
            return true;
        }
        if (runInProgress(history)) {
            // Never start a second run or change run options beside the active one.
            if (!serialInput) {
                System.out.println(RUN_ACTIVE_MESSAGE);
                return true;
            }
            awaitActiveRun(history);
        }
        if (input.equalsIgnoreCase("/clear")) {
            history.clear();
            if (intake != null) {
                intake.clearHistory();
            }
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
        if (input.equalsIgnoreCase("/rules")) {
            printRules();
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
                startRun(g, history, currentOptions(true));
            } else if (input.equals("/run")) {
                System.out.println("用法 / Usage: /run <目标 / goal>");
            } else if (input.startsWith("/run ")) {
                confirmAndRun(input.substring(5).trim(), history, baseOpts);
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
                if (!input.startsWith("/")) {
                    System.out.println("已收到 / Received");
                    System.out.flush();
                    if (intake != null) {
                        intakeTurn(input, history, baseOpts);
                        return true;
                    }
                }
                startRun(input, history, baseOpts);
            }
        } catch (Exception e) {
            ui.error("steam", e.getMessage());
        }
        return true;
    }

    private static IntakeAgent createIntake(Path workspace) {
        String key = System.getenv("DEEPSEEK_API_KEY");
        if (key == null || key.isBlank()) {
            return null;
        }
        return new IntakeAgent(new DeepSeekClient(key), RagExtractor.extract(workspace));
    }

    /** Streams the intake reply as it decodes. Failures and a differing final reply are always shown. */
    private CoordinatorTurn converse(String text, List<String> history) {
        return converse(text, history, null);
    }

    /**
     * Streams the intake reply. When {@code currentPendingGoal} is non-blank (confirmation follow-up),
     * passes it as per-call context so DeepSeek sees the goal that {@code /run} never recorded.
     */
    private CoordinatorTurn converse(String text, List<String> history, String currentPendingGoal) {
        PrintStream out = System.out;
        StringBuilder shown = new StringBuilder();
        Consumer<String> onDelta = delta -> {
            shown.append(delta);
            out.print(delta);
            out.flush();
        };
        CoordinatorTurn turn = currentPendingGoal == null || currentPendingGoal.isBlank()
                ? intake.converse(text, history, onDelta)
                : intake.converse(text, history, currentPendingGoal, onDelta);
        String reply = turn.reply() == null ? "" : turn.reply();
        String streamed = shown.toString();
        if (turn.succeeded()) {
            if (streamed.isEmpty()) {
                out.println(reply);
            } else if (reply.equals(streamed)) {
                out.println();
            } else if (reply.startsWith(streamed)) {
                out.println(reply.substring(streamed.length()));
            } else {
                out.println();
                out.println(reply);
            }
            out.flush();
        } else {
            if (!streamed.isEmpty()) {
                out.println();
                out.flush();
            }
            ui.error("intake", reply);
        }
        return turn;
    }

    private void intakeTurn(String input, List<String> history,
            OrchestratorEngine.OrchestrationOptions opts) throws Exception {
        CoordinatorTurn turn = converse(input, history);
        if (!turn.succeeded()) {
            return;
        }
        if (turn.action() == CoordinatorTurn.Action.PLAN && turn.planGoal() != null) {
            confirmAndRun(turn.planGoal(), history, opts);
        } else {
            recordTurn(history, input, turn.reply());
        }
    }

    /** Shows the goal and starts the engine only after an explicit yes. Other input is treated as a question. */
    private void confirmAndRun(String goal, List<String> history,
            OrchestratorEngine.OrchestrationOptions opts) throws Exception {
        if (goal == null || goal.isBlank()) {
            System.out.println("用法 / Usage: /run <目标 / goal>");
            return;
        }
        String pending = goal.strip();
        boolean showGoal = true;
        while (true) {
            if (showGoal) {
                System.out.println("交给 Coordinator 规划并由 Workers 执行 / Handing off to coordinator: "
                        + coordinatorLabel());
                System.out.println("目标 / Goal: " + pending);
            }
            showGoal = false;
            String answer = lines == null ? null : lines.read("确认执行？Run this plan? [y/N] ");
            if (answer == null) {
                System.out.println();
                System.out.println("输入已结束，已取消，未启动任何 Worker。 / Input ended, cancelled, no workers started.");
                return;
            }
            String reply = answer.strip();
            String lower = reply.toLowerCase(Locale.ROOT);
            // Exact whole-line affirmatives only — sentences, negations and free text do not start work.
            if (Set.of("y", "yes", "是", "是的", "确认", "好", "好的", "执行", "ok", "confirm")
                    .contains(lower)) {
                // Confirmation stays on the input thread; only the confirmed run goes to the background.
                startRun(pending, history, opts);
                return;
            }
            if (Set.of("", "n", "no", "cancel", "否", "取消").contains(lower)) {
                System.out.println("已取消，未启动任何 Worker。 / Cancelled, no workers started.");
                return;
            }
            if (intake == null) {
                System.out.println("请回复 y 确认或 n 取消。 / Reply y to confirm or n to cancel.");
                continue;
            }
            // Pass the live pending goal: /run skipped intake, so DeepSeek has never seen it otherwise.
            CoordinatorTurn turn = converse(reply, history, pending);
            if (!turn.succeeded()) {
                continue;
            }
            if (turn.action() == CoordinatorTurn.Action.PLAN && turn.planGoal() != null
                    && !turn.planGoal().strip().equals(pending)) {
                pending = turn.planGoal().strip();
                showGoal = true;
            } else if (turn.action() == CoordinatorTurn.Action.CHAT) {
                recordTurn(history, reply, turn.reply());
            }
        }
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
                workerOptions,
                designGateMode,
                maxDesignRounds,
                stallTimeout,
                workerLimits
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
            String state = h.configurationError() != null ? "CONFIG ERR" : !h.installed() ? "MISSING"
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

    private void printRules() {
        PromptRulesLoader.LoadedRules loaded = rulesLoader.load(workspace);
        if (loaded.sources().isEmpty()) {
            System.out.println("No rules files configured.");
            System.out.println("Looked for:");
            System.out.println("  global:  "
                    + TerminalText.sanitize(rulesLoader.globalFile().toAbsolutePath().normalize().toString()));
            System.out.println("  project: "
                    + TerminalText.sanitize(rulesLoader.projectFile(workspace).toString()));
            return;
        }
        System.out.println("Active rule sources (global first, then project):");
        for (PromptRulesLoader.RuleSource source : loaded.sources()) {
            System.out.printf("  - %-7s %s (%d chars%s)%n",
                    source.scope(),
                    TerminalText.sanitize(source.path() == null ? "" : source.path().toString()),
                    source.charCount(),
                    source.truncated() ? ", truncated" : "");
        }
        if (loaded.truncated()) {
            System.out.println("Note: assembled rules were truncated to fit the character bound.");
        }
        System.out.println();
        if (!loaded.hasInjectableText()) {
            System.out.println("Rules sources were found but none fit within the character bound.");
            return;
        }
        System.out.println("Effective assembled rules:");
        System.out.println(TerminalText.sanitize(loaded.combinedText()));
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
                    base.workerOptions(),
                    base.workerLimits());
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
            String state = h.configurationError() != null ? "CONFIG ERR" : !h.installed() ? "MISSING"
                    : (h.cooldown() != null && h.cooldown().isActive(now)
                    ? "COOLDOWN(" + h.cooldown().remainingSeconds(now) + "s)"
                    : "READY");
            System.out.printf("  %-8s %-18s %-16s %s%n",
                    h.spec().id(), h.spec().displayName(), state,
                    h.resolvedPath() == null ? "-" : h.resolvedPath());
        }
    }

    /**
     * Serves an inbox command against {@code dispatchRun}, the run active when the command was
     * dispatched (null when idle). That run stays the target even if it completes meanwhile; the
     * store rejects late writes to a finished run instead of falling back to the latest run on disk.
     */
    private void handleInboxCommand(String[] parts, ActiveRun dispatchRun) {
        boolean tell = parts[0].equals("/tell");
        boolean withdraw = parts[0].equals("/withdraw");
        if ((tell && parts.length != 3) || (withdraw && parts.length != 3) || (!tell && !withdraw && parts.length > 2)) {
            ui.error("inbox", tell ? "Usage: /tell <taskId> <message>"
                    : withdraw ? "Usage: /withdraw <taskId> <seq>" : "Usage: /inbox [taskId]");
            return;
        }
        // Validate arguments before any wait so a malformed command never blocks on the run.
        int sequence = 0;
        if (withdraw) {
            try {
                sequence = Integer.parseInt(parts[2].strip());
            } catch (NumberFormatException e) {
                ui.error("inbox", "Directive sequence must be a positive number.");
                return;
            }
        }
        // While this REPL's run is active, address exactly that run, never whichever run is latest.
        Registration active = null;
        if (dispatchRun != null) {
            active = serialInput ? awaitRegistration(dispatchRun) : dispatchRun.registered.getNow(null);
            if (active == null) {
                if (serialInput) {
                    System.out.println("当前运行已结束且未注册任务收件箱，" + parts[0] + " 未执行。 / The active run "
                            + "ended without registering a task inbox; " + parts[0] + " was not applied.");
                } else {
                    System.out.println("当前运行尚未就绪（任务收件箱未注册），请在运行就绪后重试 " + parts[0]
                            + "。 / The active run is not ready yet (its task inbox is not registered); retry "
                            + parts[0] + " when the run is ready.");
                }
                return;
            }
        }
        var store = new TaskInboxStore(workspace);
        try {
            String runId = active != null ? active.runId() : store.resolveRunId(null);
            if (tell) {
                Path path = store.inboxPath(runId, parts[1]);
                var message = store.append(runId, parts[1], parts[2], operatorFor(runId, active));
                System.out.println(TaskInboxText.sent(message.sequence(), path));
            } else if (withdraw) {
                store.inboxPath(runId, parts[1]);
                var result = store.withdraw(runId, parts[1], sequence, operatorFor(runId, active));
                System.out.println(TaskInboxText.withdrawn(parts[1], result.sequence(), result.alreadyWithdrawn()));
            } else {
                var statuses = parts.length == 1 ? store.statuses(runId) : List.of(store.status(runId, parts[1]));
                System.out.print(TaskInboxText.format(runId, statuses));
            }
        } catch (java.io.IOException | RuntimeException e) {
            String detail = e.getMessage() == null || e.getMessage().isBlank()
                    ? e.getClass().getSimpleName() : e.getMessage();
            String text = TerminalText.sanitize(detail);
            ui.error("inbox", text.length() > 400 ? text.substring(0, 397) + "..." : text);
        }
    }

    /**
     * Piped input only: blocks the input thread until {@code run} registers its task inbox or ends
     * without one (null). Never re-resolves the latest run on disk.
     */
    private static Registration awaitRegistration(ActiveRun run) {
        if (!run.registered.isDone()) {
            System.out.println("等待当前运行注册任务收件箱… / Waiting for the active run to register its task inbox...");
            System.out.flush();
        }
        return run.registered.join();
    }

    /**
     * Operator proof for signing in the REPL. For this REPL's active run it is that run's in-process
     * credential, bound to its run ID. Otherwise it is the in-process authorization of a run that this
     * REPL's engine started and that is still active. The REPL never reads an operator token from the
     * environment, so it never gains authority over a run started elsewhere; the store fails closed
     * when this returns null.
     */
    private TaskInboxStore.OperatorCredential operatorFor(String runId, Registration active) {
        if (active != null) {
            return active.runId().equals(runId) ? active.operator() : null;
        }
        return engine == null ? null : engine.inProcessOperatorAuthorization(runId).orElse(null);
    }

    private static void printHelp() {
        System.out.println("""
                可用交互命令:
                  直接输入自然语言     每轮先打印「已收到 / Received」。有密钥时走 DeepSeek：CHAT 仅回复；PLAN 经明确确认后再交给 Coordinator。无密钥时回执后仍按原逻辑分流（提问探查 / 开发指令规划执行）
                  /ask <问题>          强制只读快速提问（自动故障转移）
                  /plan <目标>         仅预览 DAG 子任务拆解，不修改文件
                  /direct <修改指令>   跳过拆解，直接单任务在隔离 Worktree 实现 + 异构审查
                  /run <目标>          不经 DeepSeek，经明确确认后交给 Coordinator 规划并执行
                  /race <难题或需求>   多 CLI 并行在独立 Worktree 竞速实现，由独立裁判择优合入
                  /review [baseRef]    对当前工作区未提交变更或指定基准运行独立代码审查
                  /tell <taskId> <消息>  向本 REPL 启动的运行中的任务发送指令（仅限本会话启动的运行；不读取环境变量令牌）
                  /withdraw <taskId> <seq>  撤回尚未 ACK 的指令（同样仅限本会话启动的运行）
                  /inbox [taskId]      查看最近一次运行的指令、ACK、撤回状态和待确认数量（只读，无需授权）
                                       其他终端启动的运行请使用 steam tell / steam inbox --withdraw 加 --operator-token-stdin。
                                       / Other runs: use steam tell or steam inbox --withdraw with --operator-token-stdin.
                                       本 REPL 的运行在后台执行；运行期间 /tell、/withdraw、/inbox 指向该运行，
                                       其余命令需等待运行结束。 / While this REPL's run is active, these address that run.
                  /agents              查看本机已发现的 LLM CLI 与实时健康状态
                  /team                查看 Coordinator、故障转移链与 Workers 池（健康状态与特长分）
                  /coordinator <id|auto>  指定并保存 Coordinator（规划/探查/审查）到 .steam/team.json。auto 按 PLAN 特长选择
                  /workers <id1,id2|auto> 指定并保存 Worker 池到 .steam/team.json。auto 表示所有健康 CLI
                  /rules               查看生效的全局 / 项目共享规则（~/.config/steam/rules.md 与 .steam/rules.md）
                  /prefer <id|auto>    优先指定主用 CLI（如 /prefer kiro 或 /prefer auto）
                  /cooldowns           查看处于 429/配额熔断冷却中的 CLI
                  /clear-cooldowns     一键解除所有熔断冷却记录
                  /clear               清空当前多轮对话上下文
                  /quit                退出交互终端""");
    }
}

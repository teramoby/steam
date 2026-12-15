package io.speedle.steam.cli;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import io.speedle.steam.agent.AgentRegistry;
import io.speedle.steam.agent.CliRunner;
import io.speedle.steam.agent.IsolationPolicy;
import io.speedle.steam.agent.WorkerFailureStore;
import io.speedle.steam.agent.CooldownStore;
import io.speedle.steam.agent.PromptRulesLoader;
import io.speedle.steam.agent.TeamConfigStore;
import io.speedle.steam.agent.TeamConfigStore.EffectiveTeam;
import io.speedle.steam.agent.TerminalText;
import io.speedle.steam.model.AgentHealth;
import io.speedle.steam.model.AgentSpec;
import io.speedle.steam.model.CooldownEntry;
import io.speedle.steam.model.ModelOptions;
import io.speedle.steam.model.TeamConfig;
import io.speedle.steam.model.ExecutionResult;
import io.speedle.steam.model.RaceOutcome;
import io.speedle.steam.model.ReviewVerdict;
import io.speedle.steam.model.TaskPhase;
import io.speedle.steam.model.TaskPlan;
import io.speedle.steam.orchestrator.OrchestratorEngine;
import io.speedle.steam.orchestrator.TaskInboxStore;
import io.speedle.steam.repl.SteamRepl;
import io.speedle.steam.util.ConsoleUi;
import io.speedle.steam.util.TaskInboxText;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import picocli.AutoComplete;
import picocli.CommandLine;
import picocli.CommandLine.Command;
import picocli.CommandLine.Mixin;
import picocli.CommandLine.Model.CommandSpec;
import picocli.CommandLine.Option;
import picocli.CommandLine.Parameters;
import picocli.CommandLine.Spec;

/**
 * Root Picocli command and subcommands for `steam`.
 */
@Command(
        name = "steam",
        mixinStandardHelpOptions = true,
        version = "steam 0.1.0",
        description = "Multi-LLM CLI Orchestrator — Coordinator 规划/审查，Worker 在隔离 Worktree 编码，429 自动故障转移。",
        subcommands = {
                SteamCommand.AgentsSubcommand.class,
                SteamCommand.RunSubcommand.class,
                SteamCommand.AskSubcommand.class,
                SteamCommand.PlanSubcommand.class,
                SteamCommand.ReviewSubcommand.class,
                SteamCommand.RaceSubcommand.class,
                SteamCommand.TeamSubcommand.class,
                SteamCommand.RulesSubcommand.class,
                SteamCommand.TellSubcommand.class,
                SteamCommand.InboxSubcommand.class,
                SteamCommand.AckSubcommand.class,
                SteamCommand.CooldownsSubcommand.class,
                QueueCommand.class,
                PatrolCommand.class,
                SteamCommand.ReplSubcommand.class,
                SteamCommand.CompletionSubcommand.class,
                CommandLine.HelpCommand.class
        }
)
public final class SteamCommand implements Callable<Integer> {
    static final ObjectMapper JSON = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);

    public static class RoleOptions {
        @Spec(Spec.Target.MIXEE)
        CommandSpec mixeeSpec;

        @Option(names = {"--coordinator-model"},
                description = "按 Agent 指定 Coordinator 模型（可重复，格式 AGENT=MODEL）")
        List<String> coordinatorModels = new ArrayList<>();

        @Option(names = {"--coordinator-effort"},
                description = "按 Agent 指定 Coordinator 推理强度（可重复，格式 AGENT=LEVEL，如 claude=high）")
        List<String> coordinatorEfforts = new ArrayList<>();

        @Option(names = {"--worker-model"},
                description = "按 Agent 指定 Worker 模型（可重复，格式 AGENT=MODEL）")
        List<String> workerModels = new ArrayList<>();

        @Option(names = {"--worker-effort"},
                description = "按 Agent 指定 Worker 推理强度（可重复，格式 AGENT=LEVEL，如 codex=high）")
        List<String> workerEfforts = new ArrayList<>();

        @Option(names = {"--coordinator-fallback-models"},
                description = "按 Agent 指定 Coordinator 备选模型链（可重复，格式 AGENT=M1,M2；限流/配额耗尽时依次尝试）")
        List<String> coordinatorFallbackModels = new ArrayList<>();

        @Option(names = {"--worker-fallback-models"},
                description = "按 Agent 指定 Worker 备选模型链（可重复，格式 AGENT=M1,M2；限流/配额耗尽时依次尝试）")
        List<String> workerFallbackModels = new ArrayList<>();

        private RoleOptions rootRoleOptions() {
            if (mixeeSpec == null || mixeeSpec.root() == null) {
                return null;
            }
            Object rootObj = mixeeSpec.root().userObject();
            if (rootObj instanceof SteamCommand root && root.common != null && root.common != this) {
                return root.common;
            }
            return null;
        }

        private boolean hasOwnAny() {
            return !coordinatorModels.isEmpty()
                    || !coordinatorEfforts.isEmpty()
                    || !workerModels.isEmpty()
                    || !workerEfforts.isEmpty()
                    || !coordinatorFallbackModels.isEmpty()
                    || !workerFallbackModels.isEmpty();
        }

        boolean hasAny() {
            RoleOptions root = rootRoleOptions();
            return hasOwnAny() || (root != null && root.hasOwnAny());
        }

        Map<String, ModelOptions> parseCoordinatorOptions(AgentRegistry registry) {
            RoleOptions root = rootRoleOptions();
            List<String> models = root == null ? coordinatorModels : combine(root.coordinatorModels, coordinatorModels);
            List<String> efforts = root == null ? coordinatorEfforts : combine(root.coordinatorEfforts, coordinatorEfforts);
            List<String> fallbacks = root == null ? coordinatorFallbackModels
                    : combine(root.coordinatorFallbackModels, coordinatorFallbackModels);
            return parseRoleOptions(
                    registry, models, efforts, fallbacks,
                    "--coordinator-model", "--coordinator-effort", "--coordinator-fallback-models");
        }

        Map<String, ModelOptions> parseWorkerOptions(AgentRegistry registry) {
            RoleOptions root = rootRoleOptions();
            List<String> models = root == null ? workerModels : combine(root.workerModels, workerModels);
            List<String> efforts = root == null ? workerEfforts : combine(root.workerEfforts, workerEfforts);
            List<String> fallbacks = root == null ? workerFallbackModels
                    : combine(root.workerFallbackModels, workerFallbackModels);
            return parseRoleOptions(
                    registry, models, efforts, fallbacks,
                    "--worker-model", "--worker-effort", "--worker-fallback-models");
        }

        private static List<String> combine(List<String> first, List<String> second) {
            if (first == null || first.isEmpty()) {
                return second;
            }
            if (second == null || second.isEmpty()) {
                return first;
            }
            List<String> merged = new ArrayList<>(first.size() + second.size());
            merged.addAll(first);
            merged.addAll(second);
            return merged;
        }

        private static Map<String, ModelOptions> parseRoleOptions(
                AgentRegistry registry,
                List<String> modelEntries,
                List<String> effortEntries,
                List<String> fallbackEntries,
                String modelFlag,
                String effortFlag,
                String fallbackFlag
        ) {
            Map<String, String> models = parseKeyValueList(registry, modelEntries, modelFlag);
            Map<String, String> efforts = parseKeyValueList(registry, effortEntries, effortFlag);
            Map<String, String> fallbacks = parseKeyValueList(registry, fallbackEntries, fallbackFlag);
            Set<String> allIds = new LinkedHashSet<>();
            allIds.addAll(models.keySet());
            allIds.addAll(efforts.keySet());
            allIds.addAll(fallbacks.keySet());
            Map<String, ModelOptions> result = new LinkedHashMap<>();
            for (String id : allIds) {
                result.put(id, new ModelOptions(models.get(id), efforts.get(id),
                        parseModelList(fallbacks.get(id), fallbackFlag)));
            }
            return Map.copyOf(result);
        }

        private static List<String> parseModelList(String value, String flagName) {
            if (value == null) {
                return List.of();
            }
            List<String> out = new ArrayList<>();
            for (String part : value.split(",", -1)) {
                if (part.isBlank()) {
                    throw new IllegalArgumentException(flagName + " must not contain blank model names: " + value);
                }
                out.add(part.trim());
            }
            return out;
        }

        private static Map<String, String> parseKeyValueList(
                AgentRegistry registry,
                List<String> entries,
                String flagName
        ) {
            if (entries.isEmpty()) {
                return Map.of();
            }
            Map<String, String> out = new LinkedHashMap<>();
            for (String raw : entries) {
                if (raw == null || raw.isBlank()) {
                    throw new IllegalArgumentException(flagName + " requires non-blank AGENT=VALUE");
                }
                if (containsIsoControl(raw)) {
                    throw new IllegalArgumentException(flagName + " must not contain control characters");
                }
                int eq = raw.indexOf('=');
                if (eq <= 0 || eq == raw.length() - 1) {
                    throw new IllegalArgumentException(flagName + " must use AGENT=VALUE format: " + raw);
                }
                String rawAgent = raw.substring(0, eq).trim();
                String value = raw.substring(eq + 1).trim();
                if (rawAgent.isEmpty() || value.isEmpty()) {
                    throw new IllegalArgumentException(
                            flagName + " must have non-blank AGENT and VALUE: " + raw);
                }
                if ("auto".equalsIgnoreCase(rawAgent)) {
                    throw new IllegalArgumentException(flagName + " does not accept 'auto' as agent ID");
                }
                String canonicalId = registry.findSpec(rawAgent)
                        .orElseThrow(() -> new IllegalArgumentException(
                                "Unknown agent for " + flagName + ": " + rawAgent))
                        .id();
                if (out.putIfAbsent(canonicalId, value) != null) {
                    throw new IllegalArgumentException(
                            "Duplicate " + flagName + " for agent: " + canonicalId);
                }
            }
            return out;
        }

        private static boolean containsIsoControl(String s) {
            for (int i = 0; i < s.length(); ) {
                int cp = s.codePointAt(i);
                if (Character.isISOControl(cp)) {
                    return true;
                }
                i += Character.charCount(cp);
            }
            return false;
        }
    }

    public static final class CommonOptions extends RoleOptions {
        static final int DEFAULT_MAX_DESIGN_ROUNDS = 3;
        static final String DESIGN_FLAGS = "--require-design, --skip-design and --max-design-rounds";
        static final String DESIGN_FLAGS_EXCLUSIVE_MESSAGE =
                "--require-design and --skip-design are mutually exclusive";
        @Option(names = {"-C", "--cwd"}, description = "目标工作目录（默认当前目录）")
        Path cwd = Path.of("").toAbsolutePath().normalize();

        @Option(names = {"-a", "--agents"}, split = ",", description = "限定参与协作的 CLI 列表（如 claude,kiro,codex）")
        List<String> agents = new ArrayList<>();

        @Option(names = {"-p", "--prefer"}, description = "优先使用的 CLI ID（遇限流/异常仍会自动切换备用 CLI）")
        String prefer;

        @Option(names = {"-c", "--coordinator"},
                description = "指定 Coordinator CLI（规划/探查/审查/裁判，如 claude、agy、kiro、codex 或 auto）")
        String coordinator;

        @Option(names = {"-w", "--workers"}, split = ",",
                description = "Worker CLI 池（逗号分隔，如 kiro,codex,cursor）。留空表示所有健康 CLI")
        List<String> workers = new ArrayList<>();

        @Option(names = {"--no-review"}, description = "跳过异构交叉 Code Review")
        boolean noReview;

        @Option(names = {"--no-worktree"}, description = "不在隔离 Git Worktree 中运行，直接在当前目录执行")
        boolean noWorktree;

        @Option(names = {"--direct"}, description = "单任务直跑模式（跳过前期任务拆解，直接进入隔离编码与审查）")
        boolean direct;

        @Option(names = {"-j", "--max-parallel"},
                description = "DAG 无冲突任务最大并发 Worker 数（默认 3，或团队配置中的 maxParallelWorkers）")
        Integer maxParallel;

        @Option(names = {"--max-rounds"}, defaultValue = "2", description = "交叉审查最大返工轮次（默认 ${DEFAULT-VALUE}）")
        int maxRounds = 2;

        @Option(names = {"--require-design"},
                description = "强制每个任务先走只读 DESIGN 并经 Coordinator 批准后再编码（覆盖计划中的 requiresDesign）")
        boolean requireDesign;

        @Option(names = {"--skip-design"},
                description = "跳过 DESIGN 阶段，即使计划将 requiresDesign 设为 true")
        boolean skipDesign;

        @Option(names = {"--max-design-rounds"}, defaultValue = "3",
                description = "设计审查最大返工轮次（默认 ${DEFAULT-VALUE}）")
        int maxDesignRounds = DEFAULT_MAX_DESIGN_ROUNDS;

        @Option(names = {"-t", "--timeout"}, defaultValue = "300", description = "单步 CLI 执行超时秒数（默认 ${DEFAULT-VALUE}s）")
        long timeoutSeconds = 300;

        @Option(names = "--stall-timeout", paramLabel = "<seconds>",
                description = "Worker silence timeout in seconds (disabled if omitted or nonpositive).")
        Long stallTimeoutSeconds;

        Duration stallTimeout() {
            return stallTimeoutSeconds == null ? null : Duration.ofSeconds(stallTimeoutSeconds);
        }

        @Option(names = {"-v", "--verbose"}, description = "实时打印子 CLI 流式输出明细")
        boolean verbose;

        @Option(names = {"-q", "--quiet"}, description = "静默编排过程日志，仅输出最终结果")
        boolean quiet;

        @Option(names = {"--json"}, description = "以结构化 JSON 格式输出最终结果")
        boolean json;

        Path resolvedWorkspace() {
            return (cwd == null ? Path.of("") : cwd).toAbsolutePath().normalize();
        }

        Set<String> normalizedAllowedAgents(AgentRegistry registry) {
            if (agents == null || agents.isEmpty()) {
                return Set.of();
            }
            Set<String> set = new LinkedHashSet<>();
            for (String raw : agents) {
                if (raw == null || raw.isBlank()) continue;
                String clean = registry.findSpec(raw)
                        .map(s -> s.id())
                        .orElse(raw.trim().toLowerCase(Locale.ROOT));
                set.add(clean);
            }
            return Set.copyOf(set);
        }

        EffectiveTeam loadTeam(AgentRegistry registry) {
            Map<String, ModelOptions> coordOverrides = parseCoordinatorOptions(registry);
            Map<String, ModelOptions> workerOverrides = parseWorkerOptions(registry);
            Set<String> cliSelections = new LinkedHashSet<>(normalizedAllowedAgents(registry));
            if (prefer != null && !prefer.isBlank()) {
                cliSelections.add(prefer);
            }
            EffectiveTeam effective = new TeamConfigStore().loadForRouting(
                    resolvedWorkspace(),
                    coordinator,
                    (workers == null || workers.isEmpty()) ? null : workers,
                    maxParallel,
                    coordOverrides,
                    workerOverrides,
                    registry,
                    cliSelections
            );
            return new EffectiveTeam(normalizeTeam(registry, effective.config()), effective.registry());
        }

        TeamConfig normalizedTeam(AgentRegistry registry) {
            return loadTeam(registry).config();
        }

        private static TeamConfig normalizeTeam(AgentRegistry registry, TeamConfig raw) {
            return new TeamConfig(
                    normalizeAgentId(registry, raw.coordinator()),
                    normalizeAgentIdList(registry, raw.backupCoordinators()),
                    normalizeAgentIdList(registry, raw.workers()),
                    raw.maxParallelWorkers(),
                    raw.coordinatorOptions(),
                    raw.workerOptions(),
                    raw.workerLimits()
            );
        }

        /** Effective design-gate settings after merging root-level and subcommand-level flags. */
        record DesignSettings(OrchestratorEngine.DesignGateMode mode, int maxDesignRounds) {}

        /**
         * Resolves the effective design-gate settings for this command, merging flags given on the
         * root command before a subcommand (e.g. {@code steam --require-design run ...}) with flags
         * given after it. {@code --require-design} / {@code --skip-design} are mutually exclusive
         * even when split across levels. An explicit subcommand {@code --max-design-rounds} wins,
         * then an explicit root value, then the default.
         *
         * @throws IllegalArgumentException when require and skip are both requested
         */
        DesignSettings resolvedDesignSettings() {
            CommonOptions root = rootCommonOptions();
            boolean require = requireDesign || (root != null && root.requireDesign);
            boolean skip = skipDesign || (root != null && root.skipDesign);
            if (require && skip) {
                throw new IllegalArgumentException(DESIGN_FLAGS_EXCLUSIVE_MESSAGE);
            }
            OrchestratorEngine.DesignGateMode mode = require
                    ? OrchestratorEngine.DesignGateMode.REQUIRE
                    : skip ? OrchestratorEngine.DesignGateMode.SKIP : OrchestratorEngine.DesignGateMode.AUTO;
            int rounds;
            if (maxDesignRoundsExplicit()) {
                rounds = maxDesignRounds;
            } else if (root != null && root.maxDesignRoundsExplicit()) {
                rounds = root.maxDesignRounds;
            } else {
                rounds = DEFAULT_MAX_DESIGN_ROUNDS;
            }
            return new DesignSettings(mode, Math.max(1, rounds));
        }

        /**
         * Resolves the design-gate override. Validates mutual exclusion of
         * {@code --require-design} / {@code --skip-design} before REPL or engine entry.
         */
        OrchestratorEngine.DesignGateMode resolvedDesignGateMode() {
            return resolvedDesignSettings().mode();
        }

        int resolvedMaxDesignRounds() {
            return resolvedDesignSettings().maxDesignRounds();
        }

        /**
         * Validates design-gate flags on an entrypoint that executes tasks (root goal, {@code run},
         * {@code repl}), including root flags given before the subcommand. Reports conflicts as a
         * Picocli usage error (exit code 2) instead of an uncaught exception.
         */
        DesignSettings validateDesignGateFlags() {
            try {
                return resolvedDesignSettings();
            } catch (IllegalArgumentException e) {
                throw usageError(e.getMessage());
            }
        }

        /**
         * Rejects design-gate flags on entrypoints that never run the DESIGN phase, including flags
         * given on the root command before such a subcommand. Call before loading the team or
         * invoking any agent.
         */
        void rejectDesignGateFlags(String entrypoint) {
            CommonOptions root = rootCommonOptions();
            if (designGateFlagsUsed() || (root != null && root.designGateFlagsUsed())) {
                throw usageError(DESIGN_FLAGS + " apply only to task execution (steam <goal>, steam run, "
                        + "steam repl); '" + entrypoint + "' does not run a DESIGN phase");
            }
        }

        private boolean designGateFlagsUsed() {
            return requireDesign || skipDesign || maxDesignRoundsExplicit();
        }

        /**
         * True when {@code --max-design-rounds} was given on this command level (including an
         * explicit value equal to the default) or set programmatically to a non-default value.
         */
        private boolean maxDesignRoundsExplicit() {
            if (maxDesignRounds != DEFAULT_MAX_DESIGN_ROUNDS) {
                return true;
            }
            if (mixeeSpec == null || mixeeSpec.commandLine() == null) {
                return false;
            }
            CommandLine.ParseResult parsed = mixeeSpec.commandLine().getParseResult();
            return parsed != null && parsed.hasMatchedOption("--max-design-rounds");
        }

        private CommonOptions rootCommonOptions() {
            RoleOptions root = ((RoleOptions) this).rootRoleOptions();
            return root instanceof CommonOptions common ? common : null;
        }

        private RuntimeException usageError(String message) {
            if (mixeeSpec != null && mixeeSpec.commandLine() != null) {
                return new CommandLine.ParameterException(mixeeSpec.commandLine(), message);
            }
            return new IllegalArgumentException(message);
        }

        OrchestratorEngine.OrchestrationOptions toEngineOptions(EffectiveTeam effective, int raceTop, boolean applyWinner) {
            DesignSettings design = resolvedDesignSettings();
            TeamConfig team = effective.config();
            return new OrchestratorEngine.OrchestrationOptions(
                    normalizedAllowedAgents(effective.registry()),
                    prefer,
                    !noReview,
                    !noWorktree,
                    direct,
                    Math.max(1, team.maxParallelWorkers()),
                    Math.max(1, maxRounds),
                    Math.max(2, raceTop),
                    applyWinner,
                    Duration.ofSeconds(Math.max(5L, timeoutSeconds)),
                    team.coordinator(),
                    new LinkedHashSet<>(team.workers()),
                    team.backupCoordinators(),
                    team.coordinatorOptions(),
                    team.workerOptions(),
                    design.mode(),
                    design.maxDesignRounds(),
                    stallTimeout(),
                    team.workerLimits()
            );
        }

        static String normalizeAgentId(AgentRegistry registry, String raw) {
            if (raw == null || raw.isBlank() || "auto".equalsIgnoreCase(raw.trim())) {
                return null;
            }
            return registry.findSpec(raw).map(AgentSpec::id).orElse(raw.trim().toLowerCase(Locale.ROOT));
        }

        static List<String> normalizeAgentIdList(AgentRegistry registry, List<String> raw) {
            if (raw == null || raw.isEmpty()) {
                return List.of();
            }
            List<String> out = new ArrayList<>();
            for (String id : raw) {
                String normalized = normalizeAgentId(registry, id);
                if (normalized != null && !out.contains(normalized)) {
                    out.add(normalized);
                }
            }
            return List.copyOf(out);
        }
    }

    @Mixin
    CommonOptions common = new CommonOptions();

    /**
     * Environment lookup for the worker ACK helper's {@code STEAM_INBOX_ACK_SECRET}; replaceable in
     * tests (never logged). Operator authority is never taken from the environment.
     */
    java.util.function.Function<String, String> environment = System::getenv;

    /** Source for {@code --operator-token-stdin} (tell, inbox --withdraw, run); replaceable in tests. */
    java.util.function.Supplier<java.io.InputStream> stdin = () -> System.in;

    @Parameters(arity = "0..*", description = "直接输入自然语言任务（留空则进入交互式 REPL 会话）")
    List<String> promptWords;

    @Override
    public Integer call() throws Exception {
        // Validate design-flag mutual exclusion before loading the team, entering REPL or a one-shot run.
        CommonOptions.DesignSettings design = common.validateDesignGateFlags();
        OrchestratorEngine.DesignGateMode designGateMode = design.mode();
        int maxDesignRounds = design.maxDesignRounds();

        Path ws = common.resolvedWorkspace();
        CooldownStore cooldowns = new CooldownStore();
        EffectiveTeam team = common.loadTeam(new AgentRegistry(cooldowns, ws));
        ConsoleUi ui = ConsoleUi.defaults(common.quiet || common.json, common.verbose);
        OrchestratorEngine engine = new OrchestratorEngine(ws, team.registry(), cooldowns, ui);

        if (promptWords == null || promptWords.isEmpty()) {
            SteamRepl repl = new SteamRepl(
                    ws, team.registry(), cooldowns, engine, ui,
                    common.normalizedAllowedAgents(team.registry()),
                    common.prefer,
                    !common.noReview,
                    Duration.ofSeconds(Math.max(5L, common.timeoutSeconds)),
                    common.stallTimeout(),
                    team.config(),
                    designGateMode,
                    maxDesignRounds
            );
            return repl.runLoop();
        }

        String goal = String.join(" ", promptWords).trim();
        OrchestratorEngine.RunOutcome outcome = engine.run(
                goal, List.of(), common.toEngineOptions(team, 2, true));
        if (common.json) {
            System.out.println(JSON.writeValueAsString(outcome));
        } else {
            System.out.println(outcome.finalAnswer());
        }
        return outcome.allSucceeded() ? 0 : 1;
    }

    @Command(name = "agents", aliases = {"doctor"}, mixinStandardHelpOptions = true,
            description = "发现并体检本机可用的 LLM CLI 工具、特长评分与熔断状态")
    public static final class AgentsSubcommand implements Callable<Integer> {
        @Option(names = {"-C", "--cwd"}, description = "目标工作目录")
        Path cwd = Path.of("").toAbsolutePath().normalize();

        @Option(names = {"--probe"}, description = "对每个已安装且未冷却的 CLI 并发发起真实连通性探针测试")
        boolean probe;

        @Option(names = {"--json"}, description = "输出 JSON 结构")
        boolean json;

        @Override
        public Integer call() throws Exception {
            Path ws = cwd.toAbsolutePath().normalize();
            CooldownStore cooldowns = new CooldownStore();
            AgentRegistry registry = new AgentRegistry(cooldowns, ws);
            List<AgentHealth> healthList = registry.inspectWithVersions();
            long now = Instant.now().getEpochSecond();

            Map<String, String> liveProbe = new LinkedHashMap<>();
            if (probe) {
                CliRunner runner = new CliRunner(registry);
                try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
                    List<Callable<Map.Entry<String, String>>> probes = new ArrayList<>();
                    for (AgentHealth h : healthList) {
                        if (!h.isHealthy(now)) continue;
                        probes.add(() -> {
                            ExecutionResult res = runner.execute(
                                    h.spec(),
                                    TaskPhase.EXPLORE,
                                    "Connectivity check. Do not use tools. Reply with the single word PONG.",
                                    ws,
                                    false,
                                    null,
                                    Duration.ofSeconds(45),
                                    null
                            );
                            if (res.isSuccess()) {
                                return Map.entry(h.spec().id(), "OK (" + res.durationMs() + "ms)");
                            }
                            if (res.failureKind().isCooldownEligible()) {
                                cooldowns.record(h.spec().id(), res.failureKind(),
                                        res.suggestedCooldownSec(), res.failureKind().name());
                            }
                            return Map.entry(h.spec().id(), "FAIL:" + res.failureKind());
                        });
                    }
                    for (Future<Map.Entry<String, String>> f : pool.invokeAll(probes)) {
                        Map.Entry<String, String> e = f.get();
                        liveProbe.put(e.getKey(), e.getValue());
                    }
                }
                // Refresh cooldown view after live probe
                healthList = registry.inspectWithVersions();
            }

            if (json) {
                List<Map<String, Object>> rows = new ArrayList<>();
                for (AgentHealth h : healthList) {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("id", h.spec().id());
                    m.put("displayName", h.spec().displayName());
                    m.put("vendor", h.spec().vendor());
                    m.put("installed", h.installed());
                    m.put("healthy", h.isHealthy(now));
                    m.put("path", h.resolvedPath());
                    m.put("version", h.version());
                    if (h.configurationError() != null) {
                        m.put("configurationError", h.configurationError());
                    }
                    m.put("strengths", h.spec().strengths());
                    m.put("specialties", h.spec().specialties());
                    m.put("cooldown", h.cooldown());
                    m.put("isolation", IsolationPolicy.describe(h.spec()));
                    if (liveProbe.containsKey(h.spec().id())) {
                        m.put("probe", liveProbe.get(h.spec().id()));
                    }
                    rows.add(m);
                }
                System.out.println(JSON.writeValueAsString(rows));
                return 0;
            }

            System.out.printf("%-9s %-18s %-10s %-24s %-26s %s%n",
                    "ID", "TOOL", "STATUS", "STRENGTH(P/D/C/R/E)", "VERSION", "BINARY");
            System.out.println("-".repeat(112));
            for (AgentHealth h : healthList) {
                String status;
                if (h.configurationError() != null) {
                    status = "CONFIG ERR";
                } else if (!h.installed()) {
                    status = "MISSING";
                } else if (h.cooldown() != null && h.cooldown().isActive(now)) {
                    status = "COOL(" + (h.cooldown().remainingSeconds(now) / 60 + 1) + "m)";
                } else {
                    status = "READY";
                }
                if (liveProbe.containsKey(h.spec().id())) {
                    status = liveProbe.get(h.spec().id());
                }
                String scores = String.format("%d/%d/%d/%d/%d",
                        h.spec().strengthFor(TaskPhase.PLAN),
                        h.spec().strengthFor(TaskPhase.DESIGN),
                        h.spec().strengthFor(TaskPhase.CODE),
                        h.spec().strengthFor(TaskPhase.REVIEW),
                        h.spec().strengthFor(TaskPhase.EXPLORE));
                String ver = h.version() == null || h.version().isBlank() ? "-" : h.version();
                if (ver.length() > 24) ver = ver.substring(0, 21) + "...";
                System.out.printf("%-9s %-18s %-10s %-20s %-26s %s%n",
                        h.spec().id(),
                        h.spec().displayName(),
                        status,
                        scores,
                        ver,
                        h.resolvedPath() == null ? "-" : h.resolvedPath());
                if (h.configurationError() != null) {
                    System.out.println("          " + h.configurationError());
                }
                System.out.println("          isolation: " + IsolationPolicy.summary(h.spec()));
            }
            return 0;
        }
    }

    @Command(name = "run", mixinStandardHelpOptions = true,
            description = "执行完整协同编排（规划 -> 隔离 Git Worktree 并发实现 -> 异构交叉审查 -> 自动合入）")
    public static final class RunSubcommand implements Callable<Integer> {
        @Mixin
        CommonOptions common = new CommonOptions();

        @Spec
        CommandSpec spec;

        @Option(names = "--operator-token-stdin",
                description = "Read this run's task-inbox operator token from the first line of stdin "
                        + "(32-1024 visible ASCII characters), so other terminals can sign `steam tell` and "
                        + "`steam inbox --withdraw` by piping the same token. Pipe it from a trusted secret "
                        + "store; never pass it in argv. Stdin is consumed and closed before any agent starts. "
                        + "Without this flag the run uses a fresh in-memory credential.")
        boolean operatorTokenStdin;

        @Parameters(arity = "1..*", description = "任务目标描述")
        List<String> words;

        @Override
        public Integer call() throws Exception {
            common.validateDesignGateFlags();
            // Read and close stdin before loading the team or starting any coordinator/worker process.
            TaskInboxStore.OperatorCredential operator = operatorTokenStdin ? readRunOperator() : null;
            Path ws = common.resolvedWorkspace();
            CooldownStore cooldowns = new CooldownStore();
            EffectiveTeam team = common.loadTeam(new AgentRegistry(cooldowns, ws));
            ConsoleUi ui = ConsoleUi.defaults(common.quiet || common.json, common.verbose);
            OrchestratorEngine engine = new OrchestratorEngine(ws, team.registry(), cooldowns, ui);
            String goal = String.join(" ", words).trim();
            OrchestratorEngine.RunOutcome out = engine.run(
                    goal, List.of(), common.toEngineOptions(team, 2, true), null, operator);
            if (common.json) {
                System.out.println(JSON.writeValueAsString(out));
            } else {
                System.out.println(out.finalAnswer());
            }
            return out.allSucceeded() ? 0 : 1;
        }

        /**
         * Reads one bounded token line from stdin and closes stdin. An invalid, short or oversized
         * token is a usage error raised before any orchestration; messages never contain the value.
         */
        TaskInboxStore.OperatorCredential readRunOperator() {
            java.io.InputStream in = spec != null && spec.root().userObject() instanceof SteamCommand root
                    ? root.stdin.get() : System.in;
            try {
                try {
                    return TaskInboxStore.OperatorCredential.of(readTokenLine(in));
                } finally {
                    if (in != null) {
                        in.close();
                    }
                }
            } catch (IllegalArgumentException e) {
                throw runUsageError(e.getMessage());
            } catch (IOException e) {
                throw runUsageError("Could not read the operator token from stdin.");
            }
        }

        private RuntimeException runUsageError(String message) {
            return spec != null && spec.commandLine() != null
                    ? new CommandLine.ParameterException(spec.commandLine(), message)
                    : new IllegalArgumentException(message);
        }
    }

    @Command(name = "ask", mixinStandardHelpOptions = true,
            description = "只读快速提问与代码库探查（支持 429 自动故障转移）")
    public static final class AskSubcommand implements Callable<Integer> {
        @Mixin
        CommonOptions common = new CommonOptions();

        @Parameters(arity = "1..*", description = "提问内容")
        List<String> words;

        @Override
        public Integer call() throws Exception {
            common.rejectDesignGateFlags("ask");
            Path ws = common.resolvedWorkspace();
            CooldownStore cooldowns = new CooldownStore();
            EffectiveTeam team = common.loadTeam(new AgentRegistry(cooldowns, ws));
            ConsoleUi ui = ConsoleUi.defaults(common.quiet || common.json, common.verbose);
            OrchestratorEngine engine = new OrchestratorEngine(ws, team.registry(), cooldowns, ui);
            ExecutionResult res = engine.ask(
                    String.join(" ", words).trim(),
                    List.of(),
                    common.toEngineOptions(team, 2, false)
            );
            if (common.json) {
                System.out.println(JSON.writeValueAsString(res));
            } else {
                System.out.println(res.stdout().trim());
            }
            return res.isSuccess() ? 0 : 1;
        }
    }

    @Command(name = "plan", mixinStandardHelpOptions = true,
            description = "使用擅长架构拆解的 CLI 生成结构化 DAG 子任务计划（不修改任何文件）")
    public static final class PlanSubcommand implements Callable<Integer> {
        @Mixin
        CommonOptions common = new CommonOptions();

        @Parameters(arity = "1..*", description = "待规划的目标")
        List<String> words;

        @Override
        public Integer call() throws Exception {
            common.rejectDesignGateFlags("plan");
            Path ws = common.resolvedWorkspace();
            CooldownStore cooldowns = new CooldownStore();
            EffectiveTeam team = common.loadTeam(new AgentRegistry(cooldowns, ws));
            ConsoleUi ui = ConsoleUi.defaults(common.quiet || common.json, common.verbose);
            OrchestratorEngine engine = new OrchestratorEngine(ws, team.registry(), cooldowns, ui);
            TaskPlan plan = engine.plan(
                    String.join(" ", words).trim(),
                    List.of(),
                    common.toEngineOptions(team, 2, false)
            );
            if (common.json) {
                System.out.println(JSON.writeValueAsString(plan));
            } else {
                System.out.println("模式: " + plan.mode() + " — " + plan.summary());
                if (plan.directResponse() != null && !plan.directResponse().isBlank()) {
                    System.out.println(plan.directResponse());
                }
                for (var t : plan.tasks()) {
                    System.out.printf("  - [%s] %s%n    目标文件: %s | 依赖: %s%n    验收标准: %s%n",
                            t.id(), t.title(), t.targetFiles(), t.dependsOn(), t.acceptance());
                }
            }
            return 0;
        }
    }

    @Command(name = "review", mixinStandardHelpOptions = true,
            description = "调用独立 CLI 对当前工作区或指定基准分支的代码变更执行严格审查")
    public static final class ReviewSubcommand implements Callable<Integer> {
        @Mixin
        CommonOptions common = new CommonOptions();

        @Option(names = {"--base"}, description = "对比的 Git 基准引用（如 main 或 HEAD~1，默认检查未提交变更或最近一次提交）")
        String baseRef;

        @Override
        public Integer call() throws Exception {
            common.rejectDesignGateFlags("review");
            Path ws = common.resolvedWorkspace();
            CooldownStore cooldowns = new CooldownStore();
            EffectiveTeam team = common.loadTeam(new AgentRegistry(cooldowns, ws));
            ConsoleUi ui = ConsoleUi.defaults(common.quiet || common.json, common.verbose);
            OrchestratorEngine engine = new OrchestratorEngine(ws, team.registry(), cooldowns, ui);
            ReviewVerdict verdict = engine.reviewCurrentChanges(
                    baseRef, common.toEngineOptions(team, 2, false));
            if (common.json) {
                System.out.println(JSON.writeValueAsString(verdict));
            } else {
                System.out.printf("[%s] 审查工具: %s%n结论: %s%n",
                        verdict.decision(), verdict.reviewerAgentId(), verdict.summary());
                for (String issue : verdict.issues()) {
                    System.out.println("  - " + issue);
                }
            }
            return verdict.isApproved() ? 0 : 1;
        }
    }

    @Command(name = "race", mixinStandardHelpOptions = true,
            description = "多 CLI 并行竞速（在各自隔离 Git Worktree 中同时解题，由独立裁判评分择优合入）")
    public static final class RaceSubcommand implements Callable<Integer> {
        @Mixin
        CommonOptions common = new CommonOptions();

        @Option(names = {"-n", "--top"}, defaultValue = "2", description = "并行参赛的 CLI 数量（默认 ${DEFAULT-VALUE}）")
        int top = 2;

        @Option(names = {"--no-apply"}, description = "仅评出胜者与对比理由，不自动合入当前分支")
        boolean noApply;

        @Parameters(arity = "1..*", description = "竞速任务目标")
        List<String> words;

        @Override
        public Integer call() throws Exception {
            common.rejectDesignGateFlags("race");
            Path ws = common.resolvedWorkspace();
            CooldownStore cooldowns = new CooldownStore();
            EffectiveTeam team = common.loadTeam(new AgentRegistry(cooldowns, ws));
            ConsoleUi ui = ConsoleUi.defaults(common.quiet || common.json, common.verbose);
            OrchestratorEngine engine = new OrchestratorEngine(ws, team.registry(), cooldowns, ui);
            RaceOutcome out = engine.race(
                    String.join(" ", words).trim(),
                    common.toEngineOptions(team, top, !noApply)
            );
            if (common.json) {
                System.out.println(JSON.writeValueAsString(out));
            } else {
                System.out.printf("🏆 胜出 CLI: %s (独立裁判: %s, 已合入工作区: %s)%n理由: %s%n",
                        out.winnerAgentId().isEmpty() ? "(无)" : out.winnerAgentId(),
                        out.judgeAgentId(),
                        out.appliedToWorkspace(),
                        out.rationale());
                for (var c : out.candidates()) {
                    System.out.printf("  - [%s] %s (%dms)%s%n",
                            c.agentId(),
                            c.succeeded() ? "SUCCESS" : "FAILED: " + c.failureReason(),
                            c.durationMs(),
                            out.scores().containsKey(c.agentId()) ? " score=" + out.scores().get(c.agentId()) : "");
                }
            }
            return out.winnerAgentId().isEmpty() ? 1 : 0;
        }
    }

    @Command(name = "rules", mixinStandardHelpOptions = true,
            description = "查看当前生效的全局 / 项目共享规则（~/.config/steam/rules.md 与 .steam/rules.md）")
    public static final class RulesSubcommand implements Callable<Integer> {
        @Option(names = {"-C", "--cwd"}, description = "目标工作目录（默认当前目录）")
        Path cwd = Path.of("").toAbsolutePath().normalize();

        @Option(names = {"--json"}, description = "以 JSON 输出规则来源与组装结果")
        boolean json;

        @Override
        public Integer call() throws Exception {
            Path ws = (cwd == null ? Path.of("") : cwd).toAbsolutePath().normalize();
            PromptRulesLoader loader = new PromptRulesLoader();
            PromptRulesLoader.LoadedRules loaded = loader.load(ws);
            if (json) {
                LinkedHashMap<String, Object> payload = new LinkedHashMap<>();
                List<Map<String, Object>> sources = new ArrayList<>();
                for (PromptRulesLoader.RuleSource source : loaded.sources()) {
                    LinkedHashMap<String, Object> row = new LinkedHashMap<>();
                    row.put("scope", source.scope());
                    row.put("path", source.path() == null ? null : source.path().toString());
                    row.put("charCount", source.charCount());
                    row.put("truncated", source.truncated());
                    sources.add(row);
                }
                payload.put("sources", sources);
                payload.put("combinedText", loaded.combinedText());
                payload.put("truncated", loaded.truncated());
                payload.put("globalPath", loader.globalFile().toAbsolutePath().normalize().toString());
                payload.put("projectPath", loader.projectFile(ws).toString());
                System.out.println(JSON.writeValueAsString(payload));
                return 0;
            }
            if (loaded.sources().isEmpty()) {
                System.out.println("No rules files configured.");
                System.out.println("Looked for:");
                System.out.println("  global:  "
                        + TerminalText.sanitize(loader.globalFile().toAbsolutePath().normalize().toString()));
                System.out.println("  project: "
                        + TerminalText.sanitize(loader.projectFile(ws).toString()));
                return 0;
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
                return 0;
            }
            System.out.println("Effective assembled rules:");
            System.out.println(TerminalText.sanitize(loaded.combinedText()));
            return 0;
        }
    }

    public static final class InboxOptions {
        @Option(names = {"-C", "--cwd"}, description = "Workspace directory")
        Path cwd;

        @Option(names = "--run", description = "Run ID (defaults to the latest run)")
        String runId;

        @Option(names = "--json", description = "Output JSON")
        boolean json;

        @Option(names = "--operator-token-stdin",
                description = "Read the operator token from the first line of stdin (required to sign: "
                        + "tell and --withdraw). Pipe it from a trusted secret store; never pass it in argv. "
                        + "STEAM_INBOX_OPERATOR_TOKEN is no longer accepted.")
        boolean operatorTokenStdin;

        TaskInboxStore store(CommandSpec spec) {
            SteamCommand root = (SteamCommand) spec.root().userObject();
            return new TaskInboxStore(cwd != null ? cwd : root.common.resolvedWorkspace());
        }

        boolean json(CommandSpec spec) {
            return json || ((SteamCommand) spec.root().userObject()).common.json;
        }

        /**
         * Operator proof for signing, only from stdin when {@code --operator-token-stdin} is given.
         * Returns {@code null} otherwise; the store then fails closed. The environment is never read
         * and the value is never echoed.
         */
        TaskInboxStore.OperatorCredential operator(CommandSpec spec) throws IOException {
            if (!operatorTokenStdin) {
                return null;
            }
            SteamCommand root = (SteamCommand) spec.root().userObject();
            return TaskInboxStore.OperatorCredential.of(readTokenLine(root.stdin.get()));
        }
    }

    /** Reads one bounded line (without echo or logging) for {@code --operator-token-stdin}. */
    static String readTokenLine(java.io.InputStream in) throws IOException {
        if (in == null) {
            throw new IllegalArgumentException("No stdin available for --operator-token-stdin.");
        }
        int limit = TaskInboxStore.OperatorCredential.MAX_LENGTH + 2;
        java.io.ByteArrayOutputStream line = new java.io.ByteArrayOutputStream();
        int b;
        while ((b = in.read()) != -1 && b != '\n') {
            if (line.size() >= limit) {
                throw new IllegalArgumentException("Operator token on stdin is too long.");
            }
            line.write(b);
        }
        return line.toString(java.nio.charset.StandardCharsets.US_ASCII);
    }

    /** Bounded, terminal-safe description of an I/O failure; never includes a stack trace. */
    static String boundedError(String prefix, Exception e) {
        String detail = e.getMessage() == null || e.getMessage().isBlank()
                ? e.getClass().getSimpleName() : e.getMessage();
        String text = TerminalText.sanitize(prefix + ": " + detail);
        return text.length() > 400 ? text.substring(0, 397) + "..." : text;
    }

    private static int inboxIoError(CommandSpec spec, String prefix, Exception e) {
        var err = spec.commandLine().getErr();
        err.println(boundedError(prefix, e));
        err.flush();
        return CommandLine.ExitCode.SOFTWARE;
    }

    @Command(name = "tell", mixinStandardHelpOptions = true, description = "Send a directive to a task inbox")
    public static final class TellSubcommand implements Callable<Integer> {
        @Mixin InboxOptions options;
        @Spec CommandSpec spec;
        @Parameters(index = "0", paramLabel = "<taskId>")
        String taskId;
        @Parameters(index = "1..*", arity = "1..*", paramLabel = "<message>")
        List<String> message;

        @Override
        public Integer call() {
            var store = options.store(spec);
            String runId;
            Path path;
            TaskInboxStore.InboxMessage sent;
            try {
                runId = store.resolveRunId(options.runId);
                path = store.inboxPath(runId, taskId);
                sent = store.append(runId, taskId, String.join(" ", message), options.operator(spec));
            } catch (IllegalArgumentException e) {
                return inboxInputError(spec, e);
            } catch (IOException | RuntimeException e) {
                return inboxIoError(spec, "Could not deliver the directive (if it was recorded in the ledger, `steam inbox "
                        + taskId + "` re-creates the task inbox mirror)", e);
            }
            var out = spec.commandLine().getOut();
            try {
                out.println(options.json(spec) ? JSON.writeValueAsString(Map.of(
                        "runId", runId, "taskId", taskId, "sequence", sent.sequence(),
                        "timestampUtc", sent.timestampUtc().toString(), "inboxPath", path.toString()))
                        : TaskInboxText.sent(sent.sequence(), path));
            } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
                return inboxIoError(spec, "Directive #" + sent.sequence() + " was sent but could not be printed", e);
            }
            out.flush();
            return 0;
        }
    }

    @Command(name = "inbox", mixinStandardHelpOptions = true,
            description = "Show task directives, ACKs and pending counts, or withdraw a pending directive")
    public static final class InboxSubcommand implements Callable<Integer> {
        @Mixin InboxOptions options;
        @Spec CommandSpec spec;
        @Parameters(index = "0", arity = "0..1", paramLabel = "<taskId>")
        String taskId;

        @Option(names = "--withdraw", arity = "2", paramLabel = "<taskId> <seq>",
                description = "Withdraw a pending, unacknowledged directive (signed; requires operator proof)")
        List<String> withdraw;

        @Override
        public Integer call() {
            var store = options.store(spec);
            try {
                if (withdraw != null && !withdraw.isEmpty()) {
                    return withdraw(store);
                }
                return show(store);
            } catch (IllegalArgumentException e) {
                return inboxInputError(spec, e);
            } catch (IOException | RuntimeException e) {
                return inboxIoError(spec, "Could not read the task inbox", e);
            }
        }

        private int withdraw(TaskInboxStore store) throws IOException {
            if (taskId != null) {
                throw new IllegalArgumentException("Use either `steam inbox [taskId]` or `steam inbox --withdraw <taskId> <seq>`.");
            }
            String target = withdraw.get(0);
            int sequence;
            try {
                sequence = Integer.parseInt(withdraw.get(1).strip());
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("Directive sequence must be a positive number.");
            }
            String runId = store.resolveRunId(options.runId);
            store.inboxPath(runId, target);
            TaskInboxStore.WithdrawResult result;
            try {
                result = store.withdraw(runId, target, sequence, options.operator(spec));
            } catch (IOException e) {
                return inboxIoError(spec, "Could not withdraw the directive (if it was recorded in the ledger, `steam inbox "
                        + target + "` re-creates the task inbox mirror)", e);
            }
            var out = spec.commandLine().getOut();
            if (options.json(spec)) {
                out.println(JSON.writeValueAsString(Map.of("runId", runId, "taskId", target,
                        "sequence", result.sequence(), "withdrawn", true,
                        "alreadyWithdrawn", result.alreadyWithdrawn(),
                        "timestampUtc", result.timestampUtc().toString())));
            } else {
                out.println(TaskInboxText.withdrawn(target, result.sequence(), result.alreadyWithdrawn()));
            }
            out.flush();
            return 0;
        }

        private int show(TaskInboxStore store) throws IOException {
            String runId = store.resolveRunId(options.runId);
            List<TaskInboxStore.InboxStatus> statuses =
                    taskId == null ? store.statuses(runId) : List.of(store.status(runId, taskId));
            for (var status : statuses) {
                try {
                    store.rematerializeMirror(runId, status.taskId());
                } catch (IOException | IllegalArgumentException e) {
                    var err = spec.commandLine().getErr();
                    err.println(boundedError("Could not refresh the inbox mirror for " + status.taskId(), e));
                    err.flush();
                }
            }
            var out = spec.commandLine().getOut();
            if (options.json(spec)) {
                var tasks = statuses.stream().map(status -> Map.of(
                        "taskId", status.taskId(),
                        "inboxPath", TerminalText.sanitize(status.inboxPath().toString()),
                        "ackPath", TerminalText.sanitize(status.ackPath().toString()),
                        "messages", status.messages().stream().map(message -> Map.of(
                                "sequence", message.sequence(), "timestampUtc", message.timestampUtc().toString(),
                                "instruction", TerminalText.sanitize(message.instruction()),
                                "withdrawn", status.isWithdrawn(message.sequence()))).toList(),
                        "acks", status.acks().values().stream()
                                .sorted(Comparator.comparingInt(TaskInboxStore.InboxAck::sequence))
                                .map(ack -> Map.of("sequence", ack.sequence(),
                                        "timestampText", TerminalText.sanitize(ack.timestampText()),
                                        "summary", TerminalText.sanitize(ack.summary()))).toList(),
                        "pendingCount", status.pending().size(),
                        "withdrawnCount", status.withdrawn().size(),
                        "closed", status.closed())).toList();
                out.println(JSON.writeValueAsString(Map.of("runId", runId, "tasks", tasks,
                        "pendingCount", statuses.stream().mapToInt(s -> s.pending().size()).sum())));
            } else {
                out.print(TaskInboxText.format(runId, statuses));
            }
            out.flush();
            return 0;
        }
    }

    /**
     * Hidden worker helper: signs and appends an ACK for the owning task's directive. The ACK
     * capability is read only from the worker environment; no operator token, run key or ledger is
     * used, and the capability is never accepted from argv or echoed.
     */
    @Command(name = "ack", hidden = true, mixinStandardHelpOptions = true,
            description = "Worker helper: record a signed ACK for a directive in this task's inbox")
    public static final class AckSubcommand implements Callable<Integer> {
        private static final int MAX_PATH_CHARS = 4096;
        private static final int MAX_SUMMARY_ARG_CHARS = 8192;

        @Spec CommandSpec spec;

        @Option(names = "--inbox", required = true, paramLabel = "<inboxPath>",
                description = "Task inbox path shown in the worker prompt")
        String inbox;

        @Parameters(index = "0", paramLabel = "<seq>")
        String sequence;

        @Parameters(index = "1..*", arity = "0..*", paramLabel = "<summary>")
        List<String> summary = new ArrayList<>();

        @Override
        public Integer call() {
            SteamCommand root = (SteamCommand) spec.root().userObject();
            try {
                if (inbox == null || inbox.isBlank() || inbox.length() > MAX_PATH_CHARS) {
                    throw new IllegalArgumentException("--inbox must be a task inbox path of at most "
                            + MAX_PATH_CHARS + " characters.");
                }
                int seq;
                try {
                    seq = Integer.parseInt(sequence.strip());
                } catch (NumberFormatException e) {
                    throw new IllegalArgumentException("Directive sequence must be a positive number.");
                }
                String text = String.join(" ", summary);
                if (text.length() > MAX_SUMMARY_ARG_CHARS) text = text.substring(0, MAX_SUMMARY_ARG_CHARS);
                Path path;
                try {
                    path = Path.of(inbox);
                } catch (java.nio.file.InvalidPathException e) {
                    throw new IllegalArgumentException("--inbox is not a valid path.");
                }
                var ack = TaskInboxStore.writeWorkerAck(path, seq, text,
                        root.environment.apply(io.speedle.steam.util.ChildEnvironment.INBOX_ACK_SECRET));
                var out = spec.commandLine().getOut();
                out.println(TerminalText.sanitize("ACKed directive #" + ack.sequence() + " for " + ack.taskId()));
                out.flush();
                return 0;
            } catch (IllegalArgumentException e) {
                return inboxInputError(spec, e);
            } catch (IOException | RuntimeException e) {
                return inboxIoError(spec, "Could not record the ACK", e);
            }
        }
    }

    private static int inboxInputError(CommandSpec spec, IllegalArgumentException e) {
        var err = spec.commandLine().getErr();
        err.println(TerminalText.sanitize(e.getMessage()));
        err.flush();
        return CommandLine.ExitCode.USAGE;
    }

    @Command(name = "cooldowns", mixinStandardHelpOptions = true,
            description = "查看或重置因 429 限流 / 配额耗尽处于熔断冷却中的 CLI")
    public static final class CooldownsSubcommand implements Callable<Integer> {
        @Option(names = {"--clear"}, description = "清空所有 CLI 的熔断冷却记录")
        boolean clearAll;

        @Option(names = {"--clear-agent"}, description = "解除指定 CLI 的熔断冷却（如 agy）")
        String clearAgent;

        @Option(names = {"--json"}, description = "输出 JSON 结构")
        boolean json;

        @Override
        public Integer call() throws Exception {
            CooldownStore store = new CooldownStore();
            if (clearAll) {
                store.clearAll();
                if (!json) System.out.println("已清空所有熔断冷却记录。");
            } else if (clearAgent != null && !clearAgent.isBlank()) {
                String requested = clearAgent.trim();
                String resolved = new AgentRegistry(store, null).findSpec(requested)
                        .map(AgentSpec::id)
                        .orElse(requested.toLowerCase(Locale.ROOT));
                store.clear(resolved);
                if (!json) System.out.println("已解除 [" + clearAgent + "] 的熔断冷却。");
            }

            long now = Instant.now().getEpochSecond();
            List<CooldownEntry> active = store.listActive(now);
            if (json) {
                System.out.println(JSON.writeValueAsString(active));
                return 0;
            }
            if (active.isEmpty()) {
                System.out.println("当前没有处于熔断冷却中的 CLI。");
            } else {
                for (CooldownEntry e : active) {
                    System.out.printf("- %-8s %-18s 剩余 %4ds  原因: %s%n",
                            e.model() == null ? e.agentId() : e.agentId() + "/" + e.model(),
                            e.kind(), e.remainingSeconds(now), e.reason());
                }
            }
            return 0;
        }
    }

    @Command(name = "repl", aliases = {"chat"}, mixinStandardHelpOptions = true,
            description = "进入多轮交互式协同编排终端")
    public static final class ReplSubcommand implements Callable<Integer> {
        @Mixin
        CommonOptions common = new CommonOptions();

        @Override
        public Integer call() {
            // Validate mutual exclusion (including root flags before `repl`) before loading the team
            // or entering interactive REPL.
            CommonOptions.DesignSettings design = common.validateDesignGateFlags();
            OrchestratorEngine.DesignGateMode designGateMode = design.mode();
            int maxDesignRounds = design.maxDesignRounds();
            Path ws = common.resolvedWorkspace();
            CooldownStore cooldowns = new CooldownStore();
            EffectiveTeam team = common.loadTeam(new AgentRegistry(cooldowns, ws));
            ConsoleUi ui = ConsoleUi.defaults(common.quiet, common.verbose);
            OrchestratorEngine engine = new OrchestratorEngine(ws, team.registry(), cooldowns, ui);
            SteamRepl repl = new SteamRepl(
                    ws, team.registry(), cooldowns, engine, ui,
                    common.normalizedAllowedAgents(team.registry()),
                    common.prefer,
                    !common.noReview,
                    Duration.ofSeconds(Math.max(5L, common.timeoutSeconds)),
                    common.stallTimeout(),
                    team.config(),
                    designGateMode,
                    maxDesignRounds
            );
            return repl.runLoop();
        }
    }

    @Command(name = "team", mixinStandardHelpOptions = true,
            description = "查看或配置 Coordinator-Worker 团队：Coordinator 负责规划/审查，Workers 在隔离 Git Worktree 中编码")
    public static final class TeamSubcommand implements Callable<Integer> {
        @Option(names = {"-C", "--cwd"}, description = "目标工作目录（默认当前目录）")
        Path cwd = Path.of("").toAbsolutePath().normalize();

        @Option(names = {"-c", "--coordinator"}, description = "临时覆盖 Coordinator（本次显示，不落盘）")
        String coordinator;

        @Option(names = {"-w", "--workers"}, split = ",", description = "临时覆盖 Worker 池（本次显示，不落盘）")
        List<String> workers = new ArrayList<>();

        @Option(names = {"--set-coordinator"}, description = "保存 Coordinator CLI id（claude、agy、kiro、codex、cursor 或 auto）")
        String setCoordinator;

        @Option(names = {"--set-workers"}, split = ",",
                description = "保存 Worker CLI 列表（逗号分隔）。传 auto 表示所有健康 CLI")
        List<String> setWorkers = new ArrayList<>();

        @Option(names = {"--set-backups"}, split = ",",
                description = "保存备用 Coordinator 故障转移链（逗号分隔，按顺序接管 429/配额耗尽）")
        List<String> setBackups = new ArrayList<>();

        @Option(names = {"--max-parallel"}, description = "保存最大并行 Worker 数")
        Integer setMaxParallel;

        @Option(names = {"--worker-limit"},
                description = "按 Agent 保存 Worker 并发上限（可重复，格式 AGENT=N，N >= 1；仍受 maxParallelWorkers 约束）")
        List<String> workerLimitEntries = new ArrayList<>();

        @Option(names = {"--global"}, description = "读写用户级配置（$XDG_CONFIG_HOME/steam/team.json 或 ~/.config/steam/team.json）")
        boolean global;

        @Option(names = {"--reset"}, description = "清除已保存的团队配置并恢复为 auto")
        boolean reset;

        @Option(names = {"--json"}, description = "以 JSON 输出当前团队")
        boolean json;

        @Mixin
        RoleOptions roleOptions = new RoleOptions();

        @Override
        public Integer call() throws Exception {
            Path ws = (cwd == null ? Path.of("") : cwd).toAbsolutePath().normalize();
            TeamConfigStore store = new TeamConfigStore();
            CooldownStore cooldowns = new CooldownStore();
            AgentRegistry registry = new AgentRegistry(cooldowns, ws);
            boolean hasRoleUpdates = roleOptions.hasAny();
            boolean hasUpdates = setCoordinator != null
                    || !setWorkers.isEmpty()
                    || !setBackups.isEmpty()
                    || setMaxParallel != null
                    || !workerLimitEntries.isEmpty()
                    || hasRoleUpdates;

            if (reset && hasUpdates) {
                throw new IllegalArgumentException("--reset cannot be combined with update options");
            }
            if (reset) {
                if (global) {
                    store.clearGlobal();
                } else {
                    store.clearProject(ws);
                }
                if (!json) {
                    System.out.println(global
                            ? "已重置用户级团队配置，Coordinator / Workers 恢复为 auto。"
                            : "已重置项目团队配置（.steam/team.json），Coordinator / Workers 恢复为 auto。");
                }
            } else if (hasUpdates) {
                Map<String, ModelOptions> coordUpdates = roleOptions.parseCoordinatorOptions(registry);
                Map<String, ModelOptions> workerUpdates = roleOptions.parseWorkerOptions(registry);
                Map<String, Integer> limitUpdates = parseWorkerLimits(registry, workerLimitEntries);
                TeamConfig existing = global
                        ? store.loadGlobal().orElse(TeamConfig.autoDefaults())
                        : store.loadProjectEditBase(ws);
                List<String> nextWorkers = existing.workers();
                if (!setWorkers.isEmpty()) {
                    boolean autoWorkers = setWorkers.stream()
                            .filter(id -> id != null && !id.isBlank())
                            .anyMatch(id -> "auto".equalsIgnoreCase(id.trim()));
                    nextWorkers = autoWorkers ? List.of() : setWorkers;
                }
                List<String> nextBackups = !setBackups.isEmpty()
                        ? (setBackups.stream().anyMatch(id -> id != null && "auto".equalsIgnoreCase(id.trim()))
                        ? List.of() : setBackups)
                        : existing.backupCoordinators();
                Map<String, ModelOptions> nextCoordOptions = TeamConfigStore.mergeOptions(
                        registry, existing.coordinatorOptions(), coordUpdates);
                Map<String, ModelOptions> nextWorkerOptions = TeamConfigStore.mergeOptions(
                        registry, existing.workerOptions(), workerUpdates);
                TeamConfig updated = new TeamConfig(
                        setCoordinator != null ? setCoordinator : existing.coordinator(),
                        nextBackups,
                        nextWorkers,
                        setMaxParallel != null ? setMaxParallel : existing.maxParallelWorkers(),
                        nextCoordOptions,
                        nextWorkerOptions,
                        TeamConfigStore.mergeLimits(
                                TeamConfigStore.canonicalizeLimits(registry, existing.workerLimits(), "workerLimits"),
                                limitUpdates)
                );
                if (global) {
                    store.saveGlobal(updated);
                } else {
                    store.saveProject(ws, updated);
                }
                if (!json) {
                    System.out.println(global
                            ? "已保存用户级团队配置: " + store.globalFile()
                            : "已保存项目团队配置: " + store.projectFile(ws));
                    System.out.println("Coordinator: " + (updated.isAutoCoordinator() ? "auto" : updated.coordinator()));
                    System.out.println("Failover: " + (updated.backupCoordinators().isEmpty()
                            ? "(auto)" : String.join(" -> ", updated.backupCoordinators())));
                    System.out.println("Workers: " + (updated.workers().isEmpty()
                            ? "all healthy CLIs" : String.join(", ", updated.workers())));
                    System.out.println("maxParallelWorkers: " + updated.maxParallelWorkers());
                    if (!updated.workerLimits().isEmpty()) {
                        System.out.println("workerLimits: " + formatLimits(updated.workerLimits()));
                    }
                }
            }

            boolean cliOverride = (coordinator != null && !coordinator.isBlank())
                    || (workers != null && !workers.isEmpty());
            EffectiveTeam effective = store.loadForRouting(
                    ws,
                    coordinator,
                    (workers == null || workers.isEmpty()) ? null : workers,
                    null,
                    Map.of(),
                    Map.of(),
                    registry,
                    Set.of()
            );
            TeamConfig team = CommonOptions.normalizeTeam(registry, effective.config());
            Map<String, Object> payload = teamPayload(effective.registry(), store, ws, team, cliOverride);
            if (json) {
                System.out.println(JSON.writeValueAsString(payload));
            } else if (!reset && !hasUpdates) {
                printTeam(payload);
            } else {
                System.out.println();
                printTeam(payload);
            }
            return 0;
        }

        private Map<String, Object> teamPayload(
                AgentRegistry registry,
                TeamConfigStore store,
                Path ws,
                TeamConfig team,
                boolean cliOverride
        ) {
            long now = Instant.now().getEpochSecond();
            List<AgentHealth> health = registry.inspectFast().stream()
                    .filter(h -> !registry.requiresExplicitSelection(h.spec().id()))
                    .toList();
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("source", store.describeSource(ws, cliOverride));
            payload.put("coordinator", team.isAutoCoordinator() ? "auto" : team.coordinator());
            payload.put("backupCoordinators", team.backupCoordinators());
            payload.put("failoverChain", failoverChain(team));
            payload.put("activeCoordinator", activeCoordinator(team, health, now));
            payload.put("maxParallelWorkers", team.maxParallelWorkers());
            payload.put("coordinatorOptions", team.coordinatorOptions());
            payload.put("workerOptions", team.workerOptions());
            payload.put("workerLimits", team.workerLimits());
            payload.put("demotedWorkers", demotionRows(new WorkerFailureStore()));
            payload.put("coordinators", coordinatorRows(team, health, now));
            payload.put("workers", workerRows(registry, team, health, now));
            return payload;
        }

        private static Map<String, Integer> parseWorkerLimits(AgentRegistry registry, List<String> entries) {
            if (entries == null || entries.isEmpty()) {
                return Map.of();
            }
            Map<String, Integer> out = new LinkedHashMap<>();
            for (String raw : entries) {
                if (raw == null || raw.isBlank()) {
                    throw new IllegalArgumentException("--worker-limit requires non-blank AGENT=N");
                }
                int eq = raw.indexOf('=');
                if (eq <= 0 || eq == raw.length() - 1) {
                    throw new IllegalArgumentException("--worker-limit must use AGENT=N format: " + raw);
                }
                String rawAgent = raw.substring(0, eq).trim();
                String rawValue = raw.substring(eq + 1).trim();
                if ("auto".equalsIgnoreCase(rawAgent)) {
                    throw new IllegalArgumentException("--worker-limit does not accept 'auto' as agent ID");
                }
                String canonicalId = registry.findSpec(rawAgent)
                        .orElseThrow(() -> new IllegalArgumentException(
                                "Unknown agent for --worker-limit: " + rawAgent))
                        .id()
                        .toLowerCase(Locale.ROOT);
                int value;
                try {
                    value = Integer.parseInt(rawValue);
                } catch (NumberFormatException e) {
                    throw new IllegalArgumentException("--worker-limit value must be an integer >= 1: " + raw);
                }
                if (value < 1) {
                    throw new IllegalArgumentException("--worker-limit value must be an integer >= 1: " + raw);
                }
                if (out.putIfAbsent(canonicalId, value) != null) {
                    throw new IllegalArgumentException("Duplicate --worker-limit for agent: " + canonicalId);
                }
            }
            return out;
        }

        private static String formatLimits(Map<String, Integer> limits) {
            return limits.entrySet().stream()
                    .map(e -> e.getKey() + "=" + e.getValue())
                    .collect(java.util.stream.Collectors.joining(", "));
        }

        private static List<Map<String, Object>> demotionRows(WorkerFailureStore store) {
            long now = Instant.now().getEpochSecond();
            List<Map<String, Object>> rows = new ArrayList<>();
            for (WorkerFailureStore.Demotion d : store.listActive()) {
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("id", d.agentId());
                row.put("failures", d.failures());
                row.put("window", d.window());
                row.put("remainingSeconds", d.remainingSeconds(now));
                rows.add(row);
            }
            return rows;
        }

        private static List<String> failoverChain(TeamConfig team) {
            if (team.isAutoCoordinator()) {
                return List.of("auto");
            }
            List<String> chain = new ArrayList<>();
            chain.add(team.coordinator());
            chain.addAll(team.backupCoordinators());
            if (team.backupCoordinators().isEmpty()) {
                chain.add("(any healthy CLI)");
            }
            return chain;
        }

        private static String activeCoordinator(TeamConfig team, List<AgentHealth> health, long now) {
            if (!team.isAutoCoordinator()) {
                boolean healthy = health.stream().anyMatch(h -> h.spec().id().equals(team.coordinator()) && h.isHealthy(now));
                if (healthy) {
                    return team.coordinator();
                }
                for (String backup : team.backupCoordinators()) {
                    boolean backupHealthy = health.stream().anyMatch(h -> h.spec().id().equals(backup) && h.isHealthy(now));
                    if (backupHealthy) {
                        return backup;
                    }
                }
                if (!team.backupCoordinators().isEmpty()) {
                    return null;
                }
            }
            return health.stream()
                    .filter(h -> h.isHealthy(now))
                    .max(Comparator.comparingInt(h -> h.spec().strengthFor(TaskPhase.PLAN)))
                    .map(h -> h.spec().id())
                    .orElse(team.isAutoCoordinator() ? "auto" : null);
        }

        private static List<Map<String, Object>> coordinatorRows(TeamConfig team, List<AgentHealth> health, long now) {
            List<Map<String, Object>> rows = new ArrayList<>();
            Set<String> seen = new LinkedHashSet<>();
            if (team.isAutoCoordinator()) {
                for (AgentHealth h : health) {
                    rows.add(buildCoordinatorRow(h, "auto", team.coordinatorOptions().get(h.spec().id()), now));
                }
                return rows;
            }
            addCoordinatorById(rows, seen, health, team.coordinator(), "primary", team.coordinatorOptions(), now);
            if (team.backupCoordinators().isEmpty()) {
                for (AgentHealth h : health) {
                    addCoordinatorById(rows, seen, health, h.spec().id(), "fallback", team.coordinatorOptions(), now);
                }
            } else {
                for (String backup : team.backupCoordinators()) {
                    addCoordinatorById(rows, seen, health, backup, "backup", team.coordinatorOptions(), now);
                }
            }
            return rows;
        }

        private static void addCoordinatorById(
                List<Map<String, Object>> rows,
                Set<String> seen,
                List<AgentHealth> health,
                String id,
                String role,
                Map<String, ModelOptions> coordinatorOptions,
                long now
        ) {
            if (id == null || !seen.add(id)) {
                return;
            }
            Optional<AgentHealth> match = health.stream().filter(h -> h.spec().id().equals(id)).findFirst();
            match.ifPresent(h -> rows.add(buildCoordinatorRow(h, role, coordinatorOptions.get(id), now)));
        }

        private static Map<String, Object> buildCoordinatorRow(
                AgentHealth h,
                String role,
                ModelOptions opts,
                long now
        ) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", h.spec().id());
            row.put("role", role);
            row.put("displayName", h.spec().displayName());
            row.put("vendor", h.spec().vendor());
            row.put("installed", h.installed());
            row.put("healthy", h.isHealthy(now));
            row.put("planStrength", h.spec().strengthFor(TaskPhase.PLAN));
            row.put("reviewStrength", h.spec().strengthFor(TaskPhase.REVIEW));
            putModelEffortFields(row, h.spec(), opts);
            return row;
        }

        static List<Map<String, Object>> workerRows(
                AgentRegistry registry, TeamConfig team, List<AgentHealth> health, long now) {
            List<AgentHealth> selected = new ArrayList<>();
            if (team.workers().isEmpty()) {
                selected.addAll(health);
            } else {
                for (String id : team.workers()) {
                    Optional<AgentHealth> match = health.stream().filter(h -> h.spec().id().equals(id)).findFirst();
                    match.ifPresent(selected::add);
                }
            }
            List<Map<String, Object>> rows = new ArrayList<>();
            for (AgentHealth h : selected) {
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("id", h.spec().id());
                row.put("displayName", h.spec().displayName());
                row.put("vendor", h.spec().vendor());
                row.put("installed", h.installed());
                row.put("healthy", h.isHealthy(now));
                row.put("codeStrength", h.spec().strengthFor(TaskPhase.CODE));
                row.put("maxConcurrent", TeamConfigStore.workerLimitFor(
                        registry, team.workerLimits(), h.spec().id()));
                row.put("planStrength", h.spec().strengthFor(TaskPhase.PLAN));
                row.put("reviewStrength", h.spec().strengthFor(TaskPhase.REVIEW));
                putModelEffortFields(row, h.spec(), team.workerOptions().get(h.spec().id()));
                row.put("specialties", h.spec().specialties());
                rows.add(row);
            }
            return rows;
        }

        private static void putModelEffortFields(Map<String, Object> row, AgentSpec spec, ModelOptions opts) {
            String configuredModel = opts == null ? null : opts.model();
            String configuredEffort = opts == null ? null : opts.effort();
            boolean hasAgentDefaultModel = spec.defaultModel() != null && !spec.defaultModel().isBlank();
            String effectiveModel = configuredModel != null
                    ? configuredModel
                    : (hasAgentDefaultModel ? spec.defaultModel() : null);
            String modelSource = configuredModel != null
                    ? "configured"
                    : (hasAgentDefaultModel ? "agent-default" : "cli-default");
            row.put("configuredModel", configuredModel);
            row.put("effectiveModel", effectiveModel);
            row.put("modelSource", modelSource);
            row.put("fallbackModels", opts == null ? List.<String>of() : opts.fallbackModels());
            row.put("configuredEffort", configuredEffort);
            row.put("effectiveEffort", configuredEffort);
            row.put("effortSource", configuredEffort != null ? "configured" : "cli-default");
        }

        private static String formatModelDisplay(Map<?, ?> row) {
            Object effective = row.get("effectiveModel");
            Object source = row.get("modelSource");
            if ("configured".equals(source) && effective != null) {
                return String.valueOf(effective);
            }
            if ("agent-default".equals(source) && effective != null) {
                return effective + " (agent default)";
            }
            return "(CLI default)";
        }

        private static String formatEffortDisplay(Map<?, ?> row) {
            Object effective = row.get("effectiveEffort");
            if ("configured".equals(row.get("effortSource")) && effective != null) {
                return String.valueOf(effective);
            }
            return "(CLI default)";
        }

        @SuppressWarnings("unchecked")
        private static void printTeam(Map<String, Object> payload) {
            System.out.println("Team source: " + payload.get("source"));
            Object active = payload.get("activeCoordinator");
            System.out.println("Coordinator: " + payload.get("coordinator")
                    + "  (active: " + (active == null ? "(unavailable)" : active) + ")");
            Object chain = payload.get("failoverChain");
            System.out.println("Failover chain: " + (chain instanceof List<?> list
                    ? String.join(" -> ", list.stream().map(String::valueOf).toList())
                    : chain));
            System.out.println("maxParallelWorkers: " + payload.get("maxParallelWorkers"));
            if (payload.get("workerLimits") instanceof Map<?, ?> limits && !limits.isEmpty()) {
                System.out.println("workerLimits: " + limits.entrySet().stream()
                        .map(e -> e.getKey() + "=" + e.getValue())
                        .collect(java.util.stream.Collectors.joining(", ")));
            }
            System.out.println("Coordinators:");
            Object coordinators = payload.get("coordinators");
            if (!(coordinators instanceof List<?> coordRows) || coordRows.isEmpty()) {
                System.out.println("  (none)");
            } else {
                for (Object rowObj : coordRows) {
                    if (!(rowObj instanceof Map<?, ?> row)) {
                        continue;
                    }
                    String state = Boolean.TRUE.equals(row.get("healthy")) ? "READY"
                            : (Boolean.TRUE.equals(row.get("installed")) ? "COOLDOWN" : "MISSING");
                    System.out.printf("  %-12s %-8s %-10s PLAN=%-3s REVIEW=%-3s model=%-24s effort=%s%n",
                            row.get("id"),
                            row.get("role"),
                            state,
                            row.get("planStrength"),
                            row.get("reviewStrength"),
                            formatModelDisplay(row),
                            formatEffortDisplay(row));
                }
            }
            System.out.println("Workers:");
            Object workers = payload.get("workers");
            if (!(workers instanceof List<?> rows) || rows.isEmpty()) {
                System.out.println("  (none)");
                return;
            }
            for (Object rowObj : rows) {
                if (!(rowObj instanceof Map<?, ?> row)) {
                    continue;
                }
                String state = Boolean.TRUE.equals(row.get("healthy")) ? "READY"
                        : (Boolean.TRUE.equals(row.get("installed")) ? "COOLDOWN" : "MISSING");
                Object demoted = demotedFor(payload, row.get("id"));
                if (demoted != null) {
                    state = "DEMOTED";
                }
                System.out.printf("  %-12s %-18s %-10s CODE=%-3s PLAN=%-3s REVIEW=%-3s model=%-24s effort=%-14s %s%n",
                        row.get("id"),
                        row.get("displayName"),
                        state,
                        row.get("codeStrength"),
                        row.get("planStrength"),
                        row.get("reviewStrength"),
                        formatModelDisplay(row),
                        formatEffortDisplay(row),
                        row.get("specialties"));
                StringBuilder extra = new StringBuilder();
                if (row.get("maxConcurrent") != null) {
                    extra.append("max-concurrent=").append(row.get("maxConcurrent"));
                }
                if (row.get("fallbackModels") instanceof List<?> fb && !fb.isEmpty()) {
                    extra.append(extra.length() > 0 ? "  " : "").append("fallback-models=")
                            .append(String.join(",", fb.stream().map(String::valueOf).toList()));
                }
                if (demoted instanceof Map<?, ?> d) {
                    extra.append(extra.length() > 0 ? "  " : "").append("demoted: ")
                            .append(d.get("failures")).append(" failures in last ").append(d.get("window"))
                            .append(" runs, ").append(d.get("remainingSeconds")).append("s remaining");
                }
                if (extra.length() > 0) {
                    System.out.println("      " + extra);
                }
            }
        }

        private static Object demotedFor(Map<String, Object> payload, Object id) {
            if (payload.get("demotedWorkers") instanceof List<?> rows) {
                for (Object rowObj : rows) {
                    if (rowObj instanceof Map<?, ?> row && java.util.Objects.equals(row.get("id"), id)) {
                        return row;
                    }
                }
            }
            return null;
        }
    }

    @Command(
            name = "completion",
            aliases = {"generate-completion"},
            mixinStandardHelpOptions = true,
            helpCommand = true,
            hidden = true,
            description = {
                    "Generate bash/zsh completion script for steam.",
                    "Run: source <(steam completion)"
            }
    )
    public static final class CompletionSubcommand extends AutoComplete.GenerateCompletion {
        @Spec
        CommandSpec spec;

        @Override
        public void run() {
            String script = AutoComplete.bash(spec.root().name(), spec.root().commandLine());
            spec.commandLine().getOut().print(script);
            spec.commandLine().getOut().print('\n');
            spec.commandLine().getOut().flush();
        }
    }
}

package io.speedle.steam.orchestrator;

import io.speedle.steam.agent.AgentRegistry;
import io.speedle.steam.agent.CliRunner;
import io.speedle.steam.agent.CooldownStore;
import io.speedle.steam.git.WorktreeManager;
import io.speedle.steam.model.AgentHealth;
import io.speedle.steam.model.AgentSpec;
import io.speedle.steam.model.CoordinatorDecision;
import io.speedle.steam.model.CoordinatorDecision.CoordinatorPrReview;
import io.speedle.steam.model.CoordinatorDecision.PrReviewFinding;
import io.speedle.steam.model.ExecutionResult;
import io.speedle.steam.model.FindingDisposition;
import io.speedle.steam.model.FindingPriority;
import io.speedle.steam.model.ModelOptions;
import io.speedle.steam.model.PrFeedbackItem;
import io.speedle.steam.model.PullRequestFeedback;
import io.speedle.steam.model.PullRequestInfo;
import io.speedle.steam.model.RaceOutcome;
import io.speedle.steam.model.ReviewVerdict;
import io.speedle.steam.model.TaskNode;
import io.speedle.steam.model.TaskPhase;
import io.speedle.steam.model.TaskPlan;
import io.speedle.steam.pr.GhCliPrClient;
import io.speedle.steam.pr.GitHubPrClient;
import io.speedle.steam.pr.GitHubPrClient.ReviewEvent;
import io.speedle.steam.pr.PrProgressStore;
import io.speedle.steam.pr.PrReadinessEvaluator;
import io.speedle.steam.pr.PrReadinessEvaluator.ReadinessInput;
import io.speedle.steam.pr.PrReadinessEvaluator.ReadinessResult;
import io.speedle.steam.router.FailoverExecutor;
import io.speedle.steam.router.StrengthRouter;
import io.speedle.steam.util.ConsoleUi;
import io.speedle.steam.util.JsonExtractor;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.Collectors;

/**
 * Core multi-CLI orchestration engine combining:
 * <ul>
 *   <li>Strength-based CLI routing ({@link StrengthRouter})</li>
 *   <li>Automatic 429 / quota / error failover ({@link FailoverExecutor})</li>
 *   <li>Parallel DAG sharding in isolated Git worktrees ({@link WorktreeManager})</li>
 *   <li>Heterogeneous cross-vendor code review loops</li>
 *   <li>Multi-CLI parallel race / consensus with independent Judge evaluation</li>
 * </ul>
 */
public final class OrchestratorEngine {
    private static final Set<String> ACTION_CUES = Set.of(
            "修改", "改成", "换成", "替换", "修复", "实现", "新增", "添加", "创建", "新建",
            "删除", "移除", "重构", "优化", "更新", "调整", "编写", "生成",
            "fix", "implement", "add", "create", "update", "replace", "change", "remove", "refactor", "write", "build"
    );

    /** Default review/fix rounds for local merges and non-issue runs. */
    public static final int DEFAULT_MAX_REVIEW_ROUNDS = 2;
    /** Default review/fix rounds for issue-linked GitHub PR workflow. */
    public static final int DEFAULT_PR_MAX_REVIEW_ROUNDS = 10;
    private static final String COORDINATOR_MARKER = "<!-- steam-coordinator -->";
    private static final String COORDINATOR_REPAIR_MARKER = "COORDINATOR TAKEOVER REPAIR";

    private final Path workspace;
    private final AgentRegistry registry;
    private final CliRunner runner;
    private final StrengthRouter router;
    private final FailoverExecutor failover;
    private final WorktreeManager worktreeManager;
    private final ConsoleUi ui;
    private final GitHubPrClient prClient;
    private final PrReadinessEvaluator prReadiness;
    private final PrProgressStore progressStore;
    private final Object prMergeLock = new Object();

    public OrchestratorEngine(
            Path workspace,
            AgentRegistry registry,
            CooldownStore cooldownStore,
            ConsoleUi ui
    ) {
        this(workspace, registry, cooldownStore, ui, new GhCliPrClient());
    }

    public OrchestratorEngine(
            Path workspace,
            AgentRegistry registry,
            CooldownStore cooldownStore,
            ConsoleUi ui,
            GitHubPrClient prClient
    ) {
        this(workspace, registry, cooldownStore, ui, prClient, new PrReadinessEvaluator());
    }

    public OrchestratorEngine(
            Path workspace,
            AgentRegistry registry,
            CooldownStore cooldownStore,
            ConsoleUi ui,
            GitHubPrClient prClient,
            PrReadinessEvaluator prReadiness
    ) {
        this.workspace = workspace.toAbsolutePath().normalize();
        this.registry = registry;
        this.runner = new CliRunner(registry);
        this.router = new StrengthRouter(registry);
        this.failover = new FailoverExecutor(router, runner, cooldownStore, ui);
        this.worktreeManager = new WorktreeManager();
        this.ui = ui;
        this.prClient = Objects.requireNonNull(prClient, "prClient");
        this.prReadiness = Objects.requireNonNull(prReadiness, "prReadiness");
        this.progressStore = new PrProgressStore(this.workspace);
    }

    public record OrchestrationOptions(
            Set<String> allowedAgents,
            String preferredAgent,
            boolean enableCrossReview,
            boolean useWorktrees,
            boolean directSingleTask,
            int maxParallel,
            int maxReviewRounds,
            int raceCompetitors,
            boolean applyWinner,
            Duration stepTimeout,
            String coordinatorAgent,
            Set<String> workerAgents,
            List<String> backupCoordinators,
            Map<String, ModelOptions> coordinatorOptions,
            Map<String, ModelOptions> workerOptions,
            boolean allowLocalMerge,
            Integer issueNumber
    ) {
        public OrchestrationOptions {
            allowedAgents = copySet(allowedAgents);
            workerAgents = copySet(workerAgents);
            backupCoordinators = backupCoordinators == null ? List.of() : List.copyOf(backupCoordinators);
            coordinatorOptions = copyOptionsMap(coordinatorOptions);
            workerOptions = copyOptionsMap(workerOptions);
        }

        public OrchestrationOptions(
                Set<String> allowedAgents,
                String preferredAgent,
                boolean enableCrossReview,
                boolean useWorktrees,
                boolean directSingleTask,
                int maxParallel,
                int maxReviewRounds,
                int raceCompetitors,
                boolean applyWinner,
                Duration stepTimeout,
                String coordinatorAgent,
                Set<String> workerAgents,
                List<String> backupCoordinators,
                Map<String, ModelOptions> coordinatorOptions,
                Map<String, ModelOptions> workerOptions
        ) {
            this(allowedAgents, preferredAgent, enableCrossReview, useWorktrees, directSingleTask,
                    maxParallel, maxReviewRounds, raceCompetitors, applyWinner, stepTimeout,
                    coordinatorAgent, workerAgents, backupCoordinators, coordinatorOptions, workerOptions,
                    false, null);
        }

        public OrchestrationOptions(
                Set<String> allowedAgents,
                String preferredAgent,
                boolean enableCrossReview,
                boolean useWorktrees,
                boolean directSingleTask,
                int maxParallel,
                int maxReviewRounds,
                int raceCompetitors,
                boolean applyWinner,
                Duration stepTimeout,
                String coordinatorAgent,
                Set<String> workerAgents,
                List<String> backupCoordinators,
                Map<String, ModelOptions> coordinatorOptions,
                Map<String, ModelOptions> workerOptions,
                boolean allowLocalMerge
        ) {
            this(allowedAgents, preferredAgent, enableCrossReview, useWorktrees, directSingleTask,
                    maxParallel, maxReviewRounds, raceCompetitors, applyWinner, stepTimeout,
                    coordinatorAgent, workerAgents, backupCoordinators, coordinatorOptions, workerOptions,
                    allowLocalMerge, null);
        }

        /** Test/helper overload matching the unpublished prototype shape (empty model maps). */
        public OrchestrationOptions(
                Set<String> allowedAgents,
                String preferredAgent,
                boolean enableCrossReview,
                boolean useWorktrees,
                boolean directSingleTask,
                int maxParallel,
                int maxReviewRounds,
                int raceCompetitors,
                boolean applyWinner,
                Duration stepTimeout,
                String coordinatorAgent,
                Set<String> workerAgents,
                List<String> backupCoordinators,
                List<String> ignoredWorkerPriority,
                boolean allowLocalMerge
        ) {
            this(allowedAgents, preferredAgent, enableCrossReview, useWorktrees, directSingleTask,
                    maxParallel, maxReviewRounds, raceCompetitors, applyWinner, stepTimeout,
                    coordinatorAgent, workerAgents, backupCoordinators, Map.of(), Map.of(),
                    allowLocalMerge, null);
        }

        public OrchestrationOptions(
                Set<String> allowedAgents,
                String preferredAgent,
                boolean enableCrossReview,
                boolean useWorktrees,
                boolean directSingleTask,
                int maxParallel,
                int maxReviewRounds,
                int raceCompetitors,
                boolean applyWinner,
                Duration stepTimeout,
                String coordinatorAgent,
                Set<String> workerAgents,
                List<String> backupCoordinators
        ) {
            this(allowedAgents, preferredAgent, enableCrossReview, useWorktrees, directSingleTask,
                    maxParallel, maxReviewRounds, raceCompetitors, applyWinner, stepTimeout,
                    coordinatorAgent, workerAgents, backupCoordinators, Map.of(), Map.of());
        }

        /**
         * Backward-compatible constructor. Coordinator is auto and every healthy CLI may code.
         */
        public OrchestrationOptions(
                Set<String> allowedAgents,
                String preferredAgent,
                boolean enableCrossReview,
                boolean useWorktrees,
                boolean directSingleTask,
                int maxParallel,
                int maxReviewRounds,
                int raceCompetitors,
                boolean applyWinner,
                Duration stepTimeout
        ) {
            this(allowedAgents, preferredAgent, enableCrossReview, useWorktrees, directSingleTask,
                    maxParallel, maxReviewRounds, raceCompetitors, applyWinner, stepTimeout,
                    null, Set.of(), List.of());
        }

        public static OrchestrationOptions defaults() {
            return new OrchestrationOptions(
                    Set.of(), null, true, true, false,
                    3, DEFAULT_MAX_REVIEW_ROUNDS, 2, true, Duration.ofSeconds(300)
            );
        }

        /** Resolves local vs PR defaults when callers leave max rounds unspecified. */
        public static int resolveMaxReviewRounds(Integer configured, boolean allowLocalMerge, Integer issueNumber) {
            if (configured != null && configured > 0) {
                return configured;
            }
            if (!allowLocalMerge && issueNumber != null) {
                return DEFAULT_PR_MAX_REVIEW_ROUNDS;
            }
            return DEFAULT_MAX_REVIEW_ROUNDS;
        }

        private static Set<String> copySet(Set<String> values) {
            if (values == null || values.isEmpty()) {
                return Set.of();
            }
            return Collections.unmodifiableSet(new LinkedHashSet<>(values));
        }

        private static Map<String, ModelOptions> copyOptionsMap(Map<String, ModelOptions> values) {
            if (values == null || values.isEmpty()) {
                return Map.of();
            }
            return Map.copyOf(values);
        }
    }

    public record TaskExecutionRecord(
            String taskId,
            String title,
            String authorAgentId,
            String reviewerAgentId,
            boolean approved,
            boolean merged,
            int reviewRounds,
            List<String> failoverTrail,
            String summary,
            Integer prNumber,
            String prUrl,
            String headSha,
            String coordinatorAgentId,
            CoordinatorDecision coordinatorDecision
    ) {
        public TaskExecutionRecord(String taskId, String title, String authorAgentId, String reviewerAgentId,
                                   boolean approved, boolean merged, int reviewRounds, List<String> failoverTrail,
                                   String summary) {
            this(taskId, title, authorAgentId, reviewerAgentId, approved, merged, reviewRounds, failoverTrail, summary,
                    null, null, null, null, CoordinatorDecision.SKIPPED);
        }
    }

    public record RunOutcome(
            String mode,
            String plannerAgentId,
            String finalAnswer,
            List<TaskExecutionRecord> taskRecords,
            boolean allSucceeded
    ) {}

    public record PreparedPlan(
            String mode,
            String plannerAgentId,
            String directAnswer,
            TaskPlan taskPlan,
            boolean succeeded
    ) {
        public boolean requiresExecution() {
            return "EXECUTE".equals(mode) && taskPlan != null && !taskPlan.tasks().isEmpty();
        }
    }

    public ExecutionResult ask(String question, List<String> history, OrchestrationOptions opts) {
        String prompt = buildExplorePrompt(question, history);
        return failover.executeWithFailover(
                coordinatorCriteria(TaskPhase.EXPLORE, question, opts),
                prompt, workspace, false, opts.stepTimeout(), opts.coordinatorOptions());
    }

    public TaskPlan plan(String goal, List<String> history, OrchestrationOptions opts) {
        String files = worktreeManager.compactFileListing(workspace, 150);
        String prompt = buildPlanPrompt(goal, history, files, opts);
        ExecutionResult res = failover.executeWithFailover(
                coordinatorCriteria(TaskPhase.PLAN, goal, opts),
                prompt, workspace, false, opts.stepTimeout(), opts.coordinatorOptions());
        if (!res.isSuccess()) {
            throw new IllegalStateException("规划阶段所有可用 CLI 均执行失败: " + res.stderr());
        }
        return parseValidatedPlan(res.stdout(), goal);
    }

    public RunOutcome run(String goal, List<String> history, OrchestrationOptions opts) {
        return executePreparedPlan(preparePlan(goal, history, opts), opts);
    }

    public PreparedPlan preparePlan(String goal, List<String> history, OrchestrationOptions opts) {
        if (!opts.directSingleTask() && isLikelyPureQuestion(goal)) {
            ui.step("triage", "识别为只读探查/提问，直接路由至最擅长的探查 CLI");
            ExecutionResult ans = ask(goal, history, opts);
            return new PreparedPlan(
                    "EXPLORE",
                    ans.agentId(),
                    ans.stdout().trim(),
                    null,
                    ans.isSuccess()
            );
        }
        return prepareExecutionPlan(goal, history, opts);
    }

    public PreparedPlan prepareExecutionPlan(String goal, List<String> history, OrchestrationOptions opts) {
        TaskPlan taskPlan;
        String plannerId;
        if (opts.directSingleTask()) {
            plannerId = "direct";
            taskPlan = new TaskPlan(
                    TaskPlan.PlanMode.EXECUTE,
                    goal,
                    null,
                    List.of(new TaskNode("task-1", summarizeGoal(goal), goal,
                            "All requested changes are accurately implemented and verified.",
                            List.of(), List.of(), ""))
            );
        } else {
            String files = worktreeManager.compactFileListing(workspace, 150);
            String prompt = buildPlanPrompt(goal, history, files, opts);
            StrengthRouter.RoutingCriteria planCriteria = coordinatorCriteria(TaskPhase.PLAN, goal, opts);
            ExecutionResult planRes = failover.executeWithFailover(
                    planCriteria, prompt, workspace, false, opts.stepTimeout(), opts.coordinatorOptions());
            if (!planRes.isSuccess()) {
                return new PreparedPlan("PLAN_FAILED", planRes.agentId(),
                        planRes.stderr().trim(), null, false);
            }
            plannerId = planRes.agentId();
            taskPlan = parseValidatedPlan(planRes.stdout(), goal);
        }

        if (taskPlan.mode() == TaskPlan.PlanMode.ANSWER || taskPlan.tasks().isEmpty()) {
            String reply = (taskPlan.directResponse() != null && !taskPlan.directResponse().isBlank())
                    ? taskPlan.directResponse().trim()
                    : taskPlan.summary();
            return new PreparedPlan("ANSWER", plannerId, reply == null ? "" : reply, taskPlan, true);
        }
        return new PreparedPlan("EXECUTE", plannerId, null, taskPlan, true);
    }

    public RunOutcome executePreparedPlan(PreparedPlan prepared, OrchestrationOptions opts) {
        if (prepared == null) {
            throw new IllegalArgumentException("prepared plan is required");
        }
        if (!prepared.succeeded()) {
            return new RunOutcome(prepared.mode(), prepared.plannerAgentId(),
                    prepared.directAnswer() == null ? "" : prepared.directAnswer(), List.of(), false);
        }
        if (!"EXECUTE".equals(prepared.mode()) || prepared.taskPlan() == null || prepared.taskPlan().tasks().isEmpty()) {
            return new RunOutcome(prepared.mode(), prepared.plannerAgentId(),
                    prepared.directAnswer() == null ? "" : prepared.directAnswer(), List.of(), true);
        }

        TaskPlan taskPlan = prepared.taskPlan();
        String plannerId = prepared.plannerAgentId();
        ui.success(ConsoleUi.formatAgentPhase(plannerId, TaskPhase.PLAN),
                "已拆解 " + taskPlan.tasks().size() + " 个协作子任务");
        for (TaskNode t : taskPlan.tasks()) {
            ui.step("task:" + t.id(), t.title() + (t.dependsOn().isEmpty() ? "" : " (dependsOn=" + t.dependsOn() + ")"));
        }

        Optional<WorktreeManager.GitContext> gitOpt = opts.useWorktrees()
                ? worktreeManager.detectContext(workspace)
                : Optional.empty();
        WorktreeManager.RemoteInfo remote = prRemote(gitOpt.orElse(null), opts);
        String runId = UUID.randomUUID().toString().substring(0, 8);

        List<TaskExecutionRecord> records = executeDagWaves(taskPlan.tasks(), gitOpt.orElse(null), remote, runId, opts);
        boolean allOk = records.stream().allMatch(r -> r.approved() && r.merged());

        StringBuilder summary = new StringBuilder();
        if (taskPlan.summary() != null && !taskPlan.summary().isBlank()) {
            summary.append(taskPlan.summary().trim()).append("\n\n");
        }
        for (TaskExecutionRecord rec : records) {
            String reviewer = rec.reviewerAgentId() == null || rec.reviewerAgentId().isEmpty()
                    ? "" : ", reviewer=" + rec.reviewerAgentId();
            String pr = rec.prNumber() == null ? "" : ", PR #" + rec.prNumber()
                    + (rec.prUrl() == null ? "" : " " + rec.prUrl());
            String head = rec.headSha() == null || rec.headSha().isBlank() ? "" : ", head=" + rec.headSha();
            String coord = rec.coordinatorAgentId() == null || rec.coordinatorAgentId().isBlank()
                    ? "" : ", " + rec.coordinatorAgentId() + " " + rec.coordinatorDecision();
            summary.append(String.format("- [%s] %s (%s): coder=%s%s%s%s%s -> %s\n",
                    rec.approved() && rec.merged() ? "DONE" : "NEEDS_ATTENTION",
                    rec.taskId(),
                    rec.title(),
                    rec.authorAgentId(),
                    reviewer,
                    pr,
                    head,
                    coord,
                    rec.summary()));
        }
        return new RunOutcome("EXECUTE", plannerId, summary.toString().trim(), records, allOk);
    }

    private WorktreeManager.RemoteInfo prRemote(WorktreeManager.GitContext gitCtx, OrchestrationOptions opts) {
        if (gitCtx == null || opts.allowLocalMerge()) {
            return null;
        }
        boolean requirePr = opts.issueNumber() != null;
        String fallback = " Use --local-merge to explicitly opt in to local merges.";
        if (gitCtx.currentBranch().isBlank() || "HEAD".equals(gitCtx.currentBranch())) {
            if (!requirePr) {
                ui.warn("pr", "No named base branch; falling back to local merge." + fallback);
                return null;
            }
            throw new IllegalStateException("PR workflow requires a named base branch. Check out your target branch." + fallback);
        }
        Optional<WorktreeManager.RemoteInfo> detected = worktreeManager.detectRemote(gitCtx.repoRoot());
        if (detected.isEmpty()) {
            if (!requirePr) {
                ui.warn("pr", "No Git remote detected; falling back to local merge." + fallback);
                return null;
            }
            throw new IllegalStateException("PR workflow requires a Git remote. Add a GitHub remote with git remote add."
                    + fallback);
        }
        WorktreeManager.RemoteInfo remote = detected.get();
        GitHubPrClient.PrAvailability availability;
        try {
            availability = Objects.requireNonNull(prClient.checkAvailability(gitCtx.repoRoot()),
                    "GitHub CLI availability was not reported.");
        } catch (RuntimeException e) {
            if (!requirePr) {
                ui.warn("pr", "Could not check gh availability; falling back to local merge. " + e.getMessage());
                return null;
            }
            throw new IllegalStateException("PR workflow could not check gh availability. Verify gh --version and "
                    + "gh auth status." + fallback + " " + e.getMessage(), e);
        }
        if (!availability.ghInstalled()) {
            if (!requirePr) {
                ui.warn("pr", "GitHub CLI unavailable; falling back to local merge. " + availability.message());
                return null;
            }
            throw new IllegalStateException("PR workflow requires the GitHub CLI. Install gh and put it on PATH."
                    + fallback + " " + availability.message());
        }
        if (!availability.authenticated()) {
            if (!requirePr) {
                ui.warn("pr", "GitHub CLI is not authenticated; falling back to local merge. " + availability.message());
                return null;
            }
            throw new IllegalStateException("PR workflow requires authenticated gh. Run gh auth login."
                    + fallback + " " + availability.message());
        }
        return remote;
    }

    public ReviewVerdict reviewCurrentChanges(String baseRef, OrchestrationOptions opts) {
        Optional<WorktreeManager.GitContext> gitOpt = worktreeManager.detectContext(workspace);
        if (gitOpt.isEmpty()) {
            throw new IllegalStateException("当前目录不是有效 Git 仓库，无法提取代码变更进行 Review");
        }
        String diff = worktreeManager.workspaceDiff(gitOpt.get().repoRoot(), baseRef, 80_000);
        if (diff.isBlank()) {
            return new ReviewVerdict(ReviewVerdict.Decision.APPROVE, "当前工作区无待审查的差异变更。", List.of(), "none", "workspace");
        }
        String prompt = buildReviewPrompt("Current workspace changes", "Code is correct, safe, and free of regressions.", diff);
        String coord = explicitCoordinatorId(opts);
        StrengthRouter.RoutingCriteria criteria = coord == null
                ? new StrengthRouter.RoutingCriteria(
                        TaskPhase.REVIEW, prompt, opts.allowedAgents(), blankToNull(opts.preferredAgent()), null, null)
                : new StrengthRouter.RoutingCriteria(
                        TaskPhase.REVIEW, prompt, coordinatorAllowed(opts), coord, null, null, coordinatorChain(opts));
        ExecutionResult res = failover.executeWithFailover(criteria, prompt, workspace, false, opts.stepTimeout(), opts.coordinatorOptions());
        String reviewer = res.agentId() == null ? "" : res.agentId();
        if (!res.isSuccess()) {
            throw new IllegalStateException("审查进程失败 (" + res.failureKind() + ")，没有独立审查结论");
        }
        try {
            return ReviewVerdict.parseStrict(res.stdout()).withParticipants(reviewer, "workspace");
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException("审查输出无效，没有独立审查结论: " + e.getMessage(), e);
        }
    }

    public RaceOutcome race(String goal, OrchestrationOptions opts) {
        StrengthRouter.RoutingCriteria criteria = new StrengthRouter.RoutingCriteria(
                TaskPhase.CODE, goal, opts.allowedAgents(), null, null, null
        );
        List<StrengthRouter.ScoredAgent> ranked = router.rankCandidates(criteria);
        int count = Math.min(Math.max(2, opts.raceCompetitors()), ranked.size());
        if (ranked.isEmpty()) {
            throw new IllegalStateException("没有可用的健康 CLI 参与竞速");
        }
        List<AgentSpec> contestants = ranked.subList(0, Math.max(1, count)).stream()
                .map(StrengthRouter.ScoredAgent::spec)
                .toList();

        ui.step("race", "启动多 CLI 并行竞速，参赛工具: "
                + contestants.stream().map(AgentSpec::id).toList());

        Optional<WorktreeManager.GitContext> gitOpt = opts.useWorktrees()
                ? worktreeManager.detectContext(workspace)
                : Optional.empty();
        boolean codeMode = gitOpt.isPresent() && !isLikelyPureQuestion(goal);
        String runId = "race-" + UUID.randomUUID().toString().substring(0, 6);
        String baseSha = gitOpt.map(ctx -> worktreeManager.currentHeadSha(ctx.repoRoot())).orElse("");

        Map<String, WorktreeManager.WorktreeHandle> handles = Collections.synchronizedMap(new LinkedHashMap<>());
        List<RaceOutcome.CandidateResult> candidates = new ArrayList<>();
        String winnerId = "";
        String judgeId = "none";
        String rationale = "无候选方案成功完成";
        Map<String, Integer> scores = Map.of();
        boolean applied = false;

        try {
            try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
                List<Callable<RaceOutcome.CandidateResult>> jobs = new ArrayList<>();
                for (AgentSpec spec : contestants) {
                    jobs.add(() -> runSingleRaceContestant(spec, goal, gitOpt.orElse(null), runId, baseSha, codeMode, opts, handles));
                }
                for (Future<RaceOutcome.CandidateResult> f : pool.invokeAll(jobs)) {
                    candidates.add(f.get());
                }
            } catch (Exception e) {
                throw new IllegalStateException("竞速执行中断: " + e.getMessage(), e);
            }

            List<RaceOutcome.CandidateResult> succeeded = candidates.stream()
                    .filter(RaceOutcome.CandidateResult::succeeded)
                    .toList();

            if (succeeded.size() == 1) {
                winnerId = succeeded.getFirst().agentId();
                rationale = "唯一成功交付的候选方案";
                scores = Map.of(winnerId, 90);
            } else if (succeeded.size() > 1) {
                // Pick a judge preferring an agent not in the contestant list if available.
                // An explicit Coordinator judges when they did not also compete.
                String firstContestant = succeeded.getFirst().agentId();
                String firstVendor = succeeded.getFirst().vendor();
                String judgePrompt = buildJudgePrompt(goal, succeeded, codeMode);
                String coord = explicitCoordinatorId(opts);
                boolean coordCompeted = coord != null && succeeded.stream()
                        .anyMatch(c -> c.agentId().equalsIgnoreCase(coord));
                StrengthRouter.RoutingCriteria judgeCriteria = (coord != null && !coordCompeted)
                        ? new StrengthRouter.RoutingCriteria(
                                TaskPhase.JUDGE, goal, coordinatorAllowed(opts), coord,
                                firstContestant, firstVendor, coordinatorChain(opts))
                        : new StrengthRouter.RoutingCriteria(
                                TaskPhase.JUDGE, goal, Set.of(), null, firstContestant, firstVendor);
                ExecutionResult judgeRes = failover.executeWithFailover(
                        judgeCriteria, judgePrompt, workspace, false, opts.stepTimeout(), opts.coordinatorOptions());
                judgeId = judgeRes.agentId();
                Optional<RaceOutcome.JudgeDecision> decisionOpt = JsonExtractor.extractObject(
                        judgeRes.stdout(), RaceOutcome.JudgeDecision.class, Set.of("winner", "rationale"));
                if (decisionOpt.isPresent() && decisionOpt.get().winner() != null) {
                    String picked = decisionOpt.get().winner().trim().toLowerCase(Locale.ROOT);
                    boolean validWinner = succeeded.stream().anyMatch(c -> c.agentId().equalsIgnoreCase(picked));
                    winnerId = validWinner ? picked : succeeded.getFirst().agentId();
                    rationale = decisionOpt.get().rationale() == null ? "" : decisionOpt.get().rationale();
                    scores = decisionOpt.get().scores();
                } else {
                    winnerId = succeeded.getFirst().agentId();
                    rationale = "评审输出非结构化，默认选取最快高分完成方案";
                }
            }

            if (!winnerId.isEmpty()) {
                ui.success("race:winner", "胜出 CLI: [" + winnerId + "] (评审: " + judgeId + ") — " + rationale);
                if (codeMode && opts.applyWinner() && gitOpt.isPresent()) {
                    WorktreeManager.WorktreeHandle winHandle = handles.get(winnerId);
                    if (winHandle != null) {
                        WorktreeManager.RemoteInfo remote = prRemote(gitOpt.get(), opts);
                        if (remote == null) {
                            WorktreeManager.MergeResult mr = worktreeManager.mergeBranch(
                                    gitOpt.get().repoRoot(), winHandle.branchName(),
                                    "race winner [" + winnerId + "]: " + summarizeGoal(goal));
                            applied = mr.merged();
                            if (applied) {
                                ui.success("git:merge", "已将胜出方案 [" + winnerId + "] 合入当前分支");
                            } else {
                                ui.warn("git:merge", mr.message());
                            }
                        } else {
                            final String selectedWinner = winnerId;
                            AgentSpec winnerSpec = contestants.stream()
                                    .filter(s -> s.id().equalsIgnoreCase(selectedWinner)).findFirst().orElse(null);
                            if (winnerSpec != null) {
                                TaskExecutionRecord record = new PrTask(
                                        raceTask(winnerSpec, goal), gitOpt.get(), remote, winHandle, opts)
                                        .executeRaceWinner(winnerSpec);
                                applied = record.merged();
                                if (applied) {
                                    var sync = finishPrMerge(gitOpt.get(), remote, winHandle);
                                    handles.remove(selectedWinner);
                                    if (!sync.synced()) {
                                        ui.warn("git:sync", sync.message());
                                    }
                                    rationale = (rationale == null ? "" : rationale + " ")
                                            + (record.prUrl() == null ? "" : record.prUrl());
                                    ui.success("pr:merge", record.summary());
                                } else {
                                    ui.warn("pr:merge", record.summary());
                                }
                            }
                        }
                    }
                }
            }
        } finally {
            if (gitOpt.isPresent()) {
                for (Map.Entry<String, WorktreeManager.WorktreeHandle> entry : handles.entrySet()) {
                    boolean keepBranch = entry.getKey().equals(winnerId) && codeMode && opts.applyWinner() && !applied;
                    // PR failures keep the branch; successful PR merges already cleaned the winner handle.
                    worktreeManager.cleanupWorktree(gitOpt.get().repoRoot(), entry.getValue(), !keepBranch);
                }
            }
        }

        return new RaceOutcome(goal, winnerId, judgeId, rationale, scores, candidates, applied);
    }

    private RaceOutcome.CandidateResult runSingleRaceContestant(
            AgentSpec spec,
            String goal,
            WorktreeManager.GitContext gitCtx,
            String runId,
            String baseSha,
            boolean codeMode,
            OrchestrationOptions opts,
            Map<String, WorktreeManager.WorktreeHandle> handles
    ) {
        Path execDir = workspace;
        WorktreeManager.WorktreeHandle handle = null;
        try {
            if (codeMode && gitCtx != null) {
                handle = worktreeManager.createWorktree(gitCtx, runId, spec.id(), baseSha);
                handles.put(spec.id(), handle);
                execDir = handle.worktreePath();
            }
            String prompt = codeMode
                    ? (opts.applyWinner() && !opts.allowLocalMerge()
                    ? buildPrWorkerPrompt(new TaskNode("race-" + spec.id(), summarizeGoal(goal), goal,
                    "Deliver a clean, complete, verified solution.", List.of(), List.of(), ""))
                    : buildCodeTaskPrompt(new TaskNode("race-" + spec.id(), summarizeGoal(goal), goal,
                    "Deliver a clean, complete, verified solution.", List.of(), List.of(), ""), List.of()))
                    : buildExplorePrompt(goal, List.of());

            ModelOptions modelOptions = opts.workerOptions().getOrDefault(spec.id(), ModelOptions.EMPTY);
            ExecutionResult res;
            TaskPhase racePhase = codeMode ? TaskPhase.CODE : TaskPhase.EXPLORE;
            String raceBadge = ConsoleUi.formatAgentPhase(spec.id(), racePhase);
            // Started only after the worktree is ready, so setup time is not shown as running work.
            try (ConsoleUi.ProgressHandle progress = ui.startProgress(raceBadge,
                    codeMode ? "竞速编码中" : "竞速探查中")) {
                res = runner.executeConfigured(
                        spec,
                        racePhase,
                        prompt,
                        execDir,
                        codeMode,
                        modelOptions,
                        opts.stepTimeout(),
                        ui.liveLineListener(spec.id(), progress)
                );
            }

            if (!res.isSuccess()) {
                return new RaceOutcome.CandidateResult(
                        spec.id(), spec.vendor(), false, res.durationMs(),
                        "", "", handle != null ? handle.branchName() : "",
                        execDir.toString(), res.failureKind() + ": " + res.stderr().trim()
                );
            }

            String diff = "";
            if (codeMode && handle != null) {
                boolean hasChanges = worktreeManager.commitPendingAndCheckChanges(
                        handle.worktreePath(), baseSha, "steam race [" + spec.id() + "]: " + summarizeGoal(goal));
                if (!hasChanges) {
                    return new RaceOutcome.CandidateResult(
                            spec.id(), spec.vendor(), false, res.durationMs(),
                            res.stdout().trim(), "", handle.branchName(),
                            execDir.toString(), "no repository changes produced"
                    );
                }
                diff = worktreeManager.diffAgainstBase(handle.worktreePath(), baseSha, 40_000);
            }
            ui.success(raceBadge,
                    "完成耗时 " + (res.durationMs() / 1000.0) + "s");
            return new RaceOutcome.CandidateResult(
                    spec.id(), spec.vendor(), true, res.durationMs(),
                    res.stdout().trim(), diff,
                    handle != null ? handle.branchName() : "",
                    execDir.toString(), ""
            );
        } catch (Exception e) {
            return new RaceOutcome.CandidateResult(
                    spec.id(), spec.vendor(), false, 0L,
                    "", "", handle != null ? handle.branchName() : "",
                    execDir.toString(), e.getMessage()
            );
        }
    }

    private List<TaskExecutionRecord> executeDagWaves(
            List<TaskNode> tasks,
            WorktreeManager.GitContext gitCtx,
            WorktreeManager.RemoteInfo remote,
            String runId,
            OrchestrationOptions opts
    ) {
        Map<String, TaskNode> byId = new LinkedHashMap<>();
        for (TaskNode t : tasks) {
            byId.put(t.id(), t);
        }
        Set<String> completed = new HashSet<>();
        Set<String> failed = new HashSet<>();
        List<TaskExecutionRecord> allRecords = new ArrayList<>();
        boolean baseSynced = true;

        while (completed.size() + failed.size() < byId.size()) {
            List<TaskNode> ready = new ArrayList<>();
            for (TaskNode t : byId.values()) {
                if (completed.contains(t.id()) || failed.contains(t.id())) {
                    continue;
                }
                if (t.dependsOn().stream().anyMatch(failed::contains)) {
                    failed.add(t.id());
                    allRecords.add(new TaskExecutionRecord(
                            t.id(), t.title(), "skipped", "", false, false, 0, List.of(),
                            "前置依赖任务失败，已跳过"
                    ));
                    continue;
                }
                boolean depsDone = t.dependsOn().stream().allMatch(completed::contains);
                if (depsDone) {
                    ready.add(t);
                }
            }

            if (ready.isEmpty()) {
                for (TaskNode t : byId.values()) {
                    if (!completed.contains(t.id()) && !failed.contains(t.id())) {
                        ready.add(t);
                        break;
                    }
                }
            }
            if (ready.isEmpty()) {
                break;
            }

            int maxBatch = gitCtx != null ? Math.max(1, opts.maxParallel()) : 1;
            List<TaskNode> waveBatch = selectDisjointBatch(ready, maxBatch);
            String waveBaseSha = gitCtx != null ? worktreeManager.currentHeadSha(gitCtx.repoRoot()) : "";

            Set<String> codeAllowed = codeAllowedAgents(opts);
            List<StrengthRouter.ScoredAgent> healthyCoders = router.rankCandidates(
                    new StrengthRouter.RoutingCriteria(TaskPhase.CODE, "", codeAllowed, null, null, null)
            );

            record WaveItemOutcome(TaskNode node, TaskExecutionRecord record, WorktreeManager.WorktreeHandle handle) {}
            List<WaveItemOutcome> waveOutcomes = new ArrayList<>();
            List<WorktreeManager.WorktreeHandle> createdHandles = Collections.synchronizedList(new ArrayList<>());

            try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
                List<Callable<WaveItemOutcome>> callables = new ArrayList<>();
                for (int idx = 0; idx < waveBatch.size(); idx++) {
                    final TaskNode node = waveBatch.get(idx);
                    final String assignedPrefer = preferredCoder(node, opts, healthyCoders, idx);
                    callables.add(() -> {
                        WorktreeManager.WorktreeHandle handle = null;
                        if (gitCtx != null) {
                            handle = worktreeManager.createWorktree(gitCtx, runId, node.id(), waveBaseSha);
                            createdHandles.add(handle);
                        }
                        TaskExecutionRecord rec = remote == null
                                ? executeSingleTaskWithReview(node, gitCtx, handle, assignedPrefer, opts)
                                : new PrTask(node, gitCtx, remote, handle, opts).execute(assignedPrefer);
                        return new WaveItemOutcome(node, rec, handle);
                    });
                }
                for (Future<WaveItemOutcome> fut : pool.invokeAll(callables)) {
                    waveOutcomes.add(fut.get());
                }
            } catch (Exception e) {
                if (gitCtx != null && remote == null) {
                    for (WorktreeManager.WorktreeHandle handle : createdHandles) {
                        worktreeManager.cleanupWorktree(gitCtx.repoRoot(), handle, true);
                    }
                }
                throw new IllegalStateException("并发波次执行异常: " + e.getMessage(), e);
            }

            for (WaveItemOutcome item : waveOutcomes) {
                TaskExecutionRecord rec = item.record();
                WorktreeManager.WorktreeHandle handle = item.handle();
                boolean merged = rec.merged();
                String summary = rec.summary();

                if (remote != null) {
                    if (merged) {
                        WorktreeManager.SyncResult sync = finishPrMerge(gitCtx, remote, handle);
                        if (!sync.synced()) {
                            baseSynced = false;
                            summary += " Local base synchronization failed: " + sync.message();
                        }
                    }
                    // On PR failure keep the worktree/branch for inspection; do not local-merge.
                } else if (gitCtx != null && handle != null) {
                    boolean keepBranch = false;
                    if (rec.approved()) {
                        WorktreeManager.MergeResult mr = worktreeManager.mergeBranch(
                                gitCtx.repoRoot(), handle.branchName(), item.node().id() + " - " + item.node().title());
                        merged = mr.merged();
                        if (merged) {
                            ui.success("git:merge", "任务 [" + item.node().id() + "] 已合入分支 " + gitCtx.currentBranch());
                        } else {
                            keepBranch = true;
                            summary = summary + " (" + mr.message() + ")";
                            ui.warn("git:merge", mr.message());
                        }
                    } else {
                        keepBranch = true;
                    }
                    worktreeManager.cleanupWorktree(gitCtx.repoRoot(), handle, !keepBranch);
                }

                TaskExecutionRecord finalized = new TaskExecutionRecord(
                        rec.taskId(), rec.title(), rec.authorAgentId(), rec.reviewerAgentId(),
                        rec.approved(), merged, rec.reviewRounds(), rec.failoverTrail(), summary,
                        rec.prNumber(), rec.prUrl(), rec.headSha(), rec.coordinatorAgentId(), rec.coordinatorDecision()
                );
                allRecords.add(finalized);
                if (finalized.approved() && finalized.merged()) {
                    completed.add(item.node().id());
                } else {
                    failed.add(item.node().id());
                }
            }
            if (!baseSynced) {
                for (TaskNode node : byId.values()) {
                    if (!completed.contains(node.id()) && !failed.contains(node.id())) {
                        allRecords.add(new TaskExecutionRecord(node.id(), node.title(), "skipped", "",
                                false, false, 0, List.of(),
                                "Skipped because the local PR base could not be synchronized."));
                        failed.add(node.id());
                    }
                }
                break;
            }
        }
        return allRecords;
    }

    private WorktreeManager.SyncResult finishPrMerge(WorktreeManager.GitContext gitCtx,
                                                     WorktreeManager.RemoteInfo remote,
                                                     WorktreeManager.WorktreeHandle handle) {
        worktreeManager.cleanupWorktree(gitCtx.repoRoot(), handle, true);
        return worktreeManager.syncBranchFromRemote(gitCtx.repoRoot(), remote.name(), gitCtx.currentBranch());
    }

    private static TaskNode raceTask(AgentSpec winner, String goal) {
        return new TaskNode("race-" + winner.id(), summarizeGoal(goal), goal,
                "Deliver a clean, complete, verified solution.", List.of(), List.of(), "", winner.id());
    }

    private record CrossPrReview(ReviewVerdict.Decision decision, String summary,
                                 List<PrReviewFinding> findings, List<String> issues) {}

    private record WorkerDispositions(List<FindingDisposition> dispositions) {}

    private record FindingContext(PrFeedbackItem finding, FindingPriority effectivePriority,
                                  FindingDisposition disposition, String coordinatorRejection) {}

    private record DispositionRejection(FindingDisposition disposition, String reason) {}

    private final class PrTask {
        private final TaskNode node;
        private final WorktreeManager.GitContext git;
        private final WorktreeManager.RemoteInfo remote;
        private final WorktreeManager.WorktreeHandle handle;
        private final OrchestrationOptions opts;
        private final String hint;
        private final Path repo;
        private final Path worktree;
        private final List<String> trail = new ArrayList<>();
        private final Map<String, FindingPriority> triaged = new HashMap<>();
        private final Map<String, DispositionRejection> rejections = new LinkedHashMap<>();
        private PullRequestInfo pr;
        private String branchName;
        private String author = "";
        private String authorVendor;
        private String reviewer = "";
        private String crossReviewedHead;
        private String coordinator;
        private CoordinatorDecision decision = CoordinatorDecision.PENDING;
        private boolean approved;
        private boolean pending;
        private boolean escalated;
        private int completedReviewFixRounds;
        private String lastActionableFingerprint = "";
        private int reportedRound;

        private PrTask(TaskNode node, WorktreeManager.GitContext git, WorktreeManager.RemoteInfo remote,
                       WorktreeManager.WorktreeHandle handle, OrchestrationOptions opts) {
            this.node = node;
            this.git = git;
            this.remote = remote;
            this.handle = handle;
            this.opts = opts;
            this.hint = node.title() + " " + node.description() + " " + node.preferredSpecialty();
            this.repo = git.repoRoot();
            this.worktree = handle.worktreePath();
            this.branchName = handle.branchName();
        }

        private TaskExecutionRecord execute(String assignedPrefer) {
            try {
                if (resumeExistingPr()) {
                    return reviewAndMerge();
                }
                var criteria = new StrengthRouter.RoutingCriteria(TaskPhase.CODE, hint, codeAllowedAgents(opts),
                        assignedPrefer, null, null, codePreferenceChain(opts, assignedPrefer));
                ExecutionResult code = runAgent(criteria, buildPrWorkerPrompt(node));
                author = code.agentId();
                authorVendor = code.vendor();
                if (!code.isSuccess()) {
                    return record(false, "Initial Worker failed: " + code.formattedFailureDetail());
                }
                return publishAndReview();
            } catch (RuntimeException e) {
                return record(false, e.getMessage());
            }
        }

        private TaskExecutionRecord executeRaceWinner(AgentSpec winner) {
            author = winner.id();
            authorVendor = winner.vendor();
            try {
                if (resumeExistingPr()) {
                    return reviewAndMerge();
                }
                return publishAndReview();
            } catch (RuntimeException e) {
                return record(false, e.getMessage());
            }
        }

        private boolean resumeExistingPr() {
            Optional<PrProgressStore.Progress> prior = progressStore.findResumable(
                    opts.issueNumber(), node.id(), branchName);
            Optional<PullRequestInfo> openOnBranch = prClient.findOpenPullRequest(
                    repo, branchName, git.currentBranch());
            if (prior.isEmpty() && openOnBranch.isEmpty()) {
                return false;
            }
            PrProgressStore.Progress progress = prior.orElse(null);
            String resumeBranch = progress != null && blankToNull(progress.headBranch()) != null
                    ? progress.headBranch() : branchName;
            if (progress != null && progress.prNumber() != null) {
                Optional<PullRequestInfo> openOnStored = prClient.findOpenPullRequest(
                        repo, resumeBranch, git.currentBranch());
                if (openOnStored.isEmpty() && !resumeBranch.equals(branchName)) {
                    return false;
                }
                if (openOnStored.isPresent()) {
                    openOnBranch = openOnStored;
                }
            }
            if (openOnBranch.isEmpty() && (progress == null || progress.prNumber() == null)) {
                return false;
            }
            if (!resumeBranch.equals(branchName)) {
                var adopted = worktreeManager.adoptRemoteBranch(worktree, remote.name(), resumeBranch);
                if (!adopted.synced()) {
                    throw new IllegalStateException("Could not resume PR branch " + resumeBranch + ": "
                            + adopted.message());
                }
                branchName = resumeBranch;
                // Only rebind cleanup identity when this worktree uniquely owns the branch name.
                if (adopted.message().startsWith("adopted ")) {
                    handle.rebindBranch(resumeBranch);
                }
            } else if (progress != null && blankToNull(progress.headSha()) != null
                    && !progress.headSha().equals(worktreeManager.currentHeadSha(worktree))) {
                var sync = worktreeManager.syncBranchFromRemote(worktree, remote.name(), branchName);
                if (!sync.synced() && openOnBranch.isPresent()) {
                    var adopted = worktreeManager.adoptRemoteBranch(worktree, remote.name(), branchName);
                    if (!adopted.synced()) {
                        throw new IllegalStateException("Could not sync resumed PR branch " + branchName + ": "
                                + adopted.message());
                    }
                }
            }
            if (openOnBranch.isPresent()) {
                pr = openOnBranch.get();
            } else {
                pr = prClient.createOrReusePullRequest(repo, new GitHubPrClient.CreatePrRequest(
                        branchName, git.currentBranch(), "[" + node.id() + "] " + node.title(),
                        "Steam task: " + node.id() + "\n\nTitle: " + node.title()
                                + "\n\nAcceptance criteria:\n" + node.acceptance()));
            }
            if (progress != null) {
                completedReviewFixRounds = Math.max(0, progress.completedReviewFixRounds());
                lastActionableFingerprint = progress.lastActionableFingerprint() == null
                        ? "" : progress.lastActionableFingerprint();
                if (blankToNull(progress.authorAgentId()) != null) {
                    author = progress.authorAgentId();
                }
                if (PrProgressStore.STATUS_ESCALATED.equals(progress.status())) {
                    escalated = true;
                    decision = CoordinatorDecision.BLOCKED;
                }
            }
            reportedRound = completedReviewFixRounds;
            ui.step("pr:resume", "Resuming task " + node.id() + " from round " + completedReviewFixRounds
                    + " on PR #" + pr.number() + " (" + branchName + ") without regenerating initial work");
            persistProgress("Resumed", "Resumed existing PR #" + pr.number() + " at "
                    + worktreeManager.currentHeadSha(worktree) + " after "
                    + completedReviewFixRounds + " completed review/fix rounds.");
            return true;
        }

        private TaskExecutionRecord publishAndReview() {
            String pushedHead = commitAndPush();
            boolean reused = prClient.findOpenPullRequest(repo, branchName, git.currentBranch()).isPresent();
            pr = prClient.createOrReusePullRequest(repo, new GitHubPrClient.CreatePrRequest(
                    branchName, git.currentBranch(), "[" + node.id() + "] " + node.title(),
                    "Steam task: " + node.id() + "\n\nTitle: " + node.title() + "\n\nAuthor Worker: "
                            + author + "\n\nAcceptance criteria:\n" + node.acceptance()));
            ui.success("pr", (reused ? "Reused" : "Opened") + " PR #" + pr.number() + " " + pr.url() + " at " + pushedHead);
            // First publication is not an actionable review/fix round.
            persistProgress("PR published", "Worker " + author + " published " + branchName
                    + " as PR #" + pr.number() + ".");
            return reviewAndMerge();
        }

        private TaskExecutionRecord reviewAndMerge() {
            if (escalated) {
                return record(false, "PR previously escalated after coordinator repair could not resolve remaining findings.");
            }
            int maxRounds = Math.max(1, opts.maxReviewRounds());
            String reason = "PR review did not complete.";
            boolean coordinatorRepairAttempted = false;
            // Bound iterations so head-churn cannot spin forever; actionable rounds are counted separately.
            int safety = Math.max(8, maxRounds * 4);
            for (int reviewPass = 1; reviewPass <= safety; reviewPass++) {
                reportedRound = Math.max(completedReviewFixRounds, completedReviewFixRounds > 0 ? completedReviewFixRounds : 1);
                PullRequestFeedback snapshot = feedback();
                String head = snapshot.pr().headSha();
                if (!head.equals(crossReviewedHead)) {
                    CrossPrReview cross = crossReview(snapshot);
                    if (!head.equals(feedback().pr().headSha())) {
                        reason = "The PR head changed during cross-review.";
                        continue;
                    }
                    boolean crossApproved = cross.decision() == ReviewVerdict.Decision.APPROVE;
                    List<PrReviewFinding> findings = crossFindings(cross, snapshot);
                    prClient.submitReview(repo, pr.number(), head, crossApproved ? ReviewEvent.APPROVE
                            : ReviewEvent.REQUEST_CHANGES, reviewSummary(cross.summary()), findings);
                    snapshot = feedback();
                    requirePublishedFindings(snapshot, findings);
                    if (!head.equals(snapshot.pr().headSha())) {
                        reason = "The PR head changed after cross-review.";
                        continue;
                    }
                    if (!crossApproved) {
                        reason = "Cross-review requested changes. " + summary(cross.summary());
                        List<PrFeedbackItem> pendingFindings = pendingFindings(snapshot, null);
                        TaskExecutionRecord handled = handleActionableFindings(
                                snapshot, pendingFindings, reason, maxRounds, coordinatorRepairAttempted,
                                reviewPass);
                        if (handled != null) {
                            return handled;
                        }
                        if (PrProgressStore.STATUS_COORDINATOR_REPAIR.equals(
                                progressStore.load(opts.issueNumber(), pr.number(), branchName)
                                        .map(PrProgressStore.Progress::status).orElse(""))) {
                            coordinatorRepairAttempted = true;
                        }
                        continue;
                    }
                    crossReviewedHead = head;
                }

                CoordinatorPrReview review = coordinatorReview(snapshot);
                List<PrReviewFinding> findings = validateFindings(review.newFindings(), snapshot);
                PullRequestFeedback latest;
                ReadinessResult readiness;
                if (!findings.isEmpty()) {
                    latest = feedback();
                    readiness = evaluate(snapshot, latest, review);
                    if (readiness.needsReassessment() && !head.equals(latest.pr().headSha())) {
                        reason = String.join(" ", readiness.blockingReasons());
                        continue;
                    }
                    prClient.submitReview(repo, pr.number(), head, ReviewEvent.COMMENT,
                            COORDINATOR_MARKER + "\n" + reviewSummary(review.summary()), findings);
                }

                synchronized (prMergeLock) {
                    latest = feedback();
                    requirePublishedFindings(latest, findings);
                    readiness = evaluate(snapshot, latest, review);
                    // Publishing new findings changes the fingerprint, even on the reviewed head.
                    if (decision == CoordinatorDecision.BLOCKED && (!readiness.needsReassessment()
                            || (!findings.isEmpty() && head.equals(latest.pr().headSha())))) {
                        return record(false, "Coordinator blocked the PR. " + summary(review.summary()));
                    }
                    if (readiness.ready()) {
                        prClient.submitReview(repo, pr.number(), head, ReviewEvent.APPROVE,
                                COORDINATOR_MARKER + "\n" + GitHubPrClient.FINAL_APPROVAL_MARKER + "\n"
                                        + reviewSummary(review.summary()), List.of());
                        latest = feedback();
                        readiness = evaluate(snapshot, latest, review);
                        if (readiness.ready()) {
                            var merge = prClient.mergePullRequest(repo, pr.number(), head);
                            if (merge.headMismatch()) {
                                crossReviewedHead = null;
                                reason = "The PR head changed at merge. " + summary(merge.message());
                                continue;
                            }
                            approved = true;
                            String mergeDetail = merge.merged() ? "Coordinator merged the PR. " + summary(review.summary())
                                    : "GitHub did not merge the PR. " + summary(merge.message());
                            persistProgress(merge.merged() ? PrProgressStore.STATUS_MERGED : "Merge pending", mergeDetail);
                            return record(merge.merged(), mergeDetail);
                        }
                    }
                }
                reason = String.join(" ", readiness.blockingReasons());
                if (onlyExternalWaits(readiness, latest)) {
                    return pendingWait(reason);
                }
                List<PrFeedbackItem> pendingFindings = !findings.isEmpty() && head.equals(latest.pr().headSha())
                        ? pendingFindings(latest, null)
                        : pendingFindings(latest, readiness);
                if (readiness.needsReassessment() && findings.isEmpty()) {
                    // New feedback or head churn after the reviewed snapshot — reassess before repair.
                    if (!head.equals(latest.pr().headSha())) {
                        crossReviewedHead = null;
                    }
                    continue;
                }
                if (pendingFindings.isEmpty()) {
                    if (!head.equals(latest.pr().headSha())) {
                        crossReviewedHead = null;
                    }
                    continue;
                }
                TaskExecutionRecord handled = handleActionableFindings(
                        latest, pendingFindings, reason + " " + summary(review.summary()),
                        maxRounds, coordinatorRepairAttempted, reviewPass);
                if (handled != null) {
                    return handled;
                }
                if (PrProgressStore.STATUS_COORDINATOR_REPAIR.equals(
                        progressStore.load(opts.issueNumber(), pr.number(), branchName)
                                .map(PrProgressStore.Progress::status).orElse(""))) {
                    coordinatorRepairAttempted = true;
                }
            }
            return record(false, "PR review limit reached (" + maxRounds + "). " + reason);
        }

        private TaskExecutionRecord handleActionableFindings(
                PullRequestFeedback snapshot,
                List<PrFeedbackItem> pendingFindings,
                String reason,
                int maxRounds,
                boolean coordinatorRepairAttempted,
                int reviewPass
        ) {
            if (pendingFindings == null || pendingFindings.isEmpty()) {
                return null;
            }
            String fingerprint = actionableFingerprint(pendingFindings, snapshot);
            if (fingerprint.equals(lastActionableFingerprint)) {
                return pendingWait("Duplicate actionable findings remain unchanged; waiting instead of re-running repair. "
                        + reason);
            }
            // Workers use rounds 1..(maxRounds-1). On the PR default of 10, the final fresh round is a
            // real coordinator repair with write access instead of another worker revise.
            boolean escalationPath = maxRounds >= DEFAULT_PR_MAX_REVIEW_ROUNDS;
            boolean workerSlotsExhausted = completedReviewFixRounds >= Math.max(0, maxRounds - 1)
                    || reviewPass >= maxRounds;
            if (workerSlotsExhausted) {
                if (escalationPath && completedReviewFixRounds >= Math.max(0, maxRounds - 1)) {
                    if (coordinatorRepairAttempted) {
                        return escalate(reason);
                    }
                    if (!coordinatorRepair(snapshot, pendingFindings, reason)) {
                        return escalate(reason);
                    }
                    return null;
                }
                return record(false, "PR review limit reached (" + maxRounds + "). " + reason);
            }
            revise(snapshot, pendingFindings, reason);
            return null;
        }

        private boolean onlyExternalWaits(ReadinessResult readiness, PullRequestFeedback latest) {
            if (readiness == null || readiness.ready()) {
                return false;
            }
            if (!pendingFindings(latest, readiness).isEmpty()) {
                return false;
            }
            if (readiness.needsReassessment()) {
                // Feedback/head churn must re-enter review, not park as an external wait.
                return false;
            }
            boolean sawExternal = false;
            for (String blocker : readiness.blockingReasons()) {
                String text = blocker == null ? "" : blocker;
                boolean external = text.contains("CI checks")
                        || text.contains("official current-head")
                        || text.contains("ReviewBot or Codex review");
                if (!external) {
                    return false;
                }
                sawExternal = true;
            }
            return sawExternal;
        }

        private TaskExecutionRecord pendingWait(String reason) {
            pending = true;
            decision = CoordinatorDecision.PENDING;
            String detail = "Waiting for resumable external progress. " + summary(reason);
            persistProgress(PrProgressStore.STATUS_PENDING, detail);
            return record(false, detail);
        }

        private TaskExecutionRecord escalate(String reason) {
            escalated = true;
            pending = false;
            decision = CoordinatorDecision.BLOCKED;
            String detail = "Escalated after " + completedReviewFixRounds
                    + " actionable review/fix rounds; coordinator repair could not clear remaining findings. "
                    + summary(reason)
                    + " Durable escalation state is ready for the operational notification integration.";
            persistProgress(PrProgressStore.STATUS_ESCALATED, detail);
            return record(false, detail);
        }

        private boolean coordinatorRepair(
                PullRequestFeedback snapshot,
                List<PrFeedbackItem> pendingFindings,
                String reason
        ) {
            String head = snapshot.pr().headSha();
            if (!head.equals(worktreeManager.currentHeadSha(worktree))) {
                var sync = worktreeManager.syncBranchFromRemote(worktree, remote.name(), branchName);
                if (!sync.synced()) {
                    var adopted = worktreeManager.adoptRemoteBranch(worktree, remote.name(), branchName);
                    if (!adopted.synced()) {
                        return false;
                    }
                }
                if (!head.equals(worktreeManager.currentHeadSha(worktree))) {
                    return false;
                }
            }
            String prompt = """
                    You are the Steam Coordinator taking over this pull request after exhausted worker review/fix rounds.
                    Apply a concrete repair directly in the isolated worker branch. Do not open a new PR, merge, or post reviews.
                    Steam will commit, push, and re-run independent cross-review plus coordinator review after your edit.
                    """ + COORDINATOR_REPAIR_MARKER + """

                    Return a short summary of the repair. Prefer editing files over commentary alone.

                    """ + "\nPR: " + pr.url() + "\nHEAD SHA: " + head + "\nREVIEW RESULT: " + reason
                    + "\nOUTSTANDING PR FEEDBACK:\n"
                    + json(pendingFindings.stream().map(item -> findingContext(item, snapshot)).toList());
            var configured = coordinatorCriteria(TaskPhase.CODE, hint, opts);
            if (router.rankCandidates(configured).isEmpty()) {
                return false;
            }
            ExecutionResult result = failover.executeWithFailover(
                    configured, prompt, worktree, true, opts.stepTimeout(), opts.coordinatorOptions());
            trail.addAll(result.failoverTrail());
            coordinator = result.agentId();
            if (!result.isSuccess()) {
                return false;
            }
            boolean changed;
            try {
                changed = worktreeManager.commitPendingAndCheckChanges(worktree, handle.baseSha(),
                        "steam(" + node.id() + "): coordinator repair after review limit");
            } catch (RuntimeException e) {
                return false;
            }
            if (!changed) {
                return false;
            }
            var push = worktreeManager.pushBranch(worktree, remote.name(), branchName);
            if (!push.pushed()) {
                return false;
            }
            crossReviewedHead = null;
            lastActionableFingerprint = actionableFingerprint(pendingFindings, snapshot);
            completedReviewFixRounds++;
            reportedRound = completedReviewFixRounds;
            if (pr != null) {
                pr = new PullRequestInfo(pr.number(), pr.url(), pr.headBranch(), pr.baseBranch(), push.headSha(),
                        pr.state(), pr.checksPassed(), pr.checksSummary());
            }
            persistProgress(PrProgressStore.STATUS_COORDINATOR_REPAIR,
                    "Coordinator " + coordinator + " pushed repair commit " + push.headSha()
                            + " on round " + completedReviewFixRounds + ".");
            return true;
        }

        private PullRequestFeedback feedback() {
            PullRequestFeedback snapshot = prClient.getPullRequestFeedback(repo, pr.number());
            if (snapshot.pr().number() != pr.number() || blankToNull(snapshot.pr().headSha()) == null) {
                throw new IllegalStateException("GitHub did not return a head SHA for PR #" + pr.number());
            }
            pr = snapshot.pr();
            return snapshot;
        }

        private CrossPrReview crossReview(PullRequestFeedback snapshot) {
            var workers = new StrengthRouter.RoutingCriteria(TaskPhase.REVIEW, hint, codeAllowedAgents(opts),
                    blankToNull(reviewer), author, authorVendor).withStrictExcludeAuthor();
            var broaderPool = new StrengthRouter.RoutingCriteria(TaskPhase.REVIEW, hint, opts.allowedAgents(),
                    blankToNull(reviewer), author, authorVendor).withStrictExcludeAuthor();
            Set<String> workerIds = router.rankCandidates(workers).stream()
                    .map(candidate -> candidate.spec().id()).collect(Collectors.toSet());
            Set<String> fallbackIds = router.rankCandidates(broaderPool).stream()
                    .map(candidate -> candidate.spec().id()).filter(id -> !workerIds.contains(id))
                    .collect(Collectors.toSet());
            if (workerIds.isEmpty() && fallbackIds.isEmpty()) {
                throw new IllegalStateException("PR requires an independent cross-reviewer. No healthy non-author agent is available.");
            }
            String prompt = """
                    You are the independent cross-reviewer for this Steam pull request. Review the actual PR diff and
                    verify any Worker dispositions against the current head. Do not edit files, post reviews, or merge.
                    Return a single JSON object with decision APPROVE or REVISE, summary, and a findings array.
                    Each new finding needs id, priority (P0-P3), path, line, and message. Refer to existing findings
                    by their IDs in your summary instead of filing duplicates. Steam posts your review.

                    """ + reviewInput(snapshot);
            var fallback = new StrengthRouter.RoutingCriteria(TaskPhase.REVIEW, hint, fallbackIds,
                    blankToNull(reviewer), author, authorVendor).withStrictExcludeAuthor();
            ExecutionResult result;
            if (workerIds.isEmpty()) {
                result = runAgent(fallback, prompt);
            } else {
                result = runAgent(workers, prompt);
                if (!result.isSuccess() && !fallbackIds.isEmpty() && !Thread.currentThread().isInterrupted()) {
                    result = runAgent(fallback, prompt);
                }
            }
            reviewer = result.agentId();
            if (!result.isSuccess()) {
                throw new IllegalStateException("Cross-review failed: " + result.formattedFailureDetail());
            }
            return JsonExtractor.extractObject(result.stdout(), CrossPrReview.class, Set.of("decision"))
                    .filter(review -> review.decision() != null)
                    .orElseThrow(() -> new IllegalStateException("Cross-review did not return a valid JSON decision."));
        }

        private CoordinatorPrReview coordinatorReview(PullRequestFeedback snapshot) {
            var configured = coordinatorCriteria(TaskPhase.REVIEW, hint, opts);
            var criteria = new StrengthRouter.RoutingCriteria(configured.phase(), configured.taskHint(),
                    configured.allowedAgentIds(), configured.preferredAgentId(), author, null,
                    configured.preferenceChain()).withStrictExcludeAuthor();
            if (router.rankCandidates(criteria).isEmpty()) {
                throw new IllegalStateException("No healthy non-author Coordinator is available for final PR review.");
            }
            String prompt = """
                    You are the Steam Coordinator performing final PR review. Inspect the PR diff and all feedback.
                    Triages are keyed by finding ID. Assign P0-P3 to every finding with no effective priority.
                    Verify every disposition against this head. Reject unjustified INAPPLICABLE dispositions and
                    unverified FIXED dispositions, with concrete reasons. List only newly discovered findings.
                    Return a single JSON object with these fields:
                    {"decision":"APPROVED","summary":"...","triagedPriorities":{"finding-id":"P2"},
                     "rejectedDispositions":{"finding-id":"reason"},"newFindings":[]}
                    Use APPROVED, REVISE, or BLOCKED. Each new finding has id, priority (P0-P3), path, line, and message.
                    Do not edit files, post reviews, or merge. Steam applies the merge gate to your decision.

                    """ + reviewInput(snapshot);
            ExecutionResult result = runAgent(criteria, prompt);
            coordinator = result.agentId();
            if (!result.isSuccess()) {
                throw new IllegalStateException("Coordinator PR review failed: " + result.formattedFailureDetail());
            }
            CoordinatorPrReview review = JsonExtractor.extractObject(result.stdout(), CoordinatorPrReview.class, Set.of("decision"))
                    .filter(r -> r.decision() == CoordinatorDecision.APPROVED || r.decision() == CoordinatorDecision.REVISE
                            || r.decision() == CoordinatorDecision.BLOCKED)
                    .orElseThrow(() -> new IllegalStateException("Coordinator did not return a valid PR review decision."));
            for (PrFeedbackItem item : snapshot.items()) {
                FindingPriority priority = review.triagedPriorities().get(item.id());
                if (priority != null) {
                    triaged.put(item.id(), priority);
                }
            }
            // A later review can accept a replacement, but silence cannot clear a rejection of the same disposition.
            rejections.entrySet().removeIf(entry -> !Objects.equals(entry.getValue().disposition(),
                    snapshot.dispositions().get(entry.getKey())));
            review.rejectedDispositions().forEach((id, reason) -> rejections.put(id,
                    new DispositionRejection(snapshot.dispositions().get(id), reason)));
            decision = review.decision();
            return new CoordinatorPrReview(decision, review.summary(), triaged, activeRejections(snapshot), review.newFindings());
        }

        private String reviewInput(PullRequestFeedback snapshot) {
            String diff = prClient.getPullRequestDiff(repo, pr.number(), Integer.MAX_VALUE);
            return "TASK: " + node.id() + " " + node.title() + "\n" + node.description()
                    + "\nACCEPTANCE CRITERIA:\n" + node.acceptance() + "\nPR: " + pr.url()
                    + "\nHEAD SHA: " + snapshot.pr().headSha()
                    + "\nPR FEEDBACK (reviewer comments and Worker dispositions):\n"
                    + json(snapshot.items().stream().map(item -> findingContext(item, snapshot)).toList())
                    + "\nPR DIFF:\n" + diff;
        }

        private List<PrReviewFinding> crossFindings(CrossPrReview cross, PullRequestFeedback snapshot) {
            List<PrReviewFinding> findings = new ArrayList<>(cross.findings() == null ? List.of() : cross.findings());
            if (cross.issues() != null) {
                for (String issue : cross.issues()) {
                    if (blankToNull(issue) != null) {
                        findings.add(new PrReviewFinding("cross-" + UUID.randomUUID(),
                                FindingPriority.parseFromText(issue).orElse(FindingPriority.P2), null, null, issue));
                    }
                }
            }
            if (cross.decision() == ReviewVerdict.Decision.REVISE && findings.isEmpty()
                    && pendingFindings(snapshot, null).isEmpty()) {
                if (blankToNull(cross.summary()) == null) {
                    throw new IllegalStateException("Cross-review requested changes without identifying an issue.");
                }
                findings.add(new PrReviewFinding("cross-" + UUID.randomUUID(), FindingPriority.P2,
                        null, null, cross.summary()));
            }
            return validateFindings(findings, snapshot);
        }

        private List<PrReviewFinding> validateFindings(List<PrReviewFinding> findings, PullRequestFeedback snapshot) {
            Set<String> usedIds = new HashSet<>(snapshot.items().stream().map(PrFeedbackItem::id).toList());
            return findings.stream().map(finding -> {
                String id = blankToNull(finding.id());
                if (id == null || finding.priority() == null || blankToNull(finding.message()) == null) {
                    throw new IllegalStateException("A new PR finding is missing its ID, P0-P3 priority, or message.");
                }
                if (!usedIds.add(id)) {
                    id += "-" + UUID.randomUUID();
                }
                return new PrReviewFinding(id, finding.priority(), finding.path(), finding.line(), finding.message());
            }).toList();
        }

        private void requirePublishedFindings(PullRequestFeedback snapshot, List<PrReviewFinding> findings) {
            Set<String> published = new HashSet<>(snapshot.items().stream().map(PrFeedbackItem::id).toList());
            for (PrReviewFinding finding : findings) {
                if (!published.contains(finding.id())) {
                    throw new IllegalStateException("Published PR finding " + finding.id()
                            + " is missing from GitHub feedback.");
                }
            }
        }

        private List<PrFeedbackItem> pendingFindings(PullRequestFeedback snapshot, ReadinessResult readiness) {
            if (readiness == null) {
                var prior = new CoordinatorPrReview(decision, "", triaged, activeRejections(snapshot), List.of());
                readiness = evaluate(snapshot, snapshot, prior);
            }
            List<PrFeedbackItem> pending = new ArrayList<>(readiness.unresolvedFindings());
            pending.addAll(readiness.untriagedFindings());
            return pending;
        }

        private FindingContext findingContext(PrFeedbackItem item, PullRequestFeedback snapshot) {
            FindingDisposition disposition = snapshot.dispositions().get(item.id());
            FindingPriority priority = triaged.getOrDefault(item.id(), item.priority());
            DispositionRejection previous = rejections.get(item.id());
            String rejection = previous != null && Objects.equals(previous.disposition(), disposition)
                    ? previous.reason() : null;
            if (priority == null && disposition != null && rejection == null) {
                priority = disposition.priority();
            }
            return new FindingContext(item, priority, disposition, rejection);
        }

        private Map<String, String> activeRejections(PullRequestFeedback snapshot) {
            Map<String, String> active = new LinkedHashMap<>();
            rejections.forEach((id, rejection) -> {
                if (Objects.equals(rejection.disposition(), snapshot.dispositions().get(id))) {
                    active.put(id, rejection.reason());
                }
            });
            return active;
        }

        private void revise(PullRequestFeedback snapshot, List<PrFeedbackItem> pending, String reason) {
            String head = snapshot.pr().headSha();
            if (!head.equals(worktreeManager.currentHeadSha(worktree))) {
                var sync = worktreeManager.syncBranchFromRemote(worktree, remote.name(), branchName);
                if (!sync.synced()) {
                    var adopted = worktreeManager.adoptRemoteBranch(worktree, remote.name(), branchName);
                    if (!adopted.synced()) {
                        throw new IllegalStateException("Could not synchronize the PR worktree for fixes: "
                                + adopted.message());
                    }
                }
                if (!head.equals(worktreeManager.currentHeadSha(worktree))) {
                    return; // Review the newer remote head before making changes.
                }
            }
            String fingerprint = actionableFingerprint(pending, snapshot);
            String prompt = buildPrWorkerPrompt(node) + """

                    Revisit your existing PR at the head below. Address all outstanding findings.
                    For each finding, return a FIXED disposition if verified, or INAPPLICABLE with a concrete reason
                    the Coordinator can verify. Use the existing finding IDs. Steam pushes and records the dispositions.
                    Return a single JSON object such as {"dispositions":[{"findingId":"f1","status":"FIXED","reason":"..."}]}.
                    """ + "\nPR: " + pr.url() + "\nHEAD SHA: " + head + "\nREVIEW RESULT: " + reason
                    + "\nOUTSTANDING PR FEEDBACK:\n"
                    + json(pending.stream().map(item -> findingContext(item, snapshot)).toList());
            var criteria = new StrengthRouter.RoutingCriteria(TaskPhase.CODE, hint, Set.of(author), author, null, null);
            ExecutionResult code = runAgent(criteria, prompt);
            if (!code.isSuccess()) {
                throw new IllegalStateException("Author Worker could not revise the PR: " + code.formattedFailureDetail());
            }
            String revisedHead = commitAndPush();
            crossReviewedHead = null;
            lastActionableFingerprint = fingerprint;
            completedReviewFixRounds++;
            reportedRound = completedReviewFixRounds;
            persistProgress("Review round " + completedReviewFixRounds + " revised",
                    "Author " + author + " pushed fixes to " + revisedHead + ".");
            Map<String, PrFeedbackItem> byId = new LinkedHashMap<>();
            pending.forEach(item -> byId.put(item.id(), item));
            List<FindingDisposition> dispositions = JsonExtractor.extractObject(
                            code.stdout(), WorkerDispositions.class, Set.of("dispositions"))
                    .map(WorkerDispositions::dispositions).orElse(List.of());
            for (FindingDisposition disposition : dispositions) {
                PrFeedbackItem item = byId.remove(disposition.findingId());
                if (item != null && disposition.status() != null) {
                    prClient.recordDisposition(repo, pr.number(), item.threadId(),
                            new FindingDisposition(item.id(), disposition.status(),
                                    findingContext(item, snapshot).effectivePriority(),
                                    disposition.reason(), revisedHead, author, null));
                }
            }
        }

        private String commitAndPush() {
            if (!worktreeManager.commitPendingAndCheckChanges(worktree, handle.baseSha(),
                    "steam(" + node.id() + "): " + node.title())) {
                throw new IllegalStateException("The Worker produced no changes to publish as a PR.");
            }
            var push = worktreeManager.pushBranch(worktree, remote.name(), branchName);
            if (!push.pushed()) {
                throw new IllegalStateException("Could not push PR branch " + branchName + ": " + push.message());
            }
            if (pr != null) {
                pr = new PullRequestInfo(pr.number(), pr.url(), pr.headBranch(), pr.baseBranch(), push.headSha(),
                        pr.state(), pr.checksPassed(), pr.checksSummary());
            }
            return push.headSha();
        }

        private ReadinessResult evaluate(PullRequestFeedback reviewed, PullRequestFeedback latest, CoordinatorPrReview review) {
            return prReadiness.evaluate(new ReadinessInput(author, reviewer, crossReviewedHead != null, crossReviewedHead,
                    review, reviewed.pr().headSha(), reviewed, latest));
        }

        private ExecutionResult runAgent(StrengthRouter.RoutingCriteria criteria, String prompt) {
            Map<String, ModelOptions> modelOptions = criteria.phase() == TaskPhase.CODE
                    ? opts.workerOptions() : opts.coordinatorOptions();
            ExecutionResult result = failover.executeWithFailover(criteria, prompt, worktree,
                    criteria.phase() == TaskPhase.CODE, opts.stepTimeout(), modelOptions);
            trail.addAll(result.failoverTrail());
            return result;
        }

        private void persistProgress(String status, String detail) {
            var progress = new PrProgressStore.Progress(
                    node.id(), opts.issueNumber(), pr == null ? null : pr.number(),
                    pr == null ? null : pr.url(), branchName,
                    pr == null ? null : pr.headSha(), completedReviewFixRounds, status, detail,
                    Instant.now().toString(), author, lastActionableFingerprint);
            progressStore.save(progress);
            if (opts.issueNumber() != null) {
                prClient.commentOnIssue(repo, opts.issueNumber(),
                        "Steam task `" + node.id() + "` — " + status + "\n\n" + detail);
            }
            ui.step("pr:progress", status + ": " + detail);
        }

        private TaskExecutionRecord record(boolean merged, String reason) {
            String detail = merged ? reason : reason + " Worktree and branch preserved (" + branchName + ").";
            CoordinatorDecision recordedDecision = decision;
            if (pending && recordedDecision == CoordinatorDecision.PENDING) {
                detail = reason + " Resumable pending status. Worktree and branch preserved (" + branchName + ").";
            }
            int rounds = Math.max(reportedRound, completedReviewFixRounds);
            if (rounds <= 0 && (merged || approved)) {
                rounds = 1;
            }
            return new TaskExecutionRecord(node.id(), node.title(), author, reviewer, approved, merged,
                    rounds, List.copyOf(trail), detail,
                    pr == null ? null : pr.number(), pr == null ? null : pr.url(), pr == null ? null : pr.headSha(),
                    coordinator, recordedDecision);
        }

        private String actionableFingerprint(List<PrFeedbackItem> pending, PullRequestFeedback snapshot) {
            List<String> parts = pending.stream()
                    .map(item -> {
                        FindingDisposition disposition = snapshot.dispositions().get(item.id());
                        DispositionRejection rejection = rejections.get(item.id());
                        String rejectionReason = rejection != null
                                && Objects.equals(rejection.disposition(), disposition)
                                ? nullToEmpty(rejection.reason()) : "";
                        return nullToEmpty(item.id()) + "|"
                                + (item.priority() == null ? "" : item.priority().name()) + "|"
                                + nullToEmpty(item.body()) + "|"
                                + nullToEmpty(item.path()) + "|"
                                + (item.line() == null ? "" : item.line().toString()) + "|"
                                + (disposition == null || disposition.status() == null
                                ? "" : disposition.status().name()) + "|"
                                + nullToEmpty(disposition == null ? null : disposition.reason()) + "|"
                                + rejectionReason;
                    })
                    .sorted()
                    .toList();
            return nullToEmpty(snapshot.pr().headSha()) + "#" + String.join("\n", parts);
        }

        private static String nullToEmpty(String value) {
            return value == null ? "" : value;
        }
    }

    private static String buildPrWorkerPrompt(TaskNode node) {
        return buildCodeTaskPrompt(node, List.of())
                + "\nDo NOT run local merges, self-review, or run gh pr merge. Steam publishes the PR and handles reviews and merging.\n";
    }

    private static String json(Object value) {
        return JsonExtractor.mapper().valueToTree(value).toPrettyString();
    }

    private static String summary(String value) {
        return value == null ? "" : value.strip();
    }

    private static String reviewSummary(String value) {
        String cleaned = summary(value).replace("<!--", "&lt;!--");
        return cleaned.isBlank() ? "Steam review recorded." : cleaned;
    }

    private TaskExecutionRecord executeSingleTaskWithReview(
            TaskNode node,
            WorktreeManager.GitContext gitCtx,
            WorktreeManager.WorktreeHandle handle,
            String assignedPrefer,
            OrchestrationOptions opts
    ) {
        Path execDir = handle != null ? handle.worktreePath() : workspace;
        List<String> reviewFeedback = new ArrayList<>();
        List<String> combinedTrail = new ArrayList<>();
        String lastAuthor = "";
        String lastAuthorVendor = "";
        String lastReviewer = "";
        int maxRounds = opts.enableCrossReview() ? Math.max(1, opts.maxReviewRounds()) : 1;

        for (int round = 1; round <= maxRounds; round++) {
            String hint = node.title() + " " + node.description() + " " + (node.preferredSpecialty() == null ? "" : node.preferredSpecialty());
            String codePrompt = buildCodeTaskPrompt(node, reviewFeedback);
            StrengthRouter.RoutingCriteria codeCriteria = new StrengthRouter.RoutingCriteria(
                    TaskPhase.CODE, hint, codeAllowedAgents(opts), assignedPrefer, null, null,
                    codePreferenceChain(opts, assignedPrefer)
            );

            ExecutionResult codeRes = failover.executeWithFailover(
                    codeCriteria, codePrompt, execDir, true, opts.stepTimeout(), opts.workerOptions());
            combinedTrail.addAll(codeRes.failoverTrail());
            lastAuthor = codeRes.agentId();
            lastAuthorVendor = codeRes.vendor();

            if (!codeRes.isSuccess()) {
                return new TaskExecutionRecord(
                        node.id(), node.title(), lastAuthor, lastReviewer,
                        false, false, round, combinedTrail,
                        "编码执行失败: " + codeRes.failureKind()
                );
            }

            if (gitCtx == null || handle == null) {
                return new TaskExecutionRecord(
                        node.id(), node.title(), lastAuthor, "",
                        true, true, round, combinedTrail,
                        summarizeOutput(codeRes.stdout(), "执行完成")
                );
            }

            boolean hasDiff = worktreeManager.commitPendingAndCheckChanges(
                    handle.worktreePath(), handle.baseSha(),
                    "steam(" + node.id() + "): " + node.title());

            if (!hasDiff) {
                return new TaskExecutionRecord(
                        node.id(), node.title(), lastAuthor, "",
                        true, true, round, combinedTrail,
                        summarizeOutput(codeRes.stdout(), "无需额外文件变更")
                );
            }

            if (!opts.enableCrossReview()) {
                return new TaskExecutionRecord(
                        node.id(), node.title(), lastAuthor, "",
                        true, false, round, combinedTrail,
                        "编码完成（已跳过交叉审查）"
                );
            }

            String diff = worktreeManager.diffAgainstBase(handle.worktreePath(), handle.baseSha(), 80_000);
            String reviewPrompt = buildReviewPrompt(node.title() + "\n" + node.description(), node.acceptance(), diff);
            StrengthRouter.RoutingCriteria reviewCriteria = reviewCriteriaFor(hint, opts, lastAuthor, lastAuthorVendor);

            ExecutionResult revRes = failover.executeWithFailover(
                    reviewCriteria, reviewPrompt, handle.worktreePath(), false, opts.stepTimeout(), opts.coordinatorOptions());
            combinedTrail.addAll(revRes.failoverTrail());
            lastReviewer = revRes.agentId() == null ? "" : revRes.agentId();

            if (!revRes.isSuccess()) {
                return reviewBlocked(node, lastAuthor, lastReviewer, round, combinedTrail,
                        "审查进程失败 (" + revRes.failureKind() + ")");
            }
            if (lastReviewer.isBlank() || lastReviewer.equalsIgnoreCase(String.valueOf(lastAuthor))) {
                return reviewBlocked(node, lastAuthor, lastReviewer, round, combinedTrail,
                        "审查者与作者相同，不属于独立审查");
            }

            ReviewVerdict verdict;
            try {
                verdict = ReviewVerdict.parseStrict(revRes.stdout());
            } catch (IllegalArgumentException e) {
                return reviewBlocked(node, lastAuthor, lastReviewer, round, combinedTrail, e.getMessage());
            }
            String reviewBadge = ConsoleUi.formatAgentPhase(lastReviewer, TaskPhase.REVIEW);
            if (verdict.isApproved()) {
                ui.success(reviewBadge,
                        "异构交叉审查通过 [author=" + lastAuthor + " → reviewer=" + lastReviewer + "]: " + verdict.summary());
                return new TaskExecutionRecord(
                        node.id(), node.title(), lastAuthor, lastReviewer,
                        true, false, round, combinedTrail,
                        verdict.summary().isBlank() ? "交叉审查通过" : verdict.summary()
                );
            }

            ui.warn(reviewBadge,
                    "第 " + round + " 轮审查要求修订: " + verdict.summary());
            reviewFeedback.clear();
            if (!verdict.summary().isBlank()) {
                reviewFeedback.add(verdict.summary());
            }
            reviewFeedback.addAll(verdict.issues());
        }

        return new TaskExecutionRecord(
                node.id(), node.title(), lastAuthor, lastReviewer,
                false, false, maxRounds, combinedTrail,
                "达到最大审查修订轮次 (" + maxRounds + ")，分支已保留供人工检查"
        );
    }

    private static List<TaskNode> selectDisjointBatch(List<TaskNode> ready, int maxParallel) {
        List<TaskNode> selected = new ArrayList<>();
        Set<String> claimedFiles = new HashSet<>();
        for (TaskNode candidate : ready) {
            if (selected.size() >= maxParallel) {
                break;
            }
            if (selected.isEmpty()) {
                selected.add(candidate);
                claimedFiles.addAll(candidate.targetFiles());
                continue;
            }
            // Only co-schedule tasks when both declare non-overlapping targetFiles, or when targetFiles are disjoint
            if (!candidate.targetFiles().isEmpty() && !claimedFiles.isEmpty()) {
                boolean overlaps = candidate.targetFiles().stream().anyMatch(claimedFiles::contains);
                if (!overlaps) {
                    selected.add(candidate);
                    claimedFiles.addAll(candidate.targetFiles());
                }
            }
        }
        return selected;
    }

    public static boolean isLikelyPureQuestion(String raw) {
        if (raw == null || raw.isBlank()) return true;
        String trimmed = raw.trim();
        String lower = trimmed.toLowerCase(Locale.ROOT);
        boolean endsWithQ = trimmed.endsWith("?") || trimmed.endsWith("？");
        boolean hasAction = ACTION_CUES.stream().anyMatch(lower::contains);
        if (endsWithQ && !hasAction) {
            return true;
        }
        return (lower.startsWith("解释") || lower.startsWith("分析") || lower.startsWith("什么是")
                || lower.startsWith("explain ") || lower.startsWith("what is ") || lower.startsWith("how does "))
                && !hasAction;
    }

    private TaskPlan parseValidatedPlan(String stdout, String originalGoal) {
        Optional<TaskPlan> extracted = JsonExtractor.extractObject(
                stdout, TaskPlan.class, Set.of("mode", "tasks", "directResponse"));
        if (extracted.isPresent()) {
            TaskPlan p = extracted.get();
            if (p.mode() == TaskPlan.PlanMode.ANSWER) {
                return p;
            }
            List<TaskNode> validNodes = new ArrayList<>();
            Set<String> seenIds = new LinkedHashSet<>();
            int idx = 1;
            for (TaskNode n : p.tasks()) {
                if (n == null) continue;
                String id = (n.id() == null || n.id().isBlank()) ? "task-" + idx : n.id().trim();
                while (seenIds.contains(id)) {
                    idx++;
                    id = "task-" + idx;
                }
                seenIds.add(id);
                String title = (n.title() == null || n.title().isBlank()) ? summarizeGoal(originalGoal) : n.title().trim();
                String desc = (n.description() == null || n.description().isBlank()) ? originalGoal : n.description().trim();
                String acc = (n.acceptance() == null || n.acceptance().isBlank())
                        ? "Changes cleanly satisfy the task description with no regressions."
                        : n.acceptance().trim();
                validNodes.add(new TaskNode(
                        id, title, desc, acc, n.dependsOn(), n.targetFiles(), n.preferredSpecialty(),
                        canonicalAgentId(n.assignedWorker())));
                idx++;
            }
            if (!validNodes.isEmpty()) {
                // Scrub unknown dependency references
                List<TaskNode> cleaned = validNodes.stream()
                        .map(n -> new TaskNode(
                                n.id(), n.title(), n.description(), n.acceptance(),
                                n.dependsOn().stream().filter(d -> seenIds.contains(d) && !d.equals(n.id())).toList(),
                                n.targetFiles(), n.preferredSpecialty(), n.assignedWorker()
                        ))
                        .toList();
                return new TaskPlan(TaskPlan.PlanMode.EXECUTE, p.summary(), p.directResponse(), cleaned);
            }
        }
        // Resilient fallback: treat goal as a single executable task
        return new TaskPlan(
                TaskPlan.PlanMode.EXECUTE,
                summarizeGoal(originalGoal),
                null,
                List.of(new TaskNode(
                        "task-1",
                        summarizeGoal(originalGoal),
                        originalGoal,
                        "All requested changes are implemented cleanly and verified.",
                        List.of(),
                        List.of(),
                        ""
                ))
        );
    }

    private TaskExecutionRecord reviewBlocked(
            TaskNode node, String author, String reviewer, int round, List<String> trail, String reason
    ) {
        String message = "交叉审查未通过，任务未批准、未合入，分支已保留供人工检查: " + reason;
        ui.warn("review", "任务 [" + node.id() + "] " + message);
        return new TaskExecutionRecord(
                node.id(), node.title(), author, reviewer, false, false, round, trail, message);
    }

    private String buildExplorePrompt(String question, List<String> history) {
        StringBuilder sb = new StringBuilder();
        sb.append("You are participating in `steam` multi-CLI collaboration in READ-ONLY exploration mode.\n");
        sb.append("Workspace directory: ").append(workspace).append("\n");
        sb.append("Answer concisely and accurately in the user's language. Do NOT modify any files.\n\n");
        appendHistory(sb, history);
        sb.append("USER REQUEST:\n").append(question.trim()).append("\n");
        return sb.toString();
    }

    private String buildPlanPrompt(String goal, List<String> history, String fileListing, OrchestrationOptions opts) {
        StringBuilder sb = new StringBuilder();
        sb.append("You are the lead architect & task planner for `steam` multi-CLI orchestrator.\n");
        sb.append("You are the Coordinator. Do NOT edit files in this step. Decompose the goal and assign each coding task to the best-suited Worker.\n");
        sb.append("Return ONLY a single raw JSON object (no markdown fences, no prose):\n");
        sb.append("{\n");
        sb.append("  \"mode\": \"ANSWER\" | \"EXECUTE\",\n");
        sb.append("  \"summary\": \"one-sentence summary in user's language\",\n");
        sb.append("  \"directResponse\": \"full answer if mode is ANSWER, else null\",\n");
        sb.append("  \"tasks\": [\n");
        sb.append("    {\n");
        sb.append("      \"id\": \"short-kebab-id\",\n");
        sb.append("      \"title\": \"concise title\",\n");
        sb.append("      \"description\": \"clear self-contained implementation instructions\",\n");
        sb.append("      \"acceptance\": \"concrete verification criteria\",\n");
        sb.append("      \"dependsOn\": [],\n");
        sb.append("      \"targetFiles\": [\"relative/path.ext\"],\n");
        sb.append("      \"preferredSpecialty\": \"architecture|refactor|java|algorithms|debugging|tests|docs|explore\",\n");
        sb.append("      \"assignedWorker\": \"<workerId from the WORKER POOL, or null>\"\n");
        sb.append("    }\n");
        sb.append("  ]\n");
        sb.append("}\n");
        sb.append("Guidelines:\n");
        sb.append("- Keep simple or tightly-coupled changes as 1 single task! Split into multiple tasks ONLY when genuinely independent modules/files can be built in parallel or clear stages.\n");
        sb.append("- Populate `targetFiles` accurately so disjoint tasks can execute concurrently across isolated Git worktrees.\n");
        sb.append("- Set \"assignedWorker\" on every EXECUTE task to exactly one healthy Worker id from the WORKER POOL, matching CODE strength and specialties. Use null only when the pool is empty.\n\n");
        sb.append("WORKER POOL (healthy coding CLIs — id, displayName, CODE strength, specialties):\n");
        String pool = describeWorkerPool(opts);
        sb.append(pool.isBlank() ? "(empty)\n" : pool).append("\n\n");
        sb.append("WORKSPACE FILES (bounded):\n").append(fileListing).append("\n\n");
        appendHistory(sb, history);
        sb.append("USER GOAL:\n").append(goal.trim()).append("\n");
        return sb.toString();
    }

    private String describeWorkerPool(OrchestrationOptions opts) {
        Set<String> workers = opts.workerAgents() == null ? Set.of() : opts.workerAgents();
        long now = Instant.now().getEpochSecond();
        StringBuilder sb = new StringBuilder();
        for (AgentHealth health : registry.inspectFast()) {
            if (!health.isHealthy(now)) {
                continue;
            }
            AgentSpec spec = health.spec();
            if (!workers.isEmpty() && !containsId(workers, spec.id())) {
                continue;
            }
            sb.append("- id=").append(spec.id())
                    .append(" displayName=").append(spec.displayName())
                    .append(" CODE=").append(spec.strengthFor(TaskPhase.CODE))
                    .append(" specialties=").append(String.join(",", spec.specialties()))
                    .append('\n');
        }
        return sb.toString();
    }

    private StrengthRouter.RoutingCriteria coordinatorCriteria(
            TaskPhase phase,
            String hint,
            OrchestrationOptions opts
    ) {
        return new StrengthRouter.RoutingCriteria(
                phase,
                hint,
                coordinatorAllowed(opts),
                coordinatorPreferred(opts),
                null,
                null,
                coordinatorChain(opts)
        );
    }

    private StrengthRouter.RoutingCriteria reviewCriteriaFor(
            String hint,
            OrchestrationOptions opts,
            String lastAuthor,
            String lastAuthorVendor
    ) {
        String coord = explicitCoordinatorId(opts);
        if (coord != null && (lastAuthor == null || !coord.equalsIgnoreCase(lastAuthor))) {
            return new StrengthRouter.RoutingCriteria(
                    TaskPhase.REVIEW, hint, coordinatorAllowed(opts), coord,
                    lastAuthor, lastAuthorVendor, coordinatorChain(opts));
        }
        return new StrengthRouter.RoutingCriteria(
                TaskPhase.REVIEW, hint, opts.allowedAgents(), null, lastAuthor, lastAuthorVendor);
    }

    private String explicitCoordinatorId(OrchestrationOptions opts) {
        if (opts == null || isAutoToken(opts.coordinatorAgent())) {
            return null;
        }
        return canonicalAgentId(opts.coordinatorAgent());
    }

    private String coordinatorPreferred(OrchestrationOptions opts) {
        String explicit = explicitCoordinatorId(opts);
        if (explicit != null) {
            return explicit;
        }
        if (opts == null || isAutoToken(opts.preferredAgent())) {
            return null;
        }
        return canonicalAgentId(opts.preferredAgent());
    }

    private List<String> coordinatorChain(OrchestrationOptions opts) {
        String primary = explicitCoordinatorId(opts);
        if (primary == null) {
            return List.of();
        }
        LinkedHashSet<String> chain = new LinkedHashSet<>();
        chain.add(primary);
        if (opts.backupCoordinators() != null) {
            for (String backup : opts.backupCoordinators()) {
                if (isAutoToken(backup)) {
                    continue;
                }
                String id = canonicalAgentId(backup);
                if (id != null) {
                    chain.add(id);
                }
            }
        }
        return List.copyOf(chain);
    }

    /**
     * When backup coordinators are configured, PLAN/EXPLORE/REVIEW/JUDGE stay inside that chain
     * so a Worker cannot steal the Coordinator role. With no backups, any healthy CLI can take over.
     */
    private Set<String> coordinatorAllowed(OrchestrationOptions opts) {
        List<String> chain = coordinatorChain(opts);
        if (chain.size() <= 1) {
            return opts.allowedAgents() == null ? Set.of() : opts.allowedAgents();
        }
        LinkedHashSet<String> allowed = new LinkedHashSet<>(chain);
        if (opts.allowedAgents() != null && !opts.allowedAgents().isEmpty()) {
            allowed.retainAll(opts.allowedAgents());
            if (allowed.isEmpty()) {
                return opts.allowedAgents();
            }
        }
        return Set.copyOf(allowed);
    }

    private Set<String> codeAllowedAgents(OrchestrationOptions opts) {
        Set<String> workers = opts.workerAgents() == null ? Set.of() : opts.workerAgents();
        if (workers.isEmpty()) {
            return opts.allowedAgents() == null ? Set.of() : opts.allowedAgents();
        }
        if (opts.allowedAgents() == null || opts.allowedAgents().isEmpty()) {
            return workers;
        }
        LinkedHashSet<String> intersection = new LinkedHashSet<>(workers);
        intersection.retainAll(opts.allowedAgents());
        return intersection.isEmpty() ? workers : Set.copyOf(intersection);
    }

    private String preferredCoder(
            TaskNode node,
            OrchestrationOptions opts,
            List<StrengthRouter.ScoredAgent> healthyCoders,
            int index
    ) {
        Set<String> pool = opts.workerAgents() == null ? Set.of() : opts.workerAgents();
        String prefer = isAutoToken(opts.preferredAgent()) ? null : canonicalAgentId(opts.preferredAgent());
        if (prefer != null && (pool.isEmpty() || containsId(pool, prefer))) {
            return prefer;
        }
        if (pool.size() == 1) {
            return canonicalAgentId(pool.iterator().next());
        }
        String assigned = node.assignedWorker() == null ? null : canonicalAgentId(node.assignedWorker());
        if (assigned != null && (pool.isEmpty() || containsId(pool, assigned))) {
            boolean healthy = healthyCoders.stream().anyMatch(s -> s.spec().id().equalsIgnoreCase(assigned));
            if (healthy) {
                return assigned;
            }
        }
        if (!healthyCoders.isEmpty()) {
            return healthyCoders.get(Math.floorMod(index, healthyCoders.size())).spec().id();
        }
        return null;
    }

    private List<String> codePreferenceChain(OrchestrationOptions opts, String assignedPrefer) {
        if (opts.workerAgents() == null || opts.workerAgents().isEmpty()) {
            return List.of();
        }
        LinkedHashSet<String> chain = new LinkedHashSet<>();
        if (!isAutoToken(assignedPrefer)) {
            String first = canonicalAgentId(assignedPrefer);
            if (first != null) {
                chain.add(first);
            }
        }
        for (String id : opts.workerAgents()) {
            String canon = canonicalAgentId(id);
            if (canon != null) {
                chain.add(canon);
            }
        }
        return List.copyOf(chain);
    }

    private String canonicalAgentId(String raw) {
        if (isAutoToken(raw)) {
            return null;
        }
        String trimmed = raw.trim();
        return registry.findSpec(trimmed).map(AgentSpec::id).orElse(trimmed.toLowerCase(Locale.ROOT));
    }

    private static boolean isAutoToken(String raw) {
        return raw == null || raw.isBlank() || "auto".equalsIgnoreCase(raw.trim());
    }

    private static boolean containsId(Set<String> ids, String candidate) {
        if (ids == null || candidate == null) {
            return false;
        }
        for (String id : ids) {
            if (id != null && id.equalsIgnoreCase(candidate)) {
                return true;
            }
        }
        return false;
    }

    private static String blankToNull(String raw) {
        return raw == null || raw.isBlank() ? null : raw.trim();
    }

    private static String buildCodeTaskPrompt(TaskNode node, List<String> reviewFeedback) {
        StringBuilder sb = new StringBuilder();
        sb.append("You are an implementation agent orchestrated by `steam` inside an isolated workspace.\n");
        sb.append("Implement the assigned task directly on disk, run relevant local checks/tests if applicable, and keep changes focused.\n");
        sb.append("Do NOT run `git push` or switch branches (`steam` manages worktrees and branch merges).\n\n");
        sb.append("TASK ID: ").append(node.id()).append("\n");
        sb.append("TITLE: ").append(node.title()).append("\n");
        sb.append("INSTRUCTIONS:\n").append(node.description()).append("\n\n");
        sb.append("ACCEPTANCE CRITERIA:\n").append(node.acceptance()).append("\n");
        if (!node.targetFiles().isEmpty()) {
            sb.append("TARGET FILES: ").append(String.join(", ", node.targetFiles())).append("\n");
        }
        if (reviewFeedback != null && !reviewFeedback.isEmpty()) {
            sb.append("\nPREVIOUS CROSS-REVIEW FEEDBACK TO FIX:\n");
            for (String item : reviewFeedback) {
                sb.append("- ").append(item).append("\n");
            }
        }
        return sb.toString();
    }

    private static String buildReviewPrompt(String taskSpec, String acceptance, String diff) {
        return "You are an independent heterogeneous code reviewer in `steam`.\n"
                + "Do NOT modify any files. Inspect the git diff below strictly against the task specification and acceptance criteria.\n"
                + "Return ONLY a single raw JSON object (no prose, no markdown fences):\n"
                + "{\"decision\":\"APPROVE\"|\"REVISE\",\"summary\":\"concise verdict in Chinese\",\"issues\":[\"specific actionable bug/regression if REVISE\"]}\n"
                + "Approve if the implementation is correct, complete, and safe; request REVISE only for genuine bugs, missing requirements, or security/build issues.\n\n"
                + "TASK:\n" + taskSpec + "\n\n"
                + "ACCEPTANCE CRITERIA:\n" + acceptance + "\n\n"
                + "GIT DIFF:\n" + diff + "\n";
    }

    private static String buildJudgePrompt(
            String goal,
            List<RaceOutcome.CandidateResult> succeeded,
            boolean codeMode
    ) {
        StringBuilder sb = new StringBuilder();
        sb.append("You are the impartial Judge in `steam` multi-CLI arena mode.\n");
        sb.append("Evaluate each candidate CLI's solution for correctness, completeness, code quality, and clarity.\n");
        sb.append("Return ONLY a single raw JSON object (no markdown fences, no extra prose):\n");
        sb.append("{\"winner\":\"<agentId>\",\"rationale\":\"concise reason in Chinese\",\"scores\":{\"<agentId>\":95}}\n\n");
        sb.append("ORIGINAL GOAL:\n").append(goal).append("\n\n");
        for (RaceOutcome.CandidateResult c : succeeded) {
            sb.append("=== CANDIDATE [").append(c.agentId()).append("] (duration ")
                    .append(c.durationMs()).append(" ms) ===\n");
            if (codeMode && !c.diffPatch().isBlank()) {
                sb.append("GIT DIFF:\n").append(c.diffPatch()).append("\n\n");
            } else {
                sb.append("OUTPUT:\n").append(c.summaryText()).append("\n\n");
            }
        }
        return sb.toString();
    }

    private static void appendHistory(StringBuilder sb, List<String> history) {
        if (history == null || history.isEmpty()) return;
        sb.append("RECENT SESSION CONTEXT:\n");
        int start = Math.max(0, history.size() - 8);
        for (int i = start; i < history.size(); i++) {
            sb.append("- ").append(history.get(i)).append("\n");
        }
        sb.append("\n");
    }

    private static String summarizeGoal(String goal) {
        if (goal == null) return "Task";
        String oneLine = goal.replaceAll("\\s+", " ").trim();
        return oneLine.length() > 72 ? oneLine.substring(0, 69) + "..." : oneLine;
    }

    private static String summarizeOutput(String out, String fallback) {
        if (out == null || out.isBlank()) return fallback;
        String oneLine = out.replaceAll("\\s+", " ").trim();
        return oneLine.length() > 140 ? oneLine.substring(0, 137) + "..." : oneLine;
    }
}

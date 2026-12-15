package io.speedle.steam.router;

import io.speedle.steam.agent.CliRunner;
import io.speedle.steam.agent.CooldownStore;
import io.speedle.steam.agent.WorkerFailureStore;
import io.speedle.steam.model.AgentSpec;
import io.speedle.steam.model.CooldownEntry;
import io.speedle.steam.model.ExecutionResult;
import io.speedle.steam.model.FailureKind;
import io.speedle.steam.model.ModelOptions;
import io.speedle.steam.model.TaskPhase;
import io.speedle.steam.util.ConsoleUi;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Executes a logical phase across ranked CLI candidates with automatic circuit-breaking
 * and seamless failover on 429 rate-limits, quota exhaustion, auth issues, or timeouts.
 */
public final class FailoverExecutor {
    public static final int DEFAULT_MAX_TRANSIENT_RETRIES = 2;
    public static final long DEFAULT_RETRY_BACKOFF_MILLIS = 2_000L;
    static final String RESUME_NOTICE = "RESUMED RUN: An earlier attempt stopped on a transient error/timeout. "
            + "Check git status and git log first and continue from existing worktree progress; do not start over.";

    private static final Pattern TRANSIENT_PATTERN = Pattern.compile(
            "(?i)(?:econnreset|etimedout|econnaborted|epipe|enetunreach|ehostunreach"
                    + "|connection\\s+(?:reset|closed|aborted|timed\\s+out)"
                    + "|socket\\s+hang\\s+up|unexpected\\s+eof|premature\\s+(?:close|eof)"
                    + "|stream\\s+(?:disconnected|closed|error)|network\\s+(?:error|is\\s+unreachable)"
                    + "|temporary\\s+failure\\s+in\\s+name\\s+resolution|\\b50[234]\\s+(?:bad\\s+gateway"
                    + "|service\\s+unavailable|gateway\\s+time-?out))");

    private final StrengthRouter router;
    private final CliRunner runner;
    private final CooldownStore cooldownStore;
    private final ConsoleUi ui;
    private final WorkerFailureStore failureStore;
    private final int maxTransientRetries;
    private final long retryBackoffMillis;
    private final Map<String, Semaphore> workerPermits = new ConcurrentHashMap<>();

    public FailoverExecutor(
            StrengthRouter router,
            CliRunner runner,
            CooldownStore cooldownStore,
            ConsoleUi ui
    ) {
        this(router, runner, cooldownStore, ui, null);
    }

    public FailoverExecutor(
            StrengthRouter router,
            CliRunner runner,
            CooldownStore cooldownStore,
            ConsoleUi ui,
            WorkerFailureStore failureStore
    ) {
        this(router, runner, cooldownStore, ui, failureStore,
                envLong("STEAM_MAX_TRANSIENT_RETRIES", DEFAULT_MAX_TRANSIENT_RETRIES, 0L, 10L).intValue(),
                envLong("STEAM_TRANSIENT_RETRY_BACKOFF_MS", DEFAULT_RETRY_BACKOFF_MILLIS, 0L, 60_000L));
    }

    public FailoverExecutor(
            StrengthRouter router,
            CliRunner runner,
            CooldownStore cooldownStore,
            ConsoleUi ui,
            WorkerFailureStore failureStore,
            int maxTransientRetries,
            long retryBackoffMillis
    ) {
        this.router = router;
        this.runner = runner;
        this.cooldownStore = cooldownStore;
        this.ui = ui;
        this.failureStore = failureStore;
        this.maxTransientRetries = Math.max(0, maxTransientRetries);
        this.retryBackoffMillis = Math.max(0L, retryBackoffMillis);
    }

    public ExecutionResult executeWithFailover(
            StrengthRouter.RoutingCriteria criteria,
            String prompt,
            Path workingDir,
            boolean allowWrite,
            Duration timeout
    ) {
        return executeWithFailover(criteria, prompt, workingDir, allowWrite, timeout, Map.of());
    }

    public ExecutionResult executeWithFailover(
            StrengthRouter.RoutingCriteria criteria,
            String prompt,
            Path workingDir,
            boolean allowWrite,
            Duration timeout,
            Map<String, ModelOptions> modelOptionsByAgent
    ) {
        return executeWithFailover(criteria, prompt, workingDir, allowWrite, timeout, null, modelOptionsByAgent,
                Map.of());
    }

    public ExecutionResult executeWithFailover(
            StrengthRouter.RoutingCriteria criteria, String prompt, Path workingDir, boolean allowWrite,
            Duration timeout, Duration stallTimeout, Map<String, ModelOptions> modelOptionsByAgent
    ) {
        return executeWithFailover(criteria, prompt, workingDir, allowWrite, timeout, stallTimeout,
                modelOptionsByAgent, Map.of());
    }

    /**
     * Same as above, additionally capping concurrent write executions per worker at run time so a
     * task that fails over onto a capped worker still respects that worker's limit.
     */
    public ExecutionResult executeWithFailover(
            StrengthRouter.RoutingCriteria criteria,
            String prompt,
            Path workingDir,
            boolean allowWrite,
            Duration timeout,
            Map<String, ModelOptions> modelOptionsByAgent,
            Map<String, Integer> workerLimits
    ) {
        return executeWithFailover(criteria, prompt, workingDir, allowWrite, timeout, null, modelOptionsByAgent,
                workerLimits);
    }

    public ExecutionResult executeWithFailover(
            StrengthRouter.RoutingCriteria criteria, String prompt, Path workingDir, boolean allowWrite,
            Duration timeout, Duration stallTimeout, Map<String, ModelOptions> modelOptionsByAgent,
            Map<String, Integer> workerLimits
    ) {
        return executeWithFailover(criteria, prompt, workingDir, allowWrite, timeout, stallTimeout,
                modelOptionsByAgent, workerLimits, null);
    }

    /**
     * Full form. {@code inbox} is forwarded unchanged to every candidate attempt; {@link CliRunner}
     * exposes its ACK capability only to a writeable CODE worker, and only through its reserved
     * environment variable.
     */
    public ExecutionResult executeWithFailover(
            StrengthRouter.RoutingCriteria criteria, String prompt, Path workingDir, boolean allowWrite,
            Duration timeout, Duration stallTimeout, Map<String, ModelOptions> modelOptionsByAgent,
            Map<String, Integer> workerLimits, CliRunner.InboxAccess inbox
    ) {
        return execute(criteria, prompt, workingDir, allowWrite, timeout, stallTimeout, modelOptionsByAgent,
                workerLimits, inbox, null);
    }

    /**
     * Read-only interactive form, used by every read-only EXPLORE ask: REPL {@code /ask}, {@code steam ask},
     * and pure questions auto-routed by {@code steam} / {@code steam run}. {@code totalBudget} bounds the
     * whole call: each subprocess attempt and retry backoff is clamped to the remaining budget, and a
     * timed-out CLI is not restarted in place, so the next eligible candidate runs instead. Fast
     * transport retries are unchanged. Once the budget is spent the last genuine failure is returned
     * promptly (also when a retry backoff consumed the remainder), without launching another CLI.
     * This is not a hard wall-clock guarantee: {@link CliRunner} enforces a 1 second minimum per
     * attempt and may wait a few seconds for a killed process to exit and drain its output.
     */
    public ExecutionResult executeInteractive(
            StrengthRouter.RoutingCriteria criteria, String prompt, Path workingDir, Duration timeout,
            Duration totalBudget, Map<String, ModelOptions> modelOptionsByAgent
    ) {
        Budget budget = null;
        if (totalBudget != null && !totalBudget.isZero() && !totalBudget.isNegative()) {
            long nanos;
            try {
                nanos = totalBudget.toNanos();
            } catch (ArithmeticException tooLarge) {
                nanos = Long.MAX_VALUE / 4; // about 73 years: effectively unbounded, no overflow
            }
            budget = new Budget(System.nanoTime() + Math.min(nanos, Long.MAX_VALUE / 4));
        }
        return execute(criteria, prompt, workingDir, false, timeout, null, modelOptionsByAgent, Map.of(), null,
                budget);
    }

    /** Monotonic end-to-end deadline of an interactive call. */
    private record Budget(long deadlineNanos) {
        long remainingNanos() {
            return deadlineNanos - System.nanoTime();
        }

        boolean exhausted() {
            return remainingNanos() < 1_000_000L; // below the 1 ms clamp floor: nothing useful can still run
        }
    }

    private static Duration clamp(Duration d, Budget budget) {
        if (budget == null) {
            return d;
        }
        Duration rem = Duration.ofNanos(Math.max(1_000_000L, budget.remainingNanos()));
        return d == null || d.compareTo(rem) > 0 ? rem : d;
    }

    private ExecutionResult execute(
            StrengthRouter.RoutingCriteria criteria, String prompt, Path workingDir, boolean allowWrite,
            Duration timeout, Duration stallTimeout, Map<String, ModelOptions> modelOptionsByAgent,
            Map<String, Integer> workerLimits, CliRunner.InboxAccess inbox, Budget budget
    ) {
        Map<String, Integer> limits = workerLimits == null ? Map.of() : workerLimits;
        List<StrengthRouter.ScoredAgent> ranked = router.rankCandidates(criteria);
        if (ranked.isEmpty()) {
            throw new IllegalStateException(
                    "当前没有可用的健康 LLM CLI（请运行 `steam agents` 或 `steam cooldowns --clear` 检查状态）"
            );
        }

        Map<String, ModelOptions> optionsByAgent = modelOptionsByAgent == null ? Map.of() : modelOptionsByAgent;
        boolean trackWorker = failureStore != null && criteria.phase() == TaskPhase.CODE && allowWrite;
        List<String> trail = new ArrayList<>();
        ExecutionResult lastFailure = null;

        for (int i = 0; i < ranked.size(); i++) {
            StrengthRouter.ScoredAgent candidate = ranked.get(i);
            AgentSpec spec = candidate.spec();
            if (Thread.currentThread().isInterrupted()) {
                trail.add(spec.id() + ":cancelled");
                return cancelledResult(spec, criteria.phase(), "execution interrupted", trail);
            }
            String badge = ConsoleUi.formatAgentPhase(spec.id(), criteria.phase());
            if (budget != null && budget.exhausted() && lastFailure != null) {
                trail.add(spec.id() + ":budget_exhausted");
                ui.error(badge, "交互式时间预算已用尽，停止尝试其余候选");
                return lastFailure.withFailoverTrail(trail);
            }
            ui.step(badge, "路由评分 " + candidate.score() + " (" + candidate.reason() + ")");

            ModelOptions configured = optionsByAgent.getOrDefault(spec.id(), ModelOptions.EMPTY);
            List<String> chain = modelChain(spec, configured);
            boolean chained = chain.size() > 1;
            boolean hasNext = i + 1 < ranked.size();
            ExecutionResult res = null;
            boolean modelsExhausted = false;
            ModelSkips skips = new ModelSkips();
            CooldownEntry lastRecorded = null;
            CooldownEntry agentSkip = null;
            boolean budgetExpired = false;

            for (int m = 0; m < chain.size(); m++) {
                if (Thread.currentThread().isInterrupted()) {
                    trail.add(spec.id() + ":cancelled");
                    return cancelledResult(spec, criteria.phase(), "execution interrupted", trail);
                }
                String model = chain.get(m);
                long now = Instant.now().getEpochSecond();
                Optional<CooldownEntry> activeCooldown = cooldownStore.activeModelCooldown(spec.id(), model, now);
                if (activeCooldown.isPresent()) {
                    // Cheap pre-check so a known-cooled model never waits for a worker slot.
                    skips.add(spec.id(), model, activeCooldown.get(), now, trail, badge);
                    modelsExhausted = true;
                    continue;
                }
                modelsExhausted = false;
                String attemptLabel = ranked.size() > 1
                        ? "执行中 (候选 " + (i + 1) + "/" + ranked.size() + ")" : "执行中";
                Attempt attempt = runWithRetries(spec, criteria, prompt, workingDir, allowWrite, model, chained,
                        chained ? configured.forModel(model) : configured.withoutFallbacks(),
                        timeout, stallTimeout, badge, attemptLabel, trail, limits, inbox, budget);
                if (attempt.budgetExpired()) {
                    // Nothing was launched: the budget ran out before this model could start.
                    budgetExpired = true;
                    break;
                }
                if (attempt.agentCooldown() != null) {
                    // Another task cooled the whole CLI while this one was queued: skip it without recording.
                    agentSkip = attempt.agentCooldown();
                    break;
                }
                if (attempt.modelCooldown() != null) {
                    // Another task cooled this model while this one was queued for the slot.
                    skips.add(spec.id(), model, attempt.modelCooldown(), Instant.now().getEpochSecond(), trail,
                            badge);
                    modelsExhausted = true;
                    continue;
                }
                res = attempt.result();
                lastRecorded = attempt.recorded();
                if (res.failureKind() == FailureKind.CANCELLED) {
                    trail.add(spec.id() + ":cancelled");
                    ui.warn(badge, "执行已取消（线程被中断）");
                    return res.withFailoverTrail(trail);
                }
                if (res.isSuccess()) {
                    break;
                }
                FailureKind fk = res.failureKind();
                boolean limited = fk == FailureKind.RATE_LIMITED || fk == FailureKind.QUOTA_EXHAUSTED;
                if (!(chained && limited)) {
                    // A late interrupt is honoured below, after any CLI-level cooldown is recorded.
                    break;
                }
                // The model cooldown was already published under the worker slot by runWithRetries.
                CooldownEntry cd = attempt.recorded();
                long mins = cd == null ? 1L : Math.max(1L, (cd.untilEpochSec() - cd.triggeredAtEpochSec()) / 60L);
                trail.add(spec.id() + "/" + (model == null ? "default" : model) + ":" + fk.name().toLowerCase());
                modelsExhausted = true;
                if (Thread.currentThread().isInterrupted()) {
                    // The model cooldown is recorded; stop before trying the next model.
                    break;
                }
                if (m + 1 < chain.size()) {
                    ui.warn(badge, "模型 " + (model == null ? "(default)" : model) + " 触发 " + fk
                            + "（模型级冷却约 " + mins + "m）→ 同一 CLI 切换到下一个模型");
                }
            }

            if (budgetExpired) {
                // Prefer the genuine failure of an earlier model of this CLI, then that of an earlier
                // candidate (both already recorded their cooldowns); only synthesize a timeout if
                // nothing ran at all.
                trail.add(spec.id() + ":budget_exhausted");
                ui.error(badge, "交互式时间预算已用尽，停止尝试其余候选");
                ExecutionResult chosen = res != null ? res : lastFailure;
                if (chosen == null) {
                    chosen = new ExecutionResult(spec.id(), spec.vendor(), criteria.phase(), -1, "",
                            "Interactive time budget exhausted before '" + spec.id() + "' could run", 0L,
                            FailureKind.TIMEOUT, 0L, trail);
                }
                return chosen.withFailoverTrail(trail);
            }

            if (agentSkip != null) {
                // Skipping never records or extends a cooldown and never counts as a worker failure.
                long now = Instant.now().getEpochSecond();
                trail.add(spec.id() + ":cooldown");
                lastFailure = new ExecutionResult(
                        spec.id(),
                        spec.vendor(),
                        criteria.phase(),
                        -1,
                        "",
                        "Agent '" + spec.id() + "' is cooling down (" + agentSkip.kind() + ")",
                        0L,
                        agentSkip.kind(),
                        agentSkip.remainingSeconds(now),
                        trail
                );
                String summary = "CLI 已处于熔断冷却 (" + agentSkip.kind() + ")，已跳过";
                if (hasNext) {
                    ui.warn(badge, summary + " → 自动切换至 [" + ranked.get(i + 1).spec().id() + "] 接力执行");
                } else {
                    ui.error(badge, summary + "，已无更多备用 CLI");
                }
                continue;
            }

            if (res == null) {
                // Every model in the chain is cooling down: record a failed result and fall through to the next CLI.
                FailureKind kind = skips.kind != null ? skips.kind : FailureKind.QUOTA_EXHAUSTED;
                long remaining = skips.minRemainingSec == Long.MAX_VALUE ? 0L : skips.minRemainingSec;
                String modelsDesc = skips.labels.isEmpty()
                        ? chain.stream().map(m -> m == null ? "(default)" : m).collect(Collectors.joining(", "))
                        : String.join(", ", skips.labels);
                lastFailure = new ExecutionResult(
                        spec.id(),
                        spec.vendor(),
                        criteria.phase(),
                        -1,
                        "",
                        "All configured models for agent '" + spec.id() + "' are cooling down (" + modelsDesc + ")",
                        0L,
                        kind,
                        remaining,
                        trail
                );
                if (hasNext) {
                    ui.warn(badge, "所有模型均在冷却中 → 自动切换至 [" + ranked.get(i + 1).spec().id() + "] 接力执行");
                } else {
                    ui.error(badge, "所有模型均在冷却中，已无更多备用 CLI");
                }
                continue;
            }

            if (res.isSuccess()) {
                trail.add(spec.id() + ":ok");
                recordWorker(trackWorker, spec.id(), true);
                return res.withFailoverTrail(trail);
            }

            FailureKind fk = res.failureKind();
            if (!(chained && modelsExhausted)) {
                trail.add(spec.id() + ":" + fk.name().toLowerCase());
            }
            lastFailure = res.withFailoverTrail(trail);
            if (!fk.isCooldownEligible()) {
                recordWorker(trackWorker, spec.id(), false);
            }

            if (fk == FailureKind.CANCELLED) {
                // Cancellation is never cooldown-eligible; do not try another candidate.
                ui.warn(badge, "执行已取消，停止后续自动切换");
                break;
            }

            boolean modelUnavailable = fk == FailureKind.MODEL_UNAVAILABLE;
            String modelDetail = modelUnavailable && res.stderr() != null && !res.stderr().isBlank()
                    ? res.stderr().trim() : null;
            boolean modelScopedCooldown = chained && modelsExhausted
                    && (fk == FailureKind.RATE_LIMITED || fk == FailureKind.QUOTA_EXHAUSTED);
            // A genuine provider outage was already recorded under the worker slot (even on a late
            // interrupt), so queued tasks observe the circuit breaker before they launch.
            CooldownEntry cd = modelScopedCooldown ? null : lastRecorded;

            if (Thread.currentThread().isInterrupted()) {
                // Stop the chain after any cooldown above, before announcing or starting a handover.
                ui.warn(badge, "执行已取消，停止后续自动切换");
                break;
            }

            if (modelScopedCooldown) {
                String summary = "触发 " + fk + "，该 CLI 的全部备选模型均已耗尽";
                if (hasNext) {
                    ui.warn(badge, summary + " → 自动切换至 [" + ranked.get(i + 1).spec().id() + "] 接力执行");
                } else {
                    ui.error(badge, summary + "，已无更多备用 CLI");
                }
            } else if (cd != null) {
                long mins = Math.max(1L, (cd.untilEpochSec() - cd.triggeredAtEpochSec()) / 60L);
                String summary = "触发 " + fk;
                if (hasNext) {
                    String nextId = ranked.get(i + 1).spec().id();
                    ui.warn(badge, summary + "（熔断冷却约 " + mins + "m）→ 自动切换至 [" + nextId + "] 接力执行");
                } else {
                    ui.error(badge, summary + "（熔断冷却约 " + mins + "m），已无更多备用 CLI");
                }
            } else if (fk.isFailoverEligible() && hasNext) {
                String nextId = ranked.get(i + 1).spec().id();
                String summary = modelDetail != null ? modelDetail : "执行异常 (" + fk + ", exit=" + res.exitCode() + ")";
                ui.warn(badge, summary + " → 自动切换至 [" + nextId + "] 接力执行");
            } else {
                String summary = modelDetail != null ? modelDetail : "执行失败 (" + fk + ", exit=" + res.exitCode() + ")";
                ui.error(badge, summary);
            }
        }

        return lastFailure;
    }

    /**
     * Outcome of one launch slot: either the executed (or cancelled) result together with the
     * cooldown it published, or the active agent/model cooldown that made it skip the launch.
     */
    private record Attempt(
            ExecutionResult result, CooldownEntry recorded, CooldownEntry agentCooldown, CooldownEntry modelCooldown,
            boolean budgetExpired
    ) {
        static Attempt ran(ExecutionResult result, CooldownEntry recorded) {
            return new Attempt(result, recorded, null, null, false);
        }

        static Attempt skippedAgent(CooldownEntry entry) {
            return new Attempt(null, null, entry, null, false);
        }

        static Attempt skippedModel(CooldownEntry entry) {
            return new Attempt(null, null, null, entry, false);
        }

        /** The interactive budget ran out before anything launched; the caller picks the result. */
        static Attempt expired() {
            return new Attempt(null, null, null, null, true);
        }
    }

    /** Models of one CLI skipped because they were already cooling down. */
    private final class ModelSkips {
        FailureKind kind;
        long minRemainingSec = Long.MAX_VALUE;
        final List<String> labels = new ArrayList<>();

        void add(String agentId, String model, CooldownEntry entry, long now, List<String> trail, String badge) {
            if (kind == null || entry.kind() == FailureKind.QUOTA_EXHAUSTED) {
                kind = entry.kind();
            }
            minRemainingSec = Math.min(minRemainingSec, entry.remainingSeconds(now));
            String label = model == null ? "(default)" : model;
            labels.add(label);
            trail.add(agentId + "/" + (model == null ? "default" : model) + ":model_cooldown");
            ui.step(badge, "模型 " + label + " 仍在冷却中，已跳过");
        }
    }

    private Attempt runWithRetries(
            AgentSpec spec,
            StrengthRouter.RoutingCriteria criteria,
            String prompt,
            Path workingDir,
            boolean allowWrite,
            String model,
            boolean chained,
            ModelOptions options,
            Duration timeout,
            Duration stallTimeout,
            String badge,
            String attemptLabel,
            List<String> trail,
            Map<String, Integer> limits,
            CliRunner.InboxAccess inbox,
            Budget budget
    ) {
        int retries = 0;
        String effectivePrompt = prompt;
        // Genuine transient failure of the previous try; not yet recorded because a retry was planned.
        ExecutionResult lastReal = null;
        while (true) {
            if (Thread.currentThread().isInterrupted()) {
                return Attempt.ran(cancelledResult(spec, criteria.phase(), "execution interrupted", List.of()), null);
            }
            ExecutionResult res;
            CooldownEntry recorded = null;
            boolean retry;
            Semaphore permit = permitFor(limits, spec.id(), criteria.phase(), allowWrite);
            if (permit != null) {
                try {
                    permit.acquire();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return Attempt.ran(cancelledResult(
                            spec, criteria.phase(), "interrupted while waiting for worker slot", List.of()), null);
                }
            }
            try {
                if (lastReal != null && budget != null && budget.exhausted()) {
                    // The retry backoff (or slot wait) consumed the remaining budget: keep the genuine
                    // failure and publish its cooldown under the slot instead of launching again.
                    return Attempt.ran(lastReal, recordCooldown(spec.id(), model, chained, lastReal));
                }
                // Re-check under the slot: a task that held it may have cooled this CLI or model meanwhile.
                long now = Instant.now().getEpochSecond();
                Optional<CooldownEntry> agentCooldown = cooldownStore.activeFor(spec.id(), now);
                if (agentCooldown.isPresent()) {
                    return Attempt.skippedAgent(agentCooldown.get());
                }
                Optional<CooldownEntry> modelCooldown = cooldownStore.activeModelCooldown(spec.id(), model, now);
                if (modelCooldown.isPresent()) {
                    return Attempt.skippedModel(modelCooldown.get());
                }
                if (budget != null && budget.exhausted()) {
                    // Never fabricate a timeout here: return the genuine failure of the previous try,
                    // or let the caller choose an earlier model's or candidate's real result.
                    return lastReal != null
                            ? Attempt.ran(lastReal, recordCooldown(spec.id(), model, chained, lastReal))
                            : Attempt.expired();
                }
                // The handle exists only while the CLI process runs, so queued or finished work never animates.
                try (ConsoleUi.ProgressHandle progress = ui.startProgress(badge, attemptLabel)) {
                    res = runner.executeConfigured(
                            spec,
                            criteria.phase(),
                            effectivePrompt,
                            workingDir,
                            allowWrite,
                            options,
                            clamp(timeout, budget),
                            stallTimeout == null ? null : clamp(stallTimeout, budget),
                            ui.liveLineListener(spec.id(), progress),
                            inbox
                    );
                }
                if (res.failureKind() == FailureKind.CANCELLED || res.isSuccess()) {
                    return Attempt.ran(res, null);
                }
                // A late interrupt keeps the real failure so its cooldown is still recorded,
                // but never triggers another attempt.
                retry = !Thread.currentThread().isInterrupted() && retries < maxTransientRetries && isTransient(res)
                        && (budget == null || (res.failureKind() != FailureKind.TIMEOUT && !budget.exhausted()));
                if (!retry) {
                    // Publish the cooldown before releasing the slot so queued tasks observe it.
                    recorded = recordCooldown(spec.id(), model, chained, res);
                }
            } finally {
                if (permit != null) {
                    permit.release();
                }
            }
            if (!retry) {
                return Attempt.ran(res, recorded);
            }
            lastReal = res;
            retries++;
            trail.add(spec.id() + ":retry" + retries);
            ui.warn(badge, "临时错误 (" + res.failureKind() + ")，同一 CLI 重试 " + retries + "/" + maxTransientRetries);
            if (allowWrite && prompt != null) {
                effectivePrompt = prompt + "\n\n" + RESUME_NOTICE;
            }
            if (!sleepBackoff(retries, budget)) {
                return Attempt.ran(cancelledResult(
                        spec, criteria.phase(), "interrupted during retry backoff", List.of()), null);
            }
        }
    }

    /**
     * Records the cooldown for a classified final failure: model-scoped for a rate limit or quota
     * inside a model chain, otherwise agent-level when the failure kind is cooldown-eligible.
     */
    private CooldownEntry recordCooldown(String agentId, String model, boolean chained, ExecutionResult res) {
        FailureKind fk = res.failureKind();
        if (chained && (fk == FailureKind.RATE_LIMITED || fk == FailureKind.QUOTA_EXHAUSTED)) {
            return cooldownStore.recordModel(agentId, model, fk, res.suggestedCooldownSec(), fk.name());
        }
        if (fk.isCooldownEligible()) {
            return cooldownStore.record(agentId, fk, res.suggestedCooldownSec(), fk.name());
        }
        return null;
    }

    private static ExecutionResult cancelledResult(
            AgentSpec spec, TaskPhase phase, String message, List<String> trail
    ) {
        return new ExecutionResult(
                spec.id(),
                spec.vendor(),
                phase,
                -1,
                "",
                message,
                0L,
                FailureKind.CANCELLED,
                0L,
                trail
        );
    }

    private Semaphore permitFor(Map<String, Integer> limits, String agentId, TaskPhase phase, boolean allowWrite) {
        if (!allowWrite || phase != TaskPhase.CODE || agentId == null || agentId.isBlank() || limits.isEmpty()) {
            return null;
        }
        String key = agentId.trim().toLowerCase(Locale.ROOT);
        Integer limit = limits.get(key);
        if (limit == null) {
            for (Map.Entry<String, Integer> entry : limits.entrySet()) {
                if (entry.getKey() != null && entry.getKey().trim().equalsIgnoreCase(key)) {
                    limit = entry.getValue();
                    break;
                }
            }
        }
        if (limit == null || limit < 1) {
            return null;
        }
        int permits = limit;
        return workerPermits.computeIfAbsent(key + "#" + permits, k -> new Semaphore(permits, true));
    }

    private boolean sleepBackoff(int retry, Budget budget) {
        if (Thread.currentThread().isInterrupted()) {
            return false;
        }
        if (retryBackoffMillis <= 0L) {
            return true;
        }
        try {
            long millis = retryBackoffMillis * retry;
            if (budget != null) {
                millis = Math.min(millis, Math.max(0L, budget.remainingNanos() / 1_000_000L));
            }
            Thread.sleep(millis);
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /**
     * A retry is only justified by a strong signal: a real subprocess timeout/stall (which the
     * classifier reports as {@link FailureKind#TIMEOUT}) or a transport error on stderr. Stdout is
     * model-authored content and can quote error text, so it never triggers a retry.
     */
    static boolean isTransient(ExecutionResult res) {
        FailureKind kind = res.failureKind();
        if (kind == FailureKind.TIMEOUT) {
            return true;
        }
        if (kind != FailureKind.EXECUTION_ERROR) {
            return false;
        }
        String stderr = res.stderr() == null ? "" : res.stderr();
        return TRANSIENT_PATTERN.matcher(stderr).find();
    }

    /**
     * Effective ordered model chain: configured (or agent default) model first, then fallbacks.
     * A {@code null} entry stands for the CLI's own default model.
     */
    static List<String> modelChain(AgentSpec spec, ModelOptions options) {
        LinkedHashSet<String> chain = new LinkedHashSet<>();
        String primary = options.model() != null ? options.model() : spec.defaultModel();
        if (primary != null && primary.isBlank()) {
            primary = null;
        }
        if (primary != null) {
            chain.add(primary);
        }
        chain.addAll(options.fallbackModels());
        List<String> out = new ArrayList<>(chain);
        if (out.isEmpty() || (primary == null && !options.fallbackModels().isEmpty())) {
            out.add(0, null);
        }
        return out;
    }

    private void recordWorker(boolean track, String agentId, boolean success) {
        if (track) {
            failureStore.recordOutcome(agentId, success);
        }
    }

    private static Long envLong(String name, long fallback, long min, long max) {
        String raw = System.getenv(name);
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        try {
            long v = Long.parseLong(raw.trim());
            return Math.max(min, Math.min(max, v));
        } catch (NumberFormatException e) {
            return fallback;
        }
    }
}

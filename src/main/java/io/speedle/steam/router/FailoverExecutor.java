package io.speedle.steam.router;

import io.speedle.steam.agent.CliRunner;
import io.speedle.steam.agent.CooldownStore;
import io.speedle.steam.model.AgentSpec;
import io.speedle.steam.model.CooldownEntry;
import io.speedle.steam.model.ExecutionResult;
import io.speedle.steam.model.FailureKind;
import io.speedle.steam.model.ModelOptions;
import io.speedle.steam.util.ConsoleUi;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Executes a logical phase across ranked CLI candidates with automatic circuit-breaking
 * and seamless failover on 429 rate-limits, quota exhaustion, auth issues, or timeouts.
 */
public final class FailoverExecutor {
    private final StrengthRouter router;
    private final CliRunner runner;
    private final CooldownStore cooldownStore;
    private final ConsoleUi ui;

    public FailoverExecutor(
            StrengthRouter router,
            CliRunner runner,
            CooldownStore cooldownStore,
            ConsoleUi ui
    ) {
        this.router = router;
        this.runner = runner;
        this.cooldownStore = cooldownStore;
        this.ui = ui;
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
        return executeWithFailover(criteria, prompt, workingDir, allowWrite, timeout, null, modelOptionsByAgent);
    }

    public ExecutionResult executeWithFailover(
            StrengthRouter.RoutingCriteria criteria, String prompt, Path workingDir, boolean allowWrite,
            Duration timeout, Duration stallTimeout, Map<String, ModelOptions> modelOptionsByAgent
    ) {
        List<StrengthRouter.ScoredAgent> ranked = router.rankCandidates(criteria);
        if (ranked.isEmpty()) {
            throw new IllegalStateException(
                    "当前没有可用的健康 LLM CLI（请运行 `steam agents` 或 `steam cooldowns --clear` 检查状态）"
            );
        }

        Map<String, ModelOptions> optionsByAgent = modelOptionsByAgent == null ? Map.of() : modelOptionsByAgent;
        List<String> trail = new ArrayList<>();
        ExecutionResult lastFailure = null;

        for (int i = 0; i < ranked.size(); i++) {
            StrengthRouter.ScoredAgent candidate = ranked.get(i);
            AgentSpec spec = candidate.spec();
            String badge = ConsoleUi.formatAgentPhase(spec.id(), criteria.phase());
            ui.step(badge, "路由评分 " + candidate.score() + " (" + candidate.reason() + ")");

            ModelOptions modelOptions = optionsByAgent.getOrDefault(spec.id(), ModelOptions.EMPTY);
            String attempt = ranked.size() > 1 ? "执行中 (候选 " + (i + 1) + "/" + ranked.size() + ")" : "执行中";
            ExecutionResult res;
            // The handle exists only while the CLI process runs, so queued or finished work never animates.
            try (ConsoleUi.ProgressHandle progress = ui.startProgress(badge, attempt)) {
                res = runner.executeConfigured(
                        spec,
                        criteria.phase(),
                        prompt,
                        workingDir,
                        allowWrite,
                        modelOptions,
                        timeout,
                        stallTimeout,
                        ui.liveLineListener(spec.id(), progress)
                );
            }

            if (res.isSuccess()) {
                trail.add(spec.id() + ":ok");
                return res.withFailoverTrail(trail);
            }

            FailureKind fk = res.failureKind();
            trail.add(spec.id() + ":" + fk.name().toLowerCase());
            lastFailure = res.withFailoverTrail(trail);

            if (fk == FailureKind.CANCELLED) {
                // Cancellation is never cooldown-eligible; do not try another candidate.
                ui.warn(badge, "执行已取消，停止后续自动切换");
                break;
            }

            boolean modelUnavailable = fk == FailureKind.MODEL_UNAVAILABLE;
            String modelDetail = modelUnavailable && res.stderr() != null && !res.stderr().isBlank()
                    ? res.stderr().trim() : null;
            CooldownEntry cd = null;
            if (fk.isCooldownEligible()) {
                // Record a genuine provider outage before honouring a late interrupt, so the
                // circuit breaker still trips even when cancellation arrives during teardown.
                cd = cooldownStore.record(
                        spec.id(),
                        fk,
                        res.suggestedCooldownSec(),
                        fk.name()
                );
            }

            if (Thread.currentThread().isInterrupted()) {
                // Stop the chain after any cooldown above, before announcing or starting a handover.
                ui.warn(badge, "执行已取消，停止后续自动切换");
                break;
            }

            if (cd != null) {
                long mins = Math.max(1L, (cd.untilEpochSec() - cd.triggeredAtEpochSec()) / 60L);
                String summary = "触发 " + fk;
                if (i + 1 < ranked.size()) {
                    String nextId = ranked.get(i + 1).spec().id();
                    ui.warn(badge, summary + "（熔断冷却约 " + mins + "m）→ 自动切换至 [" + nextId + "] 接力执行");
                } else {
                    ui.error(badge, summary + "（熔断冷却约 " + mins + "m），已无更多备用 CLI");
                }
            } else if (fk.isFailoverEligible() && i + 1 < ranked.size()) {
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
}

package io.speedle.steam.router;

import io.speedle.steam.agent.CliRunner;
import io.speedle.steam.agent.CooldownStore;
import io.speedle.steam.model.AgentSpec;
import io.speedle.steam.model.CooldownEntry;
import io.speedle.steam.model.ExecutionResult;
import io.speedle.steam.model.FailureKind;
import io.speedle.steam.util.ConsoleUi;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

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
        List<StrengthRouter.ScoredAgent> ranked = router.rankCandidates(criteria);
        if (ranked.isEmpty()) {
            throw new IllegalStateException(
                    "当前没有可用的健康 LLM CLI（请运行 `steam agents` 或 `steam cooldowns --clear` 检查状态）"
            );
        }

        List<String> trail = new ArrayList<>();
        ExecutionResult lastFailure = null;

        for (int i = 0; i < ranked.size(); i++) {
            StrengthRouter.ScoredAgent candidate = ranked.get(i);
            AgentSpec spec = candidate.spec();
            ui.step(spec.id() + ":" + criteria.phase().name().toLowerCase(),
                    "路由评分 " + candidate.score() + " (" + candidate.reason() + ")");

            ExecutionResult res = runner.execute(
                    spec,
                    criteria.phase(),
                    prompt,
                    workingDir,
                    allowWrite,
                    null,
                    timeout,
                    ui.isVerbose() ? ui::detail : null
            );

            if (res.isSuccess()) {
                trail.add(spec.id() + ":ok");
                return res.withFailoverTrail(trail);
            }

            FailureKind fk = res.failureKind();
            trail.add(spec.id() + ":" + fk.name().toLowerCase());
            lastFailure = res.withFailoverTrail(trail);

            if (fk.isCooldownEligible()) {
                CooldownEntry cd = cooldownStore.record(
                        spec.id(),
                        fk,
                        res.suggestedCooldownSec(),
                        fk.name()
                );
                long mins = Math.max(1L, (cd.untilEpochSec() - cd.triggeredAtEpochSec()) / 60L);
                if (i + 1 < ranked.size()) {
                    String nextId = ranked.get(i + 1).spec().id();
                    ui.warn(spec.id(), "触发 " + fk + "（熔断冷却约 " + mins + "m）→ 自动切换至 [" + nextId + "] 接力执行");
                } else {
                    ui.error(spec.id(), "触发 " + fk + "（熔断冷却约 " + mins + "m），已无更多备用 CLI");
                }
            } else if (fk.isFailoverEligible() && i + 1 < ranked.size()) {
                String nextId = ranked.get(i + 1).spec().id();
                ui.warn(spec.id(), "执行异常 (" + fk + ", exit=" + res.exitCode() + ") → 自动切换至 [" + nextId + "] 接力执行");
            } else {
                ui.error(spec.id(), "执行失败 (" + fk + ", exit=" + res.exitCode() + ")");
            }
        }

        return lastFailure;
    }
}

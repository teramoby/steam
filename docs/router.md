# Router and failover

Two classes choose which agent CLI runs a phase and what happens when it fails. `StrengthRouter` ranks the healthy agents. `FailoverExecutor` runs the phase down that ranking. Agent definitions and failure kinds are described in [agents.md](agents.md).

## Ranking (`StrengthRouter`)

`rankCandidates(RoutingCriteria)` drops agents that are disabled, not installed or in a cooldown, and agents outside `allowedAgentIds` when that set is non-empty. Each remaining agent gets a score, and the list is sorted by score, highest first.

| Component | Points |
| --- | --- |
| Phase strength from the agent's spec | 0 to 100 |
| `preferredAgentId` match (for example `--prefer`) | +500 |
| Preference chain, by position `i` | `max(100, 5000 - 500 * i)` |
| Each specialty keyword found in the task hint (case-insensitive) | +8 |
| `REVIEW` or `JUDGE`, agent differs from the author | +30 |
| `REVIEW` or `JUDGE`, vendor differs from the author's vendor | +20 |

`RoutingCriteria` carries `phase`, `taskHint`, `allowedAgentIds`, `preferredAgentId`, `excludeAuthorAgentId`, `excludeAuthorVendor` and `preferenceChain`. The 500-point steps of the chain are larger than typical strength and specialty differences, so failover follows the configured order. The score and its reasons appear in the step line for each attempt, for example `agy:plan: 路由评分 5094 (plan=94, preference-chain)`.

## Failover (`FailoverExecutor`)

`executeWithFailover` ranks the candidates and tries them in order. It throws an `IllegalStateException` that suggests `steam agents` or `steam cooldowns --clear` when no agent is healthy.

1. The agent runs with its configured model and effort. Each agent uses its own options, so a failover target applies its own settings.
2. On success, the result is returned with a trail such as `[agy:rate_limited, claude:ok]`.
3. On failure, the output is classified. A cooldown-eligible kind (`RATE_LIMITED`, `QUOTA_EXHAUSTED`, `AUTH_REQUIRED`, `UNAVAILABLE`) is written to `CooldownStore`, and a warning names the next agent. A failover-eligible kind without a cooldown (`TIMEOUT`, `EXECUTION_ERROR`, `MODEL_UNAVAILABLE`) moves on to the next agent without a cooldown. A `CANCELLED` result or an interrupted calling thread stops the failover chain without attempting further candidates (after recording any genuine provider cooldown already returned).
4. When the candidates are exhausted, the last failure is returned.

## Role routing in `OrchestratorEngine`

**Coordinator phases** (`PLAN`, `EXPLORE`, and `REVIEW` and `JUDGE` when a coordinator is configured). The chain is the configured coordinator followed by `backupCoordinators`, and it becomes the preference chain. When at least one backup is configured, the allowed set is limited to the chain, so a Worker cannot take over as Coordinator. With `auto` or no backups, any healthy agent can be chosen.

**Workers** (`CODE`). The pool is the `--workers` list or `workers` in `team.json`. When it is empty, every healthy agent is eligible. For each task, the preferred Worker is chosen in this order:

1. The `--prefer` agent, if it is in the pool.
2. The only agent of a one-agent pool.
3. The task's `assignedWorker`, if it is in the pool and healthy.
4. Healthy candidates in rotation by task index, to spread parallel tasks.

The failover chain for a task is the preferred Worker followed by the pool in its listed order. Agents that are not in a non-empty pool are not used for `CODE`.

**Review.** If a coordinator is configured and did not write the code, it is the preferred reviewer. Otherwise the author's ID and vendor are excluded through the +30 and +20 bonuses, which favor an agent from a different vendor. `--no-review` skips review. A review tool failure does not block the change; Steam logs a warning and continues.

**Parallel waves.** Ready tasks are grouped so that tasks running together declare non-overlapping `targetFiles`, up to `--max-parallel` (default 3). A task without declared files runs alone. Approved branches are merged one at a time.

**Race.** `steam race --top N` ranks agents for `CODE`, runs at least two of them (`max(2, N)`, limited by how many are healthy) in separate worktrees and asks a judge for a verdict `{winner, rationale, scores}`. With an explicit coordinator, the judge is chosen from the coordinator chain. Otherwise the highest-scoring healthy `JUDGE` agent is chosen, preferring one that differs from the contestants. The winner's branch is merged.

## Intake routing

Intake is not part of the router. With `DEEPSEEK_API_KEY` set, natural-language turns in the REPL are first classified by `IntakeAgent`, which calls DeepSeek directly and never goes through `StrengthRouter`, failover or cooldowns. A validated `PLAN` asks for confirmation before the Coordinator flow above; `/run` uses that confirmation path without calling DeepSeek on the slash command or on plain yes/no; `/ask`, `/direct` and `/plan` bypass the immediate intake call. An explicit confirmation follow-up question is classified through intake with the current pending goal as per-call context. One-shot CLI commands do not use intake. Without the key, REPL input goes straight to `OrchestratorEngine.run`, which sends pure questions to an `EXPLORE` agent and everything else to planning. See [architecture.md](architecture.md#conversational-intake).

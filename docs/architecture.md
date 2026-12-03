# Steam architecture

Steam (`steam`, alias `st`) is a Java 21 command-line orchestrator. It drives coding-agent CLIs that are already installed on the machine (`claude`, `codex`, `cursor-agent`, `kiro-cli`, `agy`, `gemini`, `dsh`, plus custom ones) as a Coordinator-Worker team. It uses Picocli for the CLI, JLine for the REPL and virtual threads for subprocess I/O and parallel tasks.

## Relationship to Speedle

Steam's Maven coordinates (`io.speedle:steam-cli`), Java packages (`io.speedle.steam`) and product website (`steam.speedle.io`) use the Speedle name. The source is the `teramoby/steam` repository. This checkout has no dependency on other Speedle components and does not call any Speedle service. The only network call Steam makes itself is the optional DeepSeek intake request. All other model access goes through the local agent CLIs.

## Roles

- **Coordinator** runs the `PLAN`, `EXPLORE`, `REVIEW` and `JUDGE` phases. It splits a goal into tasks, names an `assignedWorker` for each and reviews worker diffs. Backup coordinators take over on rate limits, quota exhaustion, timeouts or authentication failures.
- **Workers** run the `CODE` phase inside isolated Git worktrees.
- **Intake** is an optional first step for natural-language turns in the REPL only. See [Conversational intake](#conversational-intake).

Team configuration precedence: CLI flags, then `<repo>/.steam/team.json`, then `$XDG_CONFIG_HOME/steam/team.json` (default `~/.config/steam/team.json`), then `auto`. Options such as `model` and `effort` are kept per agent and per role (`coordinatorOptions`, `workerOptions`).

Shared engineering rules are optional Markdown files loaded by `PromptRulesLoader`: `$XDG_CONFIG_HOME/steam/rules.md` (default `~/.config/steam/rules.md`) then `<repo>/.steam/rules.md`. Config-home resolution prefers the optional JVM property `steam.config.home` (tests / advanced override), then `XDG_CONFIG_HOME`, then `~/.config`. Global rules are assembled first and project rules follow. `OrchestratorEngine` snapshots rules once per `run` / `reviewCurrentChanges` / `race` and injects them into `CODE` and `REVIEW` prompts under `SHARED PROJECT & GLOBAL RULES:` with explicit advisory framing before Steam's JSON/role contract. For `steam review`, if `.steam/rules.md` (or its symlink target) is dirty in the reviewed diff, the workspace file is ignored and project rules are taken from the trusted `baseRef` blob, or from `HEAD^` when the clean-worktree path falls back to reviewing `HEAD` itself (never from the reviewed `HEAD` blob; omitted when absent) so the revision under review cannot steer its own verdict. Rules are passed as an explicit per-call snapshot through CODE/REVIEW prompt builders rather than mutable engine fields. A total character bound (default 16,000) truncates with an explicit `...[truncated]` marker; fence markers inside rule bodies are neutralized. Rule files are read literally — environment variables are not expanded; malformed UTF-8 is replaced rather than skipped. Global rules may follow symlinks; project rules always resolve `toRealPath()` and must stay inside the workspace real path (symlinked `.steam` parents that escape are ignored). `steam rules` and the REPL `/rules` command show the active sources and sanitize paths plus control sequences for terminal display.

## Packages

| Package | Contents |
| --- | --- |
| `cli` | `SteamCommand` (Picocli root) with subcommands `agents` (alias `doctor`), `run`, `ask`, `plan`, `review`, `race`, `team`, `queue`, `rules`, `tell`, `inbox`, `cooldowns`, `repl` and `completion`. One-shot CLI commands do not call DeepSeek intake. |
| `repl` | `SteamRepl`, the interactive shell with slash commands such as `/team`, `/coordinator`, `/workers`, `/rules`, `/ask`, `/plan`, `/run`, `/direct`, `/race`, `/review`, `/tell`, `/inbox`, `/clear` and `/quit`. Conversation context stays in the current process; Steam does not write a global user transcript across workspaces. |
| `orchestrator` | `OrchestratorEngine`: planning, DAG wave execution, review rounds, merging and racing. `TaskInboxStore`: directive publishing and acknowledgment tracking. |
| `router` | `StrengthRouter` ranks agents. `FailoverExecutor` runs a phase along the ranked list. See [router.md](router.md). |
| `agent` | `AgentRegistry`, `BuiltInAgents`, `CliRunner`, `FailureClassifier`, `CooldownStore`, `TeamConfigStore`, `PromptRulesLoader`, and the intake classes `IntakeAgent` and `DeepSeekClient`. See [agents.md](agents.md). |
| `git` | `WorktreeManager`: worktrees, commits, diffs and merges. |
| `merge` | `MergeQueueStore`, `MergeTrainExecutor`, and `MergeChecksConfig`: persistent queue state, serial integration, and queue-head check configuration. |
| `history` | `RunHistoryStore` appends run records to `<repo>/.steam/history.jsonl`. |
| `util` | `RagExtractor`, `JsonExtractor`, `ConsoleUi`, `TaskInboxText`. |

## Conversational intake

When the environment variable `DEEPSEEK_API_KEY` is set and not blank, natural-language input in the REPL is first sent to DeepSeek. One-shot commands such as `steam "<goal>"` are unchanged. The reply is either:

- `CHAT`: the reply is shown and the turn ends. No agent CLI is started.
- `PLAN`: after the response is validated, Steam shows the goal, asks for confirmation, and only then passes `planGoal` to `OrchestratorEngine` for planning and execution.

`PLAN` is meant only for a clear request to start work. Questions, requests for options and ambiguous input stay `CHAT`. In the REPL, `/ask`, `/direct` and `/plan` bypass the immediate intake call; `/run <goal>` skips DeepSeek and uses the same confirmation before the Coordinator. Plain yes/no at confirmation still bypasses DeepSeek. An explicitly asked follow-up question at confirmation sends the current pending goal plus that question to DeepSeek as per-call context; work still starts only after an explicit yes. Slash commands are not a permanently private channel: later natural-language turns may include prior recorded session replies as context. Every ordinary REPL turn prints and flushes a short receipt, with or without a key. Streaming the DeepSeek reply text requires a key; without one, planning uses the existing routing.

Without a key, no DeepSeek request is made. The REPL sends the input straight to `OrchestratorEngine.run`, which first checks whether the input is a pure question (`isLikelyPureQuestion`, a keyword heuristic). A pure question goes to the best `EXPLORE` agent. Anything else is planned and executed.

### What is sent to DeepSeek

Each intake request contains the system prompt (including local docs context), earlier turns from the current REPL conversation and the latest user message. Earlier chat is capped at about 24,000 characters; the latest instruction is always retained in full. `RagExtractor` reads the Markdown files (`*.md`) under the workspace's `docs/` directory when the intake agent is created. It sorts them by path, includes at most 32,000 characters and appends them to the system prompt. Source files, `README` files outside `docs/`, `.steam/` files and environment variables are not read for intake. Steam does not add a global, cross-workspace persistent user transcript. The API key is sent only in the `Authorization` header to `https://api.deepseek.com/chat/completions`.

DeepSeek requests use JSON mode with thinking disabled. The response must be one JSON object `{"action","reply","planGoal"}`. If the object does not match, Steam makes one correction request, and after a second invalid response it returns a `CHAT` turn that points the user to `/run <goal>`. Transport errors (HTTP errors, timeouts) are not retried and do not change the conversation.

### Streaming

`IntakeAgent.converse(message, priorHistory, onReplyDelta)` requests a streamed completion and passes only the decoded text of the `reply` property to the callback while it arrives. The action and plan goal are never passed on. Confirmation follow-ups use `converse(message, priorHistory, currentPendingGoal, onReplyDelta)` so the pending goal is ephemeral per-call context and is not written into committed intake history by itself. The returned turn is decided only from the complete, validated response, so no plan is started from partial output. A stream that stalls for 30 seconds, runs longer than 180 seconds or closes early fails the turn. The other `converse` overloads buffer the whole response.

## Plan execution

1. `OrchestratorEngine.plan` asks the Coordinator for a JSON `TaskPlan` (`mode`, `summary`, `tasks` with `id`, `dependsOn`, `targetFiles`, `assignedWorker`). The prompt includes a compact file listing of up to 150 entries.
2. Tasks run in dependency waves. Within a wave, only tasks with disjoint declared `targetFiles` run together, up to `--max-parallel` (default 3), on virtual threads.
3. Each task gets a worktree under `<git-common-dir>/steam-worktrees/` on branch `steam/<run>/<task>`. A Worker codes there, its changes are committed, and a reviewer examines the diff against the task's acceptance criteria. Worker (`CODE`) and reviewer (`REVIEW`) prompts include any configured shared rules from `PromptRulesLoader`.
4. A `REVISE` verdict sends the issues back to the Worker. The default is 2 review rounds (`--max-rounds`). An `APPROVE` verdict allows the branch to be merged into the current branch. If the rounds run out, the branch stays for manual inspection.
5. `steam race` runs the top N agents on the same goal in separate worktrees. A judge picks a winner, and the winning branch is merged.

### Mid-run task inbox

Executable DAG runs publish their ID in `<workspace>/.steam/runs/latest-run.txt` once task IDs are available. From another terminal in the same workspace, `steam tell <taskId> <message>` adds a numbered directive, and `steam inbox [taskId]` shows directives, acknowledgments and pending counts. Both accept `--run <runId>` and `--json`; `/tell` and `/inbox` use the latest run in the REPL. `steam race` does not use task inboxes.

The task inbox is `<runId>/<taskId>.inbox.md` under `.steam/runs/`. Steam registers task inboxes before execution and rejects unknown runs or tasks. A JVM mutex and file lock serialize writes with the final pending check and branch merge, and atomic replacement lets readers see only whole snapshots. Workers check the file at task, commit and finish checkpoints. Newer directives override earlier task requirements, not worker guardrails. Workers write `ACK <seq> <ackSecret> <token> <UTC-ISO> <summary>` in `<taskId>.inbox-ack.md`, where `<token>` is copied from the directive and `<ackSecret>` is a per-task credential derived from the per-run key. Steam shows the `ackSecret` only in that task's CODE worker prompt and never writes it to the inbox mirror, so a sibling worker that reads another task's inbox cannot forge its ACKs. Steam ignores stdout ACKs; if a sandbox blocks writing the file, the directive stays pending. Steam schedules bounded follow-up rounds without interrupting a running worker. Unresolved directives block integration, and tasks with directives require independent review even if there is no diff. The run summary reports ACK and pending counts.

With `--no-worktree`, any mid-run directive causes the task to fail closed rather than count unreviewed changes as complete.

Steam signs directives with a per-run HMAC-SHA256 key and records them in an authoritative ledger before updating the workspace mirror. The key, ledger and task locks live outside the workspace in `$XDG_CONFIG_HOME/steam/inbox-keys/` (default `~/.config/steam/inbox-keys/`), with owner-only permissions on POSIX. Steam regenerates a missing or edited mirror from the ledger (`steam inbox`, `steam tell`). Editing or deleting the mirror cannot remove a directive from the ACK or review checks. Only authenticated directives reach the reviewer, as supplemental scope notes that cannot override acceptance criteria or the review contract. New directives invalidate an in-flight verdict. Steam removes the signing key and ledger when the run ends, so use `steam inbox` during execution and the run summary afterward. If inbox initialization fails, Steam warns and continues the DAG without an inbox. Worktrees and same-user file permissions are not a sandbox; a worker that can access the trusted directory or invoke the coordinator CLI must be isolated separately.

## Serial merge queue

`io.speedle.steam.merge` is a local, opt-in integration path for already-reviewed branches. `.steam/merge-queue.json` preserves arrival order; a separate file lock serializes queue operations across processes in the same checkout. A run holds that lock from selection until the item is removed or held, so checks execute only at the queue head.

The train pins the reviewed source and target SHAs and merges the target into a temporary worktree. It requires the same stable patch ID before and after a refresh and then runs the integration checkout's `.steam/checks.json` as direct argv commands with bounded diagnostics and timeouts. The result records refresh equivalence and the exact verified SHA. Integration fast-forwards the checked-out target (or compare-and-swaps its ref when not checked out); a target that moves during checks is held rather than merged without verification. The reviewed source branch is not updated.

## Safety notes

Agent CLIs run non-interactively, and Workers need write access. Worktrees isolate local files only. They do not stop a command that touches a remote, such as `git push`. Run Steam only in repositories and with credentials that you trust it to use. Steam sets `GIT_TERMINAL_PROMPT=0` and `NO_COLOR=1` for child processes and removes `CLAUDECODE` so that Claude Code can be started from inside another Claude Code session. Agent execution, version probes, git subprocesses and terminal size probing omit `DEEPSEEK_API_KEY` from the child environment, while the parent process retains it for intake. Workers backed by DeepSeek need their own independently scoped configuration.

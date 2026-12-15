# steam — Multi-LLM CLI Orchestrator

**English** | [简体中文](README.md)

[steam](https://github.com/teramoby/steam) is a multi-LLM CLI orchestrator built with **Java 21, Picocli and Virtual Threads**. It organizes locally installed coding agents into a **Coordinator-Worker** virtual team.

Product website: [Steam Beta](https://steam.speedle.io/) · [中文介绍](https://steam.speedle.io/zh/)

The **Coordinator** (`claude`, `agy`, `kiro`, `codex`, `cursor`, or `auto`) handles `PLAN`, `EXPLORE`, `REVIEW` and `JUDGE`: it breaks down a goal, optionally marks `requiresDesign`, selects an `assignedWorker` for each task, and reviews design proposals plus worker diffs. **Workers** perform read-only `DESIGN` (when gated) and `CODE` in isolated Git worktrees. If the primary coordinator encounters **HTTP 429, `RESOURCE_EXHAUSTED`, an exhausted quota, a timeout or an authentication failure**, Steam follows the coordinator failover chain to a healthy alternative.

Steam discovers and invokes local installations of `claude`, `codex`, `cursor` (the official standalone `cursor-agent` binary), `kiro-cli`, `agy`, `gemini`, `dsh`, Grok Build (`grok`), OpenCode (`opencode`), and custom CLIs registered in `~/.config/steam/agents.json`.

## Coordinator-Worker

| Role | Stages | Responsibilities |
| --- | --- | --- |
| Coordinator | `PLAN` `EXPLORE` `REVIEW` `JUDGE` | Split work by agent strengths, select an `assignedWorker` / `requiresDesign`, and review designs plus worker diffs. A backup coordinator can take over after a rate limit. |
| Worker | `DESIGN` `CODE` | For complex tasks, propose a read-only design first; after approval, implement in isolated Git worktrees. If the selected worker is rate-limited, fail over within the worker pool. |

Configuration precedence: **CLI flags** (`--coordinator` / `--workers` / `--coordinator-model` / `--coordinator-effort` / `--worker-model` / `--worker-effort`) > **project configuration** (`<repo>/.steam/team.json`) > **user configuration** (`$XDG_CONFIG_HOME/steam/team.json`, defaulting to `~/.config/steam/team.json`) > **`auto`**.

```json
{
  "coordinator": "agy",
  "backupCoordinators": ["claude", "codex"],
  "workers": ["kiro", "cursor", "codex"],
  "maxParallelWorkers": 3,
  "coordinatorOptions": {
    "agy": { "model": "<agy-model>" },
    "codex": { "model": "<codex-coordinator-model>", "effort": "high" }
  },
  "workerOptions": {
    "kiro": { "model": "claude-haiku-5.5", "effort": "low" },
    "codex": { "model": "<codex-worker-model>", "effort": "medium" }
  }
}
```
### Saving the team from the REPL

In the interactive session, `/coordinator <id|auto>` and `/workers <id,...|auto>` save the change to the project's `.steam/team.json` and the next launch restores it without any prompt. Unknown agent ids are rejected. If the write fails, an error is shown and the current session team stays unchanged. Only the edited field is written: backups, `maxParallelWorkers`, `workerLimits` and per-role model/effort stay as saved, and one-shot flags (such as `--workers` or `--worker-model`) are never persisted. When the project has no `team.json`, the new file starts from the user-level roster and concurrency settings (including `workerLimits`); model/effort maps are not copied and keep inheriting from the user level. `steam team` follows the same rule, so changing only a worker setting does not reset an inherited roster. Use `steam team --global` for user-wide defaults.


### Per-role Model and Effort Options

- **Saved flags (`steam team`)**: Repeatable `--coordinator-model AGENT=VALUE`, `--coordinator-effort AGENT=VALUE`, `--worker-model AGENT=VALUE`, and `--worker-effort AGENT=VALUE` flags persist into `team.json`. Arguments are validated before writing so invalid options leave existing configuration files untouched.
- **One-shot flags (other commands)**: The same four flags on `steam`, `steam run`, `steam plan`, `steam review`, `steam race`, `steam ask`, and `steam repl` apply only to that invocation without modifying `team.json`.
- **Per-field merge**: Options merge per field across user `team.json`, project `team.json`, and one-shot CLI flags (for example, if project `team.json` sets only `codex` `model`, `effort` is inherited from user `team.json`; a one-shot CLI override wins for that field).
- **Distinct roles for the same agent**: A single agent (such as `codex`) can have independent `coordinatorOptions` and `workerOptions`.
- **Unconfigured defaults**: If effective `model` is unspecified, it falls back to the agent's declared `defaultModel` when present, then to the underlying CLI's own default; unspecified `effort` uses the underlying CLI default.
- **`auto` and failover**: Options are keyed by the **actual canonical agent ID** that runs (such as `agy`, `codex`, `kiro`, or `cursor`), never `auto`. This applies when `coordinator` is `auto`, when a backup coordinator takes over after failover (`coordinatorOptions`), and when worker failover selects another worker from the pool (`workerOptions`).

Adapter model and effort support is summarized below. Available models and effort levels depend on your account and provider.

| Adapter | Model | Effort | Notes |
| --- | --- | --- | --- |
| Kiro / AGY / Claude | `--model` | `--effort` (`low`, `medium`, `high`, `xhigh`, `max`) | `kiro` targets Kiro CLI v3.8.1. Run `kiro-cli chat --list-models` to inspect your local account |
| Codex | `exec -m` | `-c model_reasoning_effort` | Supported levels depend on provider |
| Cursor | `--model` | `MODEL[effort=LEVEL]` | Requires an effective model from role options or `AgentSpec.defaultModel` |
| DSH | `provider/model` | Process-scoped `--patch` | Requires `provider/model` (e.g., `deepseek-official/deepseek-flash`), leaves user config untouched, requires an effective model |
| Gemini | `--model` | Not supported | Model flag only |
| Grok Build | `--model` | Not supported | Omit the model to use Grok Build's default |
| OpenCode | `run -m provider/model` | Not supported | Omit the model to use OpenCode's configuration |

To select the two workers and configure an OpenCode model, run
`steam team --set-workers grok,opencode --worker-model 'opencode=provider/model'`
with a model available in your OpenCode installation. Configure sign-in in each CLI;
for OpenCode's OpenAI environment authentication, use an explicit `openai/<model>` and
supply `OPENAI_API_KEY` through the environment, not in `team.json`.

Custom `AgentSpec` definitions may declare an optional `effort` object (such as `{"syntax":"FLAG","flag":"--effort","values":["low","high"]}`). Existing specs without `effort` keep their previous defaults.

Aliases (`kiro-cli` -> `kiro`, `cursor-agent` / `cursor-cli` -> `cursor`, `claude-code` -> `claude`) canonicalize to the same agent ID. Duplicate fields for the same canonical ID within one layer are rejected.

### Concurrency caps, model fallback chains and failure demotion

- **Per-worker caps**: `steam team --worker-limit AGENT=N` (repeatable, `N >= 1`) saves `workerLimits` in `team.json`. A wave never runs more than `N` tasks on that worker, nor more than `maxParallelWorkers` in total.
- **Model fallback chains**: set `fallbackModels` under `workerOptions` / `coordinatorOptions`, or pass `--worker-fallback-models AGENT=M1,M2` / `--coordinator-fallback-models AGENT=M1,M2`. On a rate limit or quota error, steam cools down that `(agent, model)` pair and tries the next model on the same CLI. It fails over to another CLI only when every model is exhausted.
- **Transient retry**: timeouts and network errors are retried up to twice on the same agent and model. In `CODE`, the retry prompt tells the worker to check `git status` and `git log` and continue from the existing worktree. Auth, invalid-model, rate-limit and quota errors are never retried on the same model.
- **Failure demotion**: 3 failed `CODE` runs within an agent's last 5 are persisted in `worker-failures.json` and demote that worker for 10 minutes (`STEAM_WORKER_FAILURE_WINDOW`, `STEAM_WORKER_FAILURE_THRESHOLD`, `STEAM_WORKER_DEMOTION_SECONDS`). Demoted workers are used last. `steam team` shows active demotions.
- **Interactive ask budget**: all read-only EXPLORE asks (`steam ask`, `/ask`, and pure questions that `steam "<question>"` or `steam run` auto-route to the read-only answer path) stop trying further candidates once a total budget is spent (default twice `--timeout`; override with `STEAM_INTERACTIVE_BUDGET_SECONDS`, in seconds). `--timeout` limits a single CLI attempt, while this budget limits the whole ask. A timed-out CLI is not retried in place; the next candidate runs instead. If a retry backoff uses up the budget, the last real failure is returned, not a synthetic timeout. It is approximate, not a hard wall-clock limit: each attempt has a 1 second minimum, killed processes may take a few seconds to exit, and draining their output can add a little more.

## Conversational Intake (optional DeepSeek)

If `DEEPSEEK_API_KEY` is set, **only natural-language turns in the REPL** are sent to DeepSeek first. One-shot commands such as `steam "<goal>"` are unchanged and do not use intake. The reply is either `CHAT` (shown, then the turn ends) or `PLAN` (after validation, Steam asks for confirmation, then hands a self-contained goal to the Coordinator). Questions, requests for options and ambiguous input stay `CHAT`. `/ask`, `/direct` and `/plan` bypass the immediate intake call; `/run <goal>` also skips DeepSeek and goes straight to the same confirmation and Coordinator handoff. Plain yes/no at that prompt still bypasses DeepSeek. An explicitly asked follow-up question at confirmation (for example after `/run`) is sent to DeepSeek together with the current pending goal as per-call context, so the model can answer or revise without starting work; Workers still run only after an explicit yes. Every normal natural-language turn prints and flushes a short receipt immediately; only with a key set does the REPL then stream the reply text as it arrives. No plan starts and no Worker runs until the complete response has been validated and (for `PLAN` or `/run`) confirmed.

**Set the key locally, never in a chat or a repository file.** On macOS zsh (and bash), this hides the key and does not write it into shell history (paste your own key; do not use a sample value):

```sh
printf 'DEEPSEEK_API_KEY (hidden): '
read -rs DEEPSEEK_API_KEY
printf '\n'
export DEEPSEEK_API_KEY
steam
```

**Child processes do not receive the key.** Steam removes `DEEPSEEK_API_KEY` and Steam's reserved inbox credentials (`STEAM_INBOX_OPERATOR_TOKEN`, `STEAM_INBOX_ACK_SECRET`), and only those variables, from the environment of every process it starts that can run an agent or repository code: coordinator and worker CLIs, agent version probes and Git. Other variables, including provider settings, are passed on unchanged. If an agent CLI itself uses DeepSeek (for example `dsh` with a `deepseek-official/...` model), it needs its own login or provider configuration, such as its own config file or a differently named variable. It will not pick the intake key up from Steam's environment.


To keep it across sessions, put the `export` in a startup file that only you can read (for example `chmod 600`), or use your operating system's secret store. Do not paste the key into a conversation with Steam or any assistant, and do not commit it.

**What is sent to DeepSeek** (`https://api.deepseek.com/chat/completions`, over HTTPS):

- the intake system prompt, earlier turns from the current REPL conversation, and your latest message (the latest instruction is kept in full; earlier chat is capped at about 24,000 characters);
- the contents of the Markdown files (`*.md`) under the workspace's `docs/` directory, up to 32,000 characters in path order.

Steam does not add a global, cross-workspace persistent user transcript. Source files, other files outside `docs/`, `.steam/` and environment variables are not included. The key itself is sent only as the `Authorization` header. Slash commands bypass the immediate intake call, but they are not a private channel forever: later natural-language turns can include prior recorded session replies (for example from `/ask` or a completed run) as context, and an explicit confirmation follow-up question sends the pending goal plus that question to DeepSeek. Anything you type into an intake turn is sent to DeepSeek; prefer slash commands when you want to skip the immediate call, and avoid confirmation questions that quote secrets.

**Without a key** nothing is sent to DeepSeek; normal input still prints the receipt first, then follows the previous routing straight to the orchestrator, where a pure question is answered by an exploration agent and anything else is planned and executed. A blank key counts as unset. If DeepSeek is unreachable or returns an error, the turn shows a short failure message and is not recorded, and you can retry or use `/run <goal>`.

Details: [architecture](docs/architecture.md), [agents](docs/agents.md), [router](docs/router.md).

## Worker isolation

Workers (the `CODE` and read-only `DESIGN` phases) do not inherit host credentials such as `GH_TOKEN`, `AWS_*`, `NPM_TOKEN` or `SSH_AUTH_SOCK`, and run under a deny list for destructive Git/GitHub actions, nested agent CLIs and edits to host configuration files. `DESIGN` still uses `readOnlyArgs` so the worker cannot edit files, while the same credential scrub and deny/guardrails apply. `DEEPSEEK_API_KEY`, `STEAM_INBOX_OPERATOR_TOKEN` and `STEAM_INBOX_ACK_SECRET` are removed for every child process (the owning task's CODE worker receives only the ACK capability Steam sets for it). Each built-in CLI keeps its own authentication variables (`claude` also keeps `AWS_*` when `CLAUDE_CODE_USE_BEDROCK` is truthy and `GOOGLE_APPLICATION_CREDENTIALS` when `CLAUDE_CODE_USE_VERTEX` is truthy; `gemini` and `agy` keep `GOOGLE_APPLICATION_CREDENTIALS` and `GOOGLE_CLOUD_QUOTA_PROJECT` only when `GOOGLE_GENAI_USE_VERTEXAI` is truthy); add more with `passEnv` in `agents.json` or `STEAM_PASS_ENV=NAME,PREFIX_*`, or set `"envScrub": "OFF"` for one agent. Native deny arguments are used for `claude`, `agy` and `gemini`, the sandbox for `codex`, and prompt guardrails for the rest. The project-level `.steam/agents.json` can only add deny rules; its `envScrub`, `passEnv` and empty deny lists are ignored. For built-in agent ids, the project file also cannot change the executable, argument templates or strengths. Shell commands that read their own stored credentials (for example `gh`) are covered only as far as the listed prefixes go. Shell reads of credential directories (`cat ~/.ssh*` and similar) are denied on a best-effort basis for `claude`, `agy` and `gemini` (other agents receive only the prompt guardrail, and `codex` relies on its sandbox for writes); quoting or `$HOME` spellings can evade them. These are defence in depth, not a security boundary. `steam agents` shows each agent's isolation posture. See [docs/agents.md](docs/agents.md#isolation).

## Features

1. **Automatic CLI discovery (`steam agents` / `steam doctor`)**
   - Inspect installed CLIs, versions and their `PLAN`, `DESIGN`, `CODE`, `REVIEW`, `EXPLORE` and `JUDGE` capability scores. Use `--probe` to test capabilities concurrently. The built-in `cursor` agent invokes the official standalone `cursor-agent` CLI and also searches `/Applications/Cursor.app/Contents/Resources/app/bin`.
2. **Coordinator-Worker teams (`steam team`)**
   - A designated coordinator plans and reviews; workers receive coding tasks through `assignedWorker`. `steam team` shows the coordinator, failover chain, worker health and strength scores.
3. **Shared project and global rules (`steam rules`)**
   - Optional `~/.config/steam/rules.md` (or `$XDG_CONFIG_HOME/steam/rules.md`) and `<repo>/.steam/rules.md` are assembled into design (`DESIGN`), worker (`CODE`) and reviewer (`REVIEW`) prompts. Global rules come first; project rules follow. `steam review` ignores a dirty workspace `.steam/rules.md` (including symlink targets) and prefers the trusted `baseRef` copy, or `HEAD^` when reviewing the clean-worktree `HEAD` fallback (never `HEAD` itself). `steam rules` / `/rules` shows the active sources and effective text. Oversized content is truncated with `...[truncated]`.
4. **DESIGN phase gate**
   - Complex tasks can produce a read-only design proposal under `.steam/runs/<runId>/<taskId>.design.md`, reviewed by the Coordinator (`APPROVE` / `REVISE`) before coding. Run and task IDs with uppercase letters, non-ASCII or special characters, or leading dots get a short hash suffix to reduce filename collisions. Per-run design artifacts remain available for inspection under `.steam/runs/`, whose contents are ignored via `.steam/runs/.gitignore`. Use `--require-design` / `--skip-design` to force or bypass; `--max-design-rounds` defaults to 3. Simple tasks skip straight to `CODE` with zero overhead. On a single-agent install (designer and reviewer would be the same CLI), AUTO mode warns and skips the design gate so complex goals do not dead-end; `--require-design` fails closed and points at `--skip-design`.
5. **Cooldown and failover (`FailoverExecutor` + `CooldownStore`)**
   - Recognize HTTP 429, `RESOURCE_EXHAUSTED`, quota-reset windows such as `Resets in 1h36m25s`, authentication failures including Cursor's `Authentication required` / `cursor_api_key`, and timeouts. Persist cooldown state and select the next healthy CLI.
6. **Isolated Git worktrees and coordinator review**
   - Workers commit in temporary worktrees. The coordinator reviews each diff, using a different agent for cross-review when the reviewer would otherwise be the author. `REVISE` returns the work for changes; `APPROVE` allows integration into the current branch.
7. **Structured worker exit protocol and stuck-loop escalation**
   - Workers end stdout with a mandatory final `STEAM_STATUS: READY: …`, `STEAM_STATUS: QUESTION: …`, `STEAM_STATUS: BLOCKED: …` or `STEAM_STATUS: FAILED: …` line (the last marker wins). Because `CODE` writes are confined to the task worktree, Steam never asks a worker to write a status file elsewhere. `QUESTION` gets a read-only Coordinator answer in a per-task scratch directory and resumes in the same worktree (max 2 turns per task). The multi-line answer reaches the worker in full up to 8,000 characters, and blank answers halt the task. `BLOCKED` / `FAILED` or repeated identical review feedback get one Coordinator diagnostic-guided retry only when guidance is non-blank; if the same issue persists or guidance is missing, Steam halts early, preserves the branch/worktree, and never silently approves or merges. In `steam race`, only `READY` contestants are committed, judged or adopted. A malformed explicit `STEAM_STATUS` marker counts as `FAILED` even with exit code `0`. Legacy zero-exit output without a `STEAM_STATUS` marker and without a bare first-line status counts as `READY`.
8. **Dependency-aware parallelism and CLI races (`steam race`)**
   - Run independent tasks concurrently with virtual threads, accounting for dependencies and file conflicts. `steam race` lets multiple CLIs implement the same task in separate worktrees, then uses an independent judge to select the result to integrate.
9. **Consistent stderr badges (`agent:phase`)**
   - Start, retry, failure, plan completion, review revise/approve and race contestant lines that name a real agent+phase pair share one `agent:phase` formatter (for example `cursor:code`, `claude:review`, `cursor:design`). Task ids and workflow labels such as `task:t1`, `git:merge`, `race` and `race:winner` stay distinct.

## Installation

### Homebrew (Default)

Supported on macOS (Apple Silicon and Intel) and Linux where Homebrew is available. Homebrew provides Java 21 automatically; Maven is used only during build.

```sh
brew tap teramoby/steam https://github.com/teramoby/steam.git
if brew command trust >/dev/null 2>&1; then brew trust --formula teramoby/steam/steam; fi
brew install teramoby/steam/steam
steam --help
st --version
```

If `brew`'s `bin` directory is not on your `PATH`, follow Homebrew's `shellenv` instructions for your shell.

**Upgrade:**

```sh
brew update
brew upgrade teramoby/steam/steam
```

**Uninstall:**

```sh
brew uninstall teramoby/steam/steam
brew untap teramoby/steam # optional
```

### From GitHub Source (Without Homebrew)

**Prerequisites:** Git, JDK 21+ (`JAVA_HOME` set or `java` on `PATH`), and Maven 3.9+ (build-only).

```sh
git clone https://github.com/teramoby/steam.git
cd steam
mvn -B clean package
sh scripts/install.sh
```

`scripts/install.sh` installs to `$HOME/.local` by default and links `steam` and `st` under `<prefix>/bin` (for example, `$HOME/.local/bin/steam` and `$HOME/.local/bin/st`). To use a custom prefix, pass an absolute path: `sh scripts/install.sh /absolute/prefix`.

Add the install `bin` directory to `PATH` for the current session:

```sh
export PATH="$HOME/.local/bin:$PATH"
```

Persist the equivalent `PATH` entry in your shell startup file and any subprocess or scheduled-job environment so fresh processes resolve `steam` and `st` directly—do not rely on shell aliases.

**Verify:**

```sh
steam --help
st --version
```

**Upgrade:** From your checkout directory, run:

```sh
git pull --ff-only
mvn -B clean package
sh scripts/install.sh # pass the same /absolute/prefix if customized
```

**Uninstall:** From your checkout directory, run `sh scripts/install.sh --uninstall` (passing the same `/absolute/prefix` if customized). After build and install, the installed CLI runs independently of the source checkout; if you removed the checkout, retrieve `scripts/install.sh` from the same version to uninstall.

### Notes

- Uninstalling keeps user configuration in `~/.config/steam/` and repository state in `.steam/`.
- Run `steam` / `st` from your target project's Git repository directory.

## Quick start

```bash
# Inspect or save your coordinator, backups and worker pool
# Available models depend on your account (run kiro-cli chat --list-models for Kiro)
# Replace <...> placeholders with provider-accepted model IDs
steam team
steam team --set-coordinator agy --set-workers kiro-cli,cursor,codex --set-backups claude,codex \
  --coordinator-model 'agy=<agy-model>' \
  --coordinator-model 'codex=<codex-coordinator-model>' --coordinator-effort codex=high \
  --worker-model kiro-cli=claude-haiku-5.5 --worker-effort kiro-cli=low \
  --worker-model 'codex=<codex-worker-model>' --worker-effort codex=medium
steam team --set-coordinator claude --set-workers kiro --global
steam team --reset

# Let the coordinator plan; workers code in isolated worktrees;
# integrate changes after review
steam "Add null-safe handling and unit tests to StringUtils"
steam --coordinator agy --workers kiro-cli,codex \
  --coordinator-model 'agy=<agy-model>' \
  --worker-model kiro-cli=claude-haiku-5.5 --worker-effort kiro-cli=low \
  --worker-model 'codex=<codex-worker-model>' --worker-effort codex=medium \
  "Change the default port to 9090"

# Run a single task directly, without decomposition
steam --direct "Change the default port in the configuration file to 9090"

# Race two workers in separate worktrees; a judge selects the result
steam race --top 2 "Build a high-performance thread-safe LRU cache with edge-case tests"

# Review the current workspace changes, preferring the coordinator
steam review

# Inspect shared global / project rules injected into CODE and REVIEW prompts
steam rules
steam rules --json

# Inspect or clear cooldown state
steam cooldowns
steam cooldowns --clear

# During a run, send or withdraw a task directive from another terminal and check ACKs
# (signing needs the operator token piped on stdin; see "Task inbox and operator token" below)
your-secret-tool read steam-operator-token | steam run --operator-token-stdin "<goal>"
your-secret-tool read steam-operator-token | steam tell --operator-token-stdin task-1 "Keep the old configuration format compatible"
your-secret-tool read steam-operator-token | steam inbox --operator-token-stdin --withdraw task-1 2
steam inbox
steam inbox task-1 --run RUN_ID --json

# Start an interactive session: /team /coordinator /workers /rules /tell /withdraw /inbox /race /review /prefer
steam

# Enable bash/zsh completion
source <(steam completion)
```

If Cursor CLI reports `Error: Authentication required. Please run 'cursor agent login' first.`, Steam records `AUTH_REQUIRED` and tries the next healthy CLI.

## Task inbox and operator token

`steam tell`, `steam inbox --withdraw <taskId> <seq>` and the REPL's `/tell` and `/withdraw` sign entries into a task inbox and require operator proof. `steam inbox` and `/inbox` are read-only and need no proof.

From another terminal, `steam inbox` asks the live run through its loopback broker and needs no token. The running coordinator computes ACK state, may refresh the inbox mirror, and returns the status; this path cannot sign anything. When the live broker is unavailable, there is no supported way to read status from another terminal, and the inbox files under `.steam/runs/` are a reference only.

1. By default (`steam "<goal>"`, `steam run` without `--operator-token-stdin`, and every REPL run), Steam generates a per-run credential that exists only in that process's memory. Only the REPL session that started the run can sign for it with `/tell` and `/withdraw`, using the registration it holds in process; other terminals and other REPLs cannot.
2. To let other terminals sign, pass a token explicitly on stdin when you start the run. The token is 32 to 1024 visible ASCII characters. Generate it from a secure random source straight into a secret store you trust, then pipe it from there. Do not put it in the repository, a chat, command-line arguments, environment variables or logs:

   ```sh
   openssl rand -hex 32 | your-secret-tool store steam-operator-token
   your-secret-tool read steam-operator-token | steam run --operator-token-stdin "<goal>"
   ```

   `your-secret-tool` stands for your own secret-store command. Steam reads only the first, length-bounded line of stdin and closes stdin before it loads the team or starts any coordinator or worker process. A short, oversized or malformed token is a usage error: Steam exits before orchestrating, and the error never contains the token. The run keeps the operator identity only in the coordinator's memory. Steam writes no token, verifier or key file for it. With `--operator-token-stdin`, a run that cannot bind its loopback broker fails before any worker executes. The default in-process REPL can still run without the broker; only that REPL session can then sign for the run, and other terminals cannot read its status.
3. To sign from another terminal, pipe the same token on stdin. Steam never accepts the token as a command-line argument:

   ```sh
   your-secret-tool read steam-operator-token | steam tell --operator-token-stdin task-1 "Keep the old format"
   your-secret-tool read steam-operator-token | steam inbox --operator-token-stdin --withdraw task-1 2
   ```

   The command reaches the running coordinator through a broker that listens only on the loopback interface and exists only while the run is live. It answers a challenge bound to the request and sends only the resulting proof, so the token itself is never transmitted. A missing or mismatched token is rejected, and so is any signing request after the run has exited.

   If the connection drops after the command has sent its request, the run may already have recorded it. Do not retry blindly: check `steam inbox` first and resend only if the directive or withdrawal is absent.
4. While a task is still running, withdraw a directive its worker cannot ACK (as above). A withdrawal is a signed journal record. Repeating it is harmless, sequence numbers are never reused, and ACKed directives cannot be withdrawn. An authorized repeat signs nothing new but regenerates an inbox mirror that an earlier attempt failed to write. If a directive or withdrawal is recorded but its mirror write fails, the error names the persisted sequence; do not resend it. `steam inbox` shows `WITHDRAWN`, withdrawal counts and the `closed` state.
5. Only the running Steam process owns the signed task journal, and a per-task lock in that process serializes journal reads and writes with integration. Before integrating a task, Steam checks under that lock that nothing is pending and that the signed task journal still matches the digest the run pinned in memory, durably closes that task's inbox, and only then merges. If the journal record is missing or changed, or the close fails, Steam does not merge and keeps the branch and worktree. Appends and withdrawals after the close are rejected.

**Scope of the protection:** the run's signing and ACK root key and the operator identity exist only in the coordinator's memory. A process running as the same user therefore cannot obtain them by reading a key file, because there is none. This does not protect against a process that can trace or inspect the coordinator's memory. On hosts that allow same-user process tracing, run workers under real OS isolation, such as a separate user account, container or VM. When the run exits, Steam retires the broker and the in-memory state, and nobody can sign for that run or query its status any more. The inbox files left under `.steam/runs/` remain as a reference only; Steam does not verify them offline or recover a run from them.

**Migration:** the `STEAM_INBOX_OPERATOR_TOKEN` environment variable no longer grants any authority. On Linux and similar platforms, a worker running as the same user may be able to read the parent process's initial environment, so removing the variable from child environments is not enough to protect it. Steam no longer reads it when a run starts, and `steam tell`, `steam inbox --withdraw` and the REPL never sign with it. Remove it from your shell startup files and environment, and switch to `steam run --operator-token-stdin` and the `--operator-token-stdin` pipes above. Steam still treats the name as reserved: it is removed from every child process, and profiles and pass-through rules cannot set it.

The worker ACK capability (`STEAM_INBOX_ACK_SECRET`) reaches only the owning task's CODE worker, through that environment variable; the prompt contains only the variable name. Workers record ACKs with the hidden helper `steam ack --inbox <inboxPath> <seq> <summary>`. It reads the owning task's capability from that variable and, under the ACK file's own file lock, writes a per-message HMAC proof bound to the run, task, sequence, directive token, timestamp and summary; the capability itself is never written to the ACK file. Hand-written lines, lines that copy a raw capability and lines signed with another task's capability do not count. See [architecture](docs/architecture.md#mid-run-task-inbox).

## Serial merge queue

From the integration checkout, use `steam queue add <branch> [--base main] [--priority] [--summary "..."]` after reviewing the local branch. Use `steam queue list [--json]`, `hold <id> [--reason "..."]`, `release <id>`, `priority <id> [--clear]`, and `remove <id>` under `steam queue`. Ready priority items run first; held items keep their place without blocking others.

`steam queue run [--all] [--json]` verifies one ready item at a time and fast-forwards the local base. It refreshes in a temporary worktree without changing the source branch and holds items on head drift, refresh conflicts, changed patches, or failed checks. Review a changed branch again, then remove and re-add it. Optional `.steam/checks.json` contains argv arrays, for example `{"checks":[["mvn","-B","test"]]}`. Checks have a 10-minute timeout each and run local project code; use a trusted checkout, since worktree isolation is not a sandbox.

## Patrol and stalled workers

Run `steam patrol` from the integration checkout to spot old or prunable worktrees, unfinished runs, active cooldowns, and merge queue issues without changing anything. Use `--stale-minutes` to override the 60-minute threshold and `--max-lines` to change the 15-line text cap. `--github` also checks open PRs for conflicts and failing checks. `steam patrol --watch 30 --json` emits one JSON object per snapshot; `--max-iterations` bounds a watch. `--summarize` optionally sends only finding categories and fixed advice to a tool-free Claude Code Haiku session and prints recommendations on stderr. In watch mode, it runs only for a nonempty set of warnings and critical findings that differs from the last summarized set by severity, category, or subject.

Use `steam run --stall-timeout 60 "your task"` to let Steam stop a worker and fail over after 60 seconds without stdout or stderr activity. The silence check is off by default and does not replace the hard `--timeout`.

## Custom CLIs

Register a local CLI, or override built-in arguments, in `~/.config/steam/agents.json`; the project's `.steam/agents.json` can only add deny rules for existing agents, and unknown ids are skipped with a warning. The built-in agent ID remains `cursor`, while its executable is `cursor-agent`. Both `cursor-cli` and `cursor-agent` aliases resolve to `cursor`.

See the [custom CLI registration example](CONTRIBUTING.md#add-a-custom-cli-worker).

### Multiple accounts and profiles

Register several entries that share one `executable` in the user-level `~/.config/steam/agents.json`. Each entry has its own `id` and its own quota cooldown, and appears separately in `steam agents` and `steam team`. The optional `env` field (environment variables for that agent's process; values starting with `~/` expand to the home directory; `DEEPSEEK_API_KEY`, `STEAM_INBOX_OPERATOR_TOKEN` and `STEAM_INBOX_ACK_SECRET` are rejected) and `extraArgs` field (inserted after the subcommand and before the model and template arguments, for example `["--settings", "~/.claude/settings.json.alt"]`) select the profile. When `env` sets `CLAUDE_CONFIG_DIR`, inherited Claude login-token variables are removed first. Steam never reads those settings files or prints `env` values, and `env` and `extraArgs` in the project-level `.steam/agents.json` are ignored.

```json
[
  {
    "id": "claude-a",
    "enabled": true,
    "displayName": "Claude Code (account A)",
    "vendor": "anthropic",
    "executable": "claude",
    "readOnlyArgs": ["--permission-mode", "plan", "-p"],
    "writeArgs": ["--allowedTools", "Read,Edit,Write,Glob,Grep,Bash", "-p"],
    "modelFlag": "--model",
    "env": {"CLAUDE_CONFIG_DIR": "~/.claude-a"}
  },
  {
    "id": "claude-b",
    "enabled": true,
    "displayName": "Claude Code (account B)",
    "vendor": "anthropic",
    "executable": "claude",
    "readOnlyArgs": ["--permission-mode", "plan", "-p"],
    "writeArgs": ["--allowedTools", "Read,Edit,Write,Glob,Grep,Bash", "-p"],
    "modelFlag": "--model",
    "env": {"CLAUDE_CONFIG_DIR": "~/.claude-b"}
  }
]
```


When `claude-a` hits a 429 or `usage_limit_reached`, only `claude-a` cools down and failover moves to `claude-b` with the same prompt:

```bash
steam team --set-coordinator claude-a --set-backups claude-b
```

## Pull-request review

ReviewBot is configured to review non-draft pull requests from this repository. Codex automatic reviews are configured for all pull requests on every push. See [automated review configuration and commands](.github/REVIEWBOT.md) for the supported triggers and review boundaries.

Before relying on a review, [check its result and reviewed commit](.github/REVIEWBOT.md#checking-a-review). A recorded trigger or a successful build does not establish that model review completed.

Use English for GitHub issue and pull-request communication.

## License

[Apache License, Version 2.0](LICENSE).

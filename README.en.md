# steam — Multi-LLM CLI Orchestrator

**English** | [简体中文](README.md)

[steam](https://github.com/teramoby/steam) is a multi-LLM CLI orchestrator built with **Java 21, Picocli and Virtual Threads**. It organizes locally installed coding agents into a **Coordinator-Worker** virtual team.

Product website: [Steam Beta](https://steam.speedle.io/) · [中文介绍](https://steam.speedle.io/zh/)

The **Coordinator** (`claude`, `agy`, `kiro`, `codex`, `cursor`, or `auto`) handles `PLAN`, `EXPLORE`, `REVIEW` and `JUDGE`: it breaks down a goal, selects an `assignedWorker` for each task and reviews worker diffs. **Workers** perform `CODE` in isolated Git worktrees. If the primary coordinator encounters **HTTP 429, `RESOURCE_EXHAUSTED`, an exhausted quota, a timeout or an authentication failure**, Steam follows the coordinator failover chain to a healthy alternative.

Steam discovers and invokes local installations of `claude`, `codex`, `cursor` (the official standalone `cursor-agent` binary), `kiro-cli`, `agy`, `gemini`, `dsh`, and custom CLIs registered in `~/.config/steam/agents.json`.

## Coordinator-Worker

| Role | Stages | Responsibilities |
| --- | --- | --- |
| Coordinator | `PLAN` `EXPLORE` `REVIEW` `JUDGE` | Split work by agent strengths, select an `assignedWorker` and review worker diffs. A backup coordinator can take over after a rate limit. |
| Worker | `CODE` | Implement tasks in isolated Git worktrees. If the selected worker is rate-limited, fail over within the worker pool. |

Configuration precedence: **CLI flags** (`--coordinator` / `--workers`) > **project configuration** (`<repo>/.steam/team.json`) > **user configuration** (`$XDG_CONFIG_HOME/steam/team.json`, defaulting to `~/.config/steam/team.json`) > **`auto`**.

```json
{
  "coordinator": "agy",
  "backupCoordinators": ["claude", "codex"],
  "workers": ["kiro", "cursor", "codex"],
  "maxParallelWorkers": 3
}
```

## Features

1. **Automatic CLI discovery (`steam agents` / `steam doctor`)**
   - Inspect installed CLIs, versions and their `PLAN`, `CODE`, `REVIEW`, `EXPLORE` and `JUDGE` capability scores. Use `--probe` to test capabilities concurrently. The built-in `cursor` agent invokes the official standalone `cursor-agent` CLI and also searches `/Applications/Cursor.app/Contents/Resources/app/bin`.
2. **Coordinator-Worker teams (`steam team`)**
   - A designated coordinator plans and reviews; workers receive coding tasks through `assignedWorker`. `steam team` shows the coordinator, failover chain, worker health and strength scores.
3. **Cooldown and failover (`FailoverExecutor` + `CooldownStore`)**
   - Recognize HTTP 429, `RESOURCE_EXHAUSTED`, quota-reset windows such as `Resets in 1h36m25s`, authentication failures including Cursor's `Authentication required` / `cursor_api_key`, and timeouts. Persist cooldown state and select the next healthy CLI.
4. **Isolated Git worktrees and coordinator review**
   - Workers commit in temporary worktrees. The coordinator reviews each diff, using a different agent for cross-review when the reviewer would otherwise be the author. `REVISE` returns the work for changes; `APPROVE` allows integration into the current branch.
5. **Dependency-aware parallelism and CLI races (`steam race`)**
   - Run independent tasks concurrently with virtual threads, accounting for dependencies and file conflicts. `steam race` lets multiple CLIs implement the same task in separate worktrees, then uses an independent judge to select the result to integrate.

## Quick start

See [Contributing](CONTRIBUTING.md#prerequisites) for the JDK 21+, Maven 3.9+ prerequisites and source-build instructions. Run Steam from the Git project you want the agents to work on.

```bash
# Inspect or save your coordinator, backups and worker pool
steam team
steam team --set-coordinator agy --set-workers kiro,cursor,codex --set-backups claude
steam team --set-coordinator claude --set-workers kiro --global
steam team --reset

# Let the coordinator plan; workers code in isolated worktrees;
# integrate changes after review
steam "Add null-safe handling and unit tests to StringUtils"
steam --coordinator agy --workers kiro,cursor "Change the default port to 9090"

# Run a single task directly, without decomposition
steam --direct "Change the default port in the configuration file to 9090"

# Race two workers in separate worktrees; a judge selects the result
steam race --top 2 "Build a high-performance thread-safe LRU cache with edge-case tests"

# Review the current workspace changes, preferring the coordinator
steam review

# Inspect or clear cooldown state
steam cooldowns
steam cooldowns --clear

# Start an interactive session: /team /coordinator /workers /race /review /prefer
steam

# Enable bash/zsh completion
source <(steam completion)
```

If Cursor CLI reports `Error: Authentication required. Please run 'cursor agent login' first.`, Steam records `AUTH_REQUIRED` and tries the next healthy CLI.

## Custom CLIs

Register a local CLI, or override built-in arguments, in `~/.config/steam/agents.json` or the project's `.steam/agents.json`. The built-in agent ID remains `cursor`, while its executable is `cursor-agent`. Both `cursor-cli` and `cursor-agent` aliases resolve to `cursor`.

See the [custom CLI registration example](CONTRIBUTING.md#add-a-custom-cli-worker).

## Pull-request review

ReviewBot is configured to review non-draft pull requests from this repository. Codex automatic reviews are configured for all pull requests on every push. See [automated review configuration and commands](.github/REVIEWBOT.md) for the supported triggers and review boundaries.

Before relying on a review, [check its result and reviewed commit](.github/REVIEWBOT.md#checking-a-review). A recorded trigger or a successful build does not establish that model review completed.

Use English for GitHub issue and pull-request communication.

## License

[Apache License, Version 2.0](LICENSE).

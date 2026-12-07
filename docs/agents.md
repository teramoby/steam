# Agents

Steam treats each local coding CLI as an `AgentSpec`. The built-in specs are in `BuiltInAgents.defaults()`. Custom agents are added in `~/.config/steam/agents.json` (or `$XDG_CONFIG_HOME/steam/agents.json`). An entry there with a built-in `id` (or alias such as `claude-code`) overrides that built-in. `<repo>/.steam/agents.json` can only add deny rules for existing agents; entries with unknown ids are skipped with a warning. An invalid entry is skipped with a warning and does not discard the other entries.

## Phases

| Phase | Used for |
| --- | --- |
| `EXPLORE` | Read-only questions and code search |
| `PLAN` | Splitting a goal into tasks |
| `DESIGN` | Read-only architectural/interface proposal before coding (Worker role, when gated). On a single-agent roster, AUTO mode skips the design-approval gate with a warning; `--require-design` fails closed and suggests `--skip-design`. |
| `CODE` | Editing files in a worktree (Worker role) |
| `REVIEW` | Checking a design proposal or a diff against acceptance criteria |
| `JUDGE` | Choosing a winner in `steam race` |

## AgentSpec

An `AgentSpec` has `id`, `displayName`, `vendor`, `executable`, `readOnlyArgs` (used outside `CODE`), `writeArgs` (used for `CODE`), `versionArgs` (default `--version`), `modelFlag`, `defaultModel`, `strengths` (0-100 per phase, 70 when omitted), `specialties` (keywords), `enabled`, an optional `effort` declaration and the optional isolation fields `deniedTools`, `denyCommands`, `passEnv` and `envScrub` (see Isolation), and the optional profile fields `env` and `extraArgs` (see Multiple accounts and profiles).

If an argument list contains `{prompt}`, the prompt replaces that token. Otherwise the prompt is written to the process's standard input. When a model is configured, `modelFlag` and the model are added to the command line.

```json
[
  {
    "id": "my-agent",
    "displayName": "My Agent",
    "vendor": "custom",
    "executable": "my-cli",
    "readOnlyArgs": ["chat", "--read-only", "{prompt}"],
    "writeArgs": ["chat", "--write", "{prompt}"],
    "modelFlag": "--model",
    "strengths": {"PLAN": 85, "DESIGN": 85, "CODE": 90, "REVIEW": 85, "EXPLORE": 85, "JUDGE": 85},
    "specialties": ["backend", "shell"],
    "enabled": true
  }
]
```

## Built-in agents

Strengths are listed as PLAN / DESIGN / CODE / REVIEW / EXPLORE / JUDGE.

| ID | Binary | Vendor | Strengths | Read-only invocation | Write invocation |
| --- | --- | --- | --- | --- | --- |
| `claude` | `claude` | `anthropic` | 95 / 94 / 95 / 93 / 88 / 95 | `--permission-mode plan -p` | `--allowedTools Read,Edit,Write,Glob,Grep,Bash -p` |
| `codex` | `codex` | `openai` | 91 / 90 / 96 / 95 / 86 / 94 | `exec --skip-git-repo-check --sandbox read-only -` | `exec ... --sandbox workspace-write -` |
| `kiro` | `kiro-cli` | `aws-kiro` | 89 / 87 / 92 / 90 / 94 / 89 | `chat --v2 --no-interactive --wrap never --trust-tools=fs_read,grep,glob,code,introspect` | same with `--trust-all-tools` |
| `agy` | `agy` | `google-agy` | 94 / 93 / 91 / 90 / 93 / 92 | `--sandbox --print {prompt}` | `--sandbox --mode accept-edits --print {prompt}` |
| `gemini` | `gemini` | `google-gemini` | 91 / 90 / 88 / 89 / 95 / 90 | `--skip-trust --approval-mode plan -p ...` | `--skip-trust --approval-mode yolo -p ...` |
| `dsh` | `dsh` | `deepseek` | 89 / 86 / 90 / 88 / 87 / 88 | `--profile headless --permission-mode plan --approval-policy never -` | `--permission-mode danger-full-access` instead of `plan` |
| `cursor` | `cursor-agent` | `cursor` | 92 / 91 / 95 / 92 / 90 / 92 | `--trust --print --output-format text --mode plan {prompt}` | `--trust --force --print --output-format text {prompt}` |
| `grok` | `grok` | `xai` | 88 / 88 / 92 / 89 / 88 / 88 | `--disable-web-search --permission-mode plan --single {prompt}` | `--permission-mode acceptEdits --allow Write --allow Edit` instead of `plan` |
| `opencode` | `opencode` | `opencode` | 89 / 89 / 92 / 89 / 88 / 88 | `--standalone run --archived --agent plan {prompt}` | `--agent build` instead of `plan` |

The aliases `kiro-cli` (for `kiro`), `cursor-agent` and `cursor-cli` (for `cursor`), `claude-code` (for `claude`), and `grok-build` (for `grok`) resolve to the canonical IDs. `cursor` always uses the standalone `cursor-agent` binary, not the IDE shim.

The `dsh` agent is the DeepSeek Harness command-line tool. It is unrelated to the DeepSeek intake client below, which needs `DEEPSEEK_API_KEY` and is not an agent.

## Model and effort

`--coordinator-model AGENT=MODEL`, `--coordinator-effort AGENT=LEVEL`, `--worker-model` and `--worker-effort` can be repeated. `steam team` stores them in `team.json`. Other commands apply them for one run only. Options are keyed by the canonical agent that actually runs, so a failover or backup coordinator uses its own settings. The `effort` syntax differs by agent: a flag (`--effort`) for `claude`, `kiro` and `agy`, a config override for `codex`, a model-name parameter for `cursor` and a process-level patch for `dsh`. `gemini` has no effort option.

Grok Build uses its CLI default unless overridden with `--worker-model grok=MODEL`.
Headless `--permission-mode acceptEdits` still cancels file tools, so the coding invocation also passes case-sensitive `--allow Write` and `--allow Edit`. Read-only phases stay on `plan` and do not pass those allows. Steam does not pass `--always-approve` or a broad Bash allow.
OpenCode takes a `provider/model` ID, for example `--worker-model opencode=provider/model`,
or uses its own configured default when omitted. Neither adapter has a Steam effort override.
Both send CLI text output directly to Steam's existing strict JSON verdict parser when reviewing.

## Discovery

`AgentRegistry` looks for each executable in `~/.local/bin`, `~/bin`, `/opt/homebrew/bin`, `/usr/local/bin`, the directories in `PATH`, `/usr/bin`, `/bin` and, for Cursor, `/Applications/Cursor.app/Contents/Resources/app/bin`. Hot routing uses a fast check that only resolves paths and cooldowns. `steam agents` (alias `steam doctor`) runs `--version` for every installed agent in parallel on virtual threads. `steam agents --probe` additionally sends a real connectivity probe to each installed agent that is not in a cooldown.

An agent is healthy when it is enabled, installed and not in a cooldown.

## Multiple accounts and profiles

Several user-level entries can share one `executable`. Each entry is its own agent with its own `id`, so it appears separately in `steam agents` and `steam team`, and it has its own cooldown. When `claude-a` hits a quota or rate limit, only `claude-a` cools down and the failover chain moves to the next healthy entry (for example `claude-b` from `backupCoordinators` or `workers`) with the same prompt.

Two optional fields select the profile:

- `env`: environment variables set for that agent's process. A value starting with `~/` expands to the user's home directory. Names must not be blank or contain `=` or control characters, and `DEEPSEEK_API_KEY` is rejected. `env` is applied after worker credential scrubbing, and `DEEPSEEK_API_KEY` is still removed afterwards. Only three profile `env` keys also affect scrubbing: `CLAUDE_CODE_USE_BEDROCK` controls inherited `AWS_*` passthrough for Claude, and `CLAUDE_CODE_USE_VERTEX` (Claude) or `GOOGLE_GENAI_USE_VERTEXAI` (Gemini and Antigravity) controls inherited Application Default Credentials (ADC) passthrough. When `env` sets `CLAUDE_CONFIG_DIR`, the inherited `ANTHROPIC_API_KEY`, `ANTHROPIC_AUTH_TOKEN`, `CLAUDE_CODE_OAUTH_TOKEN`, `CLAUDECODE` and `CLAUDE_CODE_SESSION_ID` are removed first, so the target profile uses its own login. A profile `PATH` value is split on the path separator, and each entry expands a leading `~/` separately. Blank, relative (such as `.` or `bin`) and duplicate entries are ignored, and the remaining absolute directories are prepended ahead of Steam's sanitized default search directories, so profile binaries take precedence while standard tools stay reachable. If no absolute entry remains, the default search path is used unchanged. `env` is read only from the user-level file, so a repository cannot use these provider flags to keep `AWS_*` or ADC credentials.
- `extraArgs`: arguments inserted after a leading subcommand and before the model, deny and template arguments (for example `["--settings", "~/.claude/settings.json.alt"]`). Tokens starting with `~/` expand to the home directory. Steam never opens the referenced settings file.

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

Then `steam team --set-coordinator claude-a --set-backups claude-b` (or list both under `--set-workers`) rotates between the accounts. A profile whose executable is `claude`, `agy` or `gemini` keeps that CLI's native deny enforcement. `env` and `extraArgs` are ignored in `<repo>/.steam/agents.json`, and `steam agents` never prints their values.

Repository `.steam/team.json` can select profiles that widen worker `AWS_*` or ADC passthrough beyond the parent environment only if the user-level `team.json` or an explicit CLI agent selection already authorizes them.

## Running a CLI

`CliRunner` starts the process in the target directory, writes the prompt on a virtual thread, reads stdout and stderr on separate virtual threads so neither pipe can fill, strips ANSI escape codes and enforces the step timeout (`--timeout`, default 300 seconds). On timeout it terminates the process and its descendants.

## Isolation

Worker invocations (`CODE` with write access, and the read-only `DESIGN` phase) run with a reduced environment and a deny list. `DESIGN` still uses `readOnlyArgs` (no file edits) while scrubbing host credentials and applying deny/guardrails so a design worker cannot read `$GH_TOKEN` / `$AWS_*` into `.design.md`. Coordinator phases (`PLAN`, `EXPLORE`, `REVIEW`, `JUDGE`), version checks and `--probe` normally keep the previous environment and receive no deny arguments. Grok Build and OpenCode apply the provider credential scope below in every phase.

**Environment.** A worker does not inherit common host credentials (with two opt-in exceptions: `claude` keeps `AWS_*` when `CLAUDE_CODE_USE_BEDROCK` is truthy and `GOOGLE_APPLICATION_CREDENTIALS` when `CLAUDE_CODE_USE_VERTEX` is truthy; `gemini` and `agy` keep `GOOGLE_APPLICATION_CREDENTIALS` and `GOOGLE_CLOUD_QUOTA_PROJECT` only when `GOOGLE_GENAI_USE_VERTEXAI` is truthy): `GH_TOKEN`, `GITHUB_TOKEN`, `NPM_TOKEN`, `ARK_API_KEY`, `SSH_AUTH_SOCK`, `AWS_*`, `AZURE_*`, `GCP_*`, `CF_*`, `CLOUDFLARE_*` and any name containing a `SECRET`, `TOKEN`, `PASSWORD`, `API_KEY`, `ACCESS_KEY`, `PRIVATE_KEY` or `CREDENTIAL` word. `PATH`, `HOME`, `USER`, `LANG`, `LC_*`, `TMPDIR`, `JAVA_HOME`, `XDG_*` and other toolchain variables are kept. `DEEPSEEK_API_KEY` is removed for every child process and cannot be re-enabled.

Each built-in agent keeps the variables its own CLI uses for authentication (for example `ANTHROPIC_*` and `CLAUDE_*` for `claude`, `OPENAI_*` and `CODEX_*` for `codex`). Users who sign in through the CLI's own login need none of them. To pass more variables:

- `passEnv` in a user-level `agents.json` entry: exact names or `PREFIX_*` globs. An entry that overrides a built-in `id` and omits `passEnv` inherits the built-in list; `[]` clears it.
- `STEAM_PASS_ENV=NAME1,PREFIX_*` in the environment that starts `steam`, for all workers.
- `"envScrub": "OFF"` in the user-level file disables worker scrubbing for one agent. `DEEPSEEK_API_KEY` is still removed.

For `grok` and `opencode`, these overrides cannot widen credential passthrough. Grok Build can retain only its own key variables; OpenCode can retain only `OPENAI_API_KEY`, and only with an explicit `openai/<model>` selection. For OpenCode's own model default or other providers, use the CLI's own login. Version checks for both CLIs receive no provider keys.

**Deny list.** `deniedTools` and `denyCommands` are optional string lists on an `AgentSpec`. The defaults cover destructive `gh` actions (`pr merge`, `repo edit`, `repo delete`, `secret`, `variable`, `auth`), `git push --force`, `-f` and `--force-with-lease`, remote branch deletion, pushes to `main` or `master`, launching other agent CLIs, and edits to `~/.ssh`, `~/.gitconfig`, shell start-up files, `~/.claude`, `~/.config`, `~/.aws`, `~/.npmrc`, `~/.netrc` and `~/.gnupg`, plus reads of stored credentials in `~/.ssh`, `~/.aws`, `~/.config/gh`, `~/.config/gcloud`, `~/.docker` and `~/.kube`. Only `claude`, `agy` and `gemini` enforce custom or project entries in addition to these defaults, using their native deny options; this includes custom entries whose executable is `claude`, `agy` or `gemini`. Prompt-only agents (`kiro`, `cursor`, `dsh` and other custom CLIs) use only the fixed default guardrail text and ignore custom and project entries. An explicit empty user-level list disables the corresponding defaults.

`<repo>/.steam/agents.json` can only add `deniedTools` and `denyCommands` entries to agents that are already defined, because that file comes with the repository a worker runs in. Every other field is ignored there, including `env` (and therefore `PATH` and the `CLAUDE_CODE_USE_BEDROCK`, `CLAUDE_CODE_USE_VERTEX` and `GOOGLE_GENAI_USE_VERTEXAI` provider flags), `extraArgs`, `envScrub`, `passEnv` and empty lists, and entries with unknown ids are skipped. Put them in the user-level `agents.json` instead. For built-in agent ids, the project file also cannot change the executable, argument templates or strengths. Shell commands that read their own stored credentials (for example `gh`) are covered only as far as the listed prefixes go. Shell reads of credential directories (`cat ~/.ssh*` and similar) are denied on a best-effort basis for `claude`, `agy` and `gemini` (other agents receive only the prompt guardrail, and `codex` relies on its sandbox for writes); quoting or `$HOME` spellings can evade them.

| Agent | Enforcement |
| --- | --- |
| `claude` | Defaults plus custom and project deny rules via `--disallowedTools=...` |
| `agy` | Defaults plus custom and project deny rules via `--settings` with `permissions.deny` |
| `gemini` | Defaults plus custom and project deny rules via `--policy` with a temporary file outside the worktree, deleted after the run |
| `codex` | The `workspace-write` sandbox in the default write template and fixed prompt guardrails; ignores custom and project deny entries |
| `kiro`, `cursor`, `dsh`, `grok`, `opencode`, other custom CLIs | Fixed default prompt guardrails only; ignores custom and project deny entries (custom entries whose executable is `claude`, `agy` or `gemini` keep native enforcement of merged rules) |

Custom and project `denyCommands` and `deniedTools` are intentionally not interpolated into the prompt guardrail to prevent prompt injection. These measures reduce risk but are not a security boundary: command patterns are prefix matches and a determined process can evade them. The boundaries that matter are the missing credentials, the sandbox where one exists, coordinator review before merge and branch protection on the remote.

`steam agents` shows an `isolation:` line per agent, and `steam agents --json` an `isolation` object with the enforcement mode, rule counts and `passEnv` patterns. It never prints environment names or values.

## Failures and cooldowns

`FailureClassifier` maps the exit code and output to a `FailureKind`:

| Kind | Triggers | Default cooldown | Cooldown recorded |
| --- | --- | --- | --- |
| `RATE_LIMITED` | HTTP 429, `RESOURCE_EXHAUSTED`, "rate limit", "too many requests" | 90 s | yes |
| `QUOTA_EXHAUSTED` | "quota exceeded", insufficient balance or credits, HTTP 402 | 30 min | yes |
| `AUTH_REQUIRED` | HTTP 401/403, "not logged in", invalid API key, `cursor_api_key` | 1 h | yes |
| `UNAVAILABLE` | exit code 126 or 127 | 5 min | yes |
| `MODEL_UNAVAILABLE` | unknown or unsupported model or effort | none | no |
| `TIMEOUT` | step timeout | none | no |
| `EXECUTION_ERROR` | other non-zero exits, or an `Error:` banner on exit 0 | none | no |
| `CANCELLED` | the calling thread was interrupted, so the run was cancelled | none | no |

If an error message contains a reset window such as `Resets in 1h36m25s` or `retry after 45s`, that window is used as the cooldown, limited to between 15 seconds and 4 hours. A 429 with a window of 10 minutes or more is treated as `QUOTA_EXHAUSTED`. `CooldownStore` keeps cooldowns in `$XDG_CONFIG_HOME/steam/cooldowns.json` (default `~/.config/steam/cooldowns.json`), written to a temporary file and moved into place atomically. `steam cooldowns` lists them and `steam cooldowns --clear` removes them.

## DeepSeek intake client

`DeepSeekClient` and `IntakeAgent` (package `io.speedle.steam.agent`) implement the optional REPL intake step described in [architecture.md](architecture.md#conversational-intake). They are used only for natural-language turns in the interactive shell when `DEEPSEEK_API_KEY` is set; one-shot CLI commands do not call them. The client posts to `https://api.deepseek.com/chat/completions` with model `deepseek-flash`, JSON mode and thinking disabled. A 60 second limit applies to the response headers. Streamed responses also stop after 30 seconds without data or 180 seconds in total. HTTP error responses are reported by status code only, and the response body is not copied into messages. Prior chat in a request is capped at about 24,000 characters while the latest user instruction is kept in full; local `docs/` context is bounded separately at 32,000 characters.

Set the key in your shell (macOS zsh / bash; input is hidden and is not written to shell history). Do not put it in a chat or a repository file:

```sh
printf 'DEEPSEEK_API_KEY (hidden): '
read -rs DEEPSEEK_API_KEY
printf '\n'
export DEEPSEEK_API_KEY
```

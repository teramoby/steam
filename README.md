# steam — Multi-LLM CLI Orchestrator

**简体中文** | [English](README.en.md)

[steam](https://github.com/teramoby/steam) 是一个基于 **Java 21 + Picocli + Virtual Threads** 的多 LLM CLI 协同编排工具，采用 **Coordinator-Worker** 团队架构。

产品网站：[Steam Beta](https://steam.speedle.io/) · [中文介绍](https://steam.speedle.io/zh/)

**Coordinator**（`claude`、`agy`、`kiro`、`codex`、`cursor`，或 `auto`）负责 `PLAN` / `EXPLORE` / `REVIEW` / `JUDGE`：拆解目标、按需标记 `requiresDesign`、把每个子任务的 `assignedWorker` 指派给最合适的 Worker，并审查设计提案与 Worker Diff。**Workers** 在隔离 Git Worktree 里执行只读 `DESIGN`（复杂任务）与 `CODE`。主 Coordinator 遇到 **HTTP 429 / `RESOURCE_EXHAUSTED` / 配额耗尽 / 超时 / 鉴权失败** 时，按故障转移链自动切换到备用 Coordinator，无需人工接手。

本机自动发现并驱动 `claude`、`codex`、`cursor`（官方独立二进制 `cursor-agent`）、`kiro-cli`、`agy`、`gemini`、`dsh`、Grok Build（`grok`）、OpenCode（`opencode`），以及 `~/.config/steam/agents.json` 里注册的自定义 CLI。

## Coordinator-Worker

| 角色 | 阶段 | 行为 |
| --- | --- | --- |
| Coordinator | `PLAN` `EXPLORE` `REVIEW` `JUDGE` | 按特长拆任务、指定 `assignedWorker` / `requiresDesign`、审查设计与 Worker Diff。429 时备用 Coordinator 接管。 |
| Worker | `DESIGN` `CODE` | 复杂任务先只读出设计提案，批准后再在独立 Git Worktree 中改代码。指定 Worker 限流时，在 Worker 池内自动故障转移。 |

配置优先级：`CLI flags` (`--coordinator` / `--workers` / `--coordinator-model` / `--coordinator-effort` / `--worker-model` / `--worker-effort`) > `<repo>/.steam/team.json` > `$XDG_CONFIG_HOME/steam/team.json`（默认 `~/.config/steam/team.json`）> `auto`。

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

### 在 REPL 中保存团队

交互会话中的 `/coordinator <id|auto>` 与 `/workers <id,...|auto>` 会把修改写入项目的 `.steam/team.json`，下次启动自动恢复，无需再次设置。未知的 Agent ID 会被拒绝；写入失败时会提示错误，当前会话的团队保持不变。只写入被修改的字段：备用 Coordinator、`maxParallelWorkers`、`workerLimits` 与各角色的 model / effort 保持原值，单次参数（如 `--workers`、`--worker-model`）不会被保存。项目尚无 `team.json` 时，新文件以用户级的角色名单与并发设置（含 `workerLimits`）为起点，model / effort 映射不会被复制，仍从用户级继承。`steam team` 遵循同样规则，只改某个 Worker 设置不会重置继承来的名单。用户级默认值请使用 `steam team --global`。

### 按角色配置模型与推理强度（Model / Effort）

- **持久化保存（`steam team`）**：在 `steam team` 中使用可重复参数 `--coordinator-model AGENT=VALUE`、`--coordinator-effort AGENT=VALUE`、`--worker-model AGENT=VALUE`、`--worker-effort AGENT=VALUE` 写入 `team.json`；写入前会校验规范 ID 与参数能力，校验失败不会修改现有文件。
- **单次覆盖（其他子命令）**：在 `steam`、`steam run`、`steam plan`、`steam review`、`steam race`、`steam ask`、`steam repl` 中传入相同的 4 个参数，仅对本次执行生效，不落盘。
- **按字段合并**：用户级 `team.json`、项目级 `team.json` 与单次 CLI 参数按字段合并（例如项目级仅设置 `codex` 的 `model` 时，`effort` 继承自用户级；单次 CLI 覆盖仅对该字段生效）。
- **同一 CLI 区分角色**：同一个 Agent（例如 `codex`）可以分别配置独立的 `coordinatorOptions` 与 `workerOptions`，互不干扰。
- **未配置时的回退**：有效 `model` 未指定时，优先回退到 Agent 声明的 `defaultModel`（如有），再回退到底层 CLI 自身默认值；未指定 `effort` 时沿用底层 CLI 默认值。
- **`auto` 与故障转移**：选项按**实际执行的规范 Agent ID**（如 `agy`、`codex`、`kiro`、`cursor`）查找，不支持以 `auto` 作为 key；`coordinator` 为 `auto`、备用 Coordinator 接管（读取 `coordinatorOptions`）或 Worker 池故障转移到其他 Worker（读取 `workerOptions`）时，均按实际接管的 Agent ID 应用对应配置。

各适配器支持的模型与推理强度参数如下表所示，具体可用模型与档位取决于对应账号与服务商。

| 适配器 | 模型参数 | 推理强度 | 说明 |
| --- | --- | --- | --- |
| Kiro / AGY / Claude | `--model` | `--effort`（`low` / `medium` / `high` / `xhigh` / `max`） | `kiro` 对应 Kiro CLI v3.8.1，可用模型取决于账号，可运行 `kiro-cli chat --list-models` 查看 |
| Codex | `exec -m` | `-c model_reasoning_effort` | 档位以服务商支持为准 |
| Cursor | `--model` | `MODEL[effort=LEVEL]` | 需由角色配置或 `AgentSpec.defaultModel` 提供有效模型 |
| DSH | `provider/model` | 进程级 `--patch` | 需完整 `provider/model`（如 `deepseek-official/deepseek-flash`），不改用户配置，需有效模型 |
| Gemini | `--model` | 不支持 | 仅支持模型参数 |
| Grok Build | `--model` | 不支持 | 省略模型时使用 Grok Build 的默认模型 |
| OpenCode | `run -m provider/model` | 不支持 | 省略模型时沿用 OpenCode 的配置 |

可用 `steam team --set-workers grok,opencode --worker-model 'opencode=provider/model'`
选择这两个 Worker，并将 `provider/model` 换成当前 OpenCode 可用的模型。请在各 CLI
中配置登录；若 OpenCode 使用 OpenAI 环境变量认证，请显式选择 `openai/<model>`，
通过环境变量提供 `OPENAI_API_KEY`，不要把密钥写入 `team.json`。

自定义 `AgentSpec` 可通过可选的 `effort` 字段声明参数格式（例如 `{"syntax":"FLAG","flag":"--effort","values":["low","high"]}`），未声明时沿用默认行为。

别名（`kiro-cli` -> `kiro`、`cursor-agent` / `cursor-cli` -> `cursor`、`claude-code` -> `claude`）会自动归一化为规范 ID。同一配置层内重复指定同一规范 ID 的同一字段会被拒绝。

### 并发上限、模型备选链与失败降级

- **Worker 并发上限**：`steam team --worker-limit AGENT=N`（可重复，`N >= 1`）把 `workerLimits` 写入 `team.json`。每个波次对该 Worker 的任务数不超过 `N`，总数也不超过 `maxParallelWorkers`。
- **模型备选链**：在 `workerOptions` / `coordinatorOptions` 中设置 `fallbackModels`，或使用 `--worker-fallback-models AGENT=M1,M2` / `--coordinator-fallback-models AGENT=M1,M2`。遇到限流或配额错误时，仅对该 `(agent, model)` 记录冷却，并在同一 CLI 内换用下一个模型；只有备选链全部耗尽才切换到其他 CLI。
- **临时错误重试**：超时与网络错误会在同一 Agent 和模型上最多重试 2 次。`CODE` 重试时提示词会要求 Worker 先查看 `git status` 与 `git log`，从已有 Worktree 进度继续。鉴权、模型无效、限流与配额错误不会在同一模型上重试。
- **失败降级**：某 Agent 最近 5 次 `CODE` 中失败 3 次，会写入 `worker-failures.json` 并降级 10 分钟（可用 `STEAM_WORKER_FAILURE_WINDOW`、`STEAM_WORKER_FAILURE_THRESHOLD`、`STEAM_WORKER_DEMOTION_SECONDS` 调整）。降级的 Worker 最后才被选用，`steam team` 会显示当前降级状态。
- **交互式提问总预算**：所有只读的 EXPLORE 提问（`steam ask`、`/ask`，以及 `steam "<问题>"` 或 `steam run` 自动路由到只读回答路径的纯提问）在总预算用尽后不再尝试其余候选（默认为 `--timeout` 的两倍，可用 `STEAM_INTERACTIVE_BUDGET_SECONDS` 以秒为单位覆盖）。`--timeout` 限制单次 CLI 尝试，该预算限制整次提问。超时的 CLI 不会原地重试，而是换下一个候选。若重试退避耗尽了预算，返回最后一次真实失败，而不是合成的超时。它是近似值，不是严格的墙钟上限：每次尝试至少 1 秒，被终止的进程可能还需几秒退出，输出排空也可能略增耗时。

## 对话式入口（可选 DeepSeek）

设置 `DEEPSEEK_API_KEY` 后，**仅 REPL 中的自然语言输入**会先发给 DeepSeek。单次命令（如 `steam "<目标>"`）不变，不会走该入口。结果是 `CHAT`（显示回复后本轮结束）或 `PLAN`（校验通过后先确认，再把整理好的目标交给 Coordinator）。提问、征求方案和含糊请求保持 `CHAT`。`/ask`、`/direct`、`/plan` 会跳过当次入口调用；`/run <目标>` 也不经 DeepSeek，直接进入同一确认后再交给 Coordinator。确认提示下的纯是/否仍不调用 DeepSeek。若在确认时明确追问（例如 `/run` 之后），会把当前待确认目标与该问题作为当次上下文发给 DeepSeek，以便回答或修订目标，但不会因此开工；只有明确确认后才会启动 Worker。普通自然语言输入都会立即打印并 flush 一条回执；仅在有密钥时才会流式显示模型回复。完整响应通过校验之前不会开始规划或启动 Worker。

**请在本机设置密钥，不要写进聊天或仓库文件。** 以下在 macOS 的 zsh（及 bash）中可隐藏输入，且不会把密钥写入 Shell 历史（请粘贴你自己的密钥，勿使用示例值）：

```sh
printf 'DEEPSEEK_API_KEY (hidden): '
read -rs DEEPSEEK_API_KEY
printf '\n'
export DEEPSEEK_API_KEY
steam
```

如需长期生效，请把 `export` 放进只有自己可读的启动文件（例如 `chmod 600`），或使用系统的密钥存储。不要把密钥粘贴到与 Steam 或任何助手的对话里，也不要提交到仓库。

**子进程不会收到该密钥。** Steam 启动任何可能运行 Agent 或仓库代码的进程（Coordinator / Worker CLI、Agent 版本探测、Git）前，只会移除环境变量 `DEEPSEEK_API_KEY` 以及 Steam 保留的收件箱凭据 `STEAM_INBOX_OPERATOR_TOKEN` / `STEAM_INBOX_ACK_SECRET`，其余变量（含各服务商配置）原样传递。若某个 Agent CLI 本身使用 DeepSeek（例如 `dsh` 搭配 `deepseek-official/...` 模型），需要为它单独完成登录或服务商配置（如其自身配置文件或另一个变量名），它不会从 Steam 的环境中继承入口密钥。

**发送给 DeepSeek 的内容**（`https://api.deepseek.com/chat/completions`，HTTPS）：

- 入口系统提示词、当前 REPL 会话中的先前对话，以及你的最新消息（最新指令完整保留；先前对话按字符计，上限约 24,000）；
- 工作区 `docs/` 下 Markdown（`*.md`）内容，按路径顺序最多 32,000 个字符。

不会新增跨工作区的全局持久化用户对话记录。源码、`docs/` 之外的文件、`.steam/` 与环境变量不会发送。密钥只出现在 `Authorization` 请求头。斜杠命令会跳过当次入口调用，但并非永久私密通道：后续自然语言轮次仍可能把先前已记录的会话回复（例如 `/ask` 或已完成的执行结果）作为上下文发送；确认阶段的明确追问会把待确认目标与该问题发给 DeepSeek。入口轮次中输入的内容会发给 DeepSeek；想跳过当次调用可用斜杠命令，并避免在确认追问中写入机密。

**未设置密钥时**不会向 DeepSeek 发送任何内容；普通输入仍会先打印回执，然后按以往逻辑直接交给编排器，纯提问由探查类 Agent 回答，其余进入规划与执行。空白密钥视为未设置。若 DeepSeek 不可用或返回错误，本轮只显示简短失败提示且不记入会话，可重试或使用 `/run <目标>`。

详细说明：[architecture](docs/architecture.md)、[agents](docs/agents.md)、[router](docs/router.md)。

## Worker 隔离

Worker（`CODE` 与只读 `DESIGN` 阶段）不会继承 `GH_TOKEN`、`AWS_*`、`NPM_TOKEN`、`SSH_AUTH_SOCK` 等宿主机凭据，并受禁用清单约束：破坏性的 Git/GitHub 操作、嵌套启动 Agent CLI、修改宿主机配置文件。`DEEPSEEK_API_KEY`、`STEAM_INBOX_OPERATOR_TOKEN` 与 `STEAM_INBOX_ACK_SECRET` 对所有子进程都会移除（所属任务的 CODE Worker 只会收到 Steam 为它设置的 ACK 凭据）。内置 CLI 保留各自的认证变量（`claude` 在 `CLAUDE_CODE_USE_BEDROCK` / `CLAUDE_CODE_USE_VERTEX` 为真时额外保留 `AWS_*` / `GOOGLE_APPLICATION_CREDENTIALS`；`gemini` 与 `agy` 仅在 `GOOGLE_GENAI_USE_VERTEXAI` 为真时保留 `GOOGLE_APPLICATION_CREDENTIALS` 与 `GOOGLE_CLOUD_QUOTA_PROJECT`）；需要更多变量时，可在 `agents.json` 中设置 `passEnv`、使用 `STEAM_PASS_ENV=NAME,PREFIX_*`，或为单个 Agent 设置 `"envScrub": "OFF"`。`claude`、`agy`、`gemini` 使用原生禁用参数，`codex` 依赖沙箱，其余 CLI 使用 Prompt 约束。项目级 `.steam/agents.json` 只能追加禁用规则，其中的 `envScrub`、`passEnv` 与空禁用清单会被忽略。对内置 Agent ID，项目文件也不能修改可执行文件、参数模板或特长分。读取自身已存凭据的 Shell 程序（如 `gh`）只受已匹配的命令前缀约束。对凭据目录的 Shell 读取（如 `cat ~/.ssh*`）按尽力而为方式拒绝，引号或 `$HOME` 写法可能绕过。这些措施是纵深防御，不是安全边界。`steam agents` 会显示各 Agent 的隔离状态。详见 [docs/agents.md](docs/agents.md#isolation)。

## 核心特性

1. **零配置自动发现 (`steam agents` / `steam doctor`)**
   - 扫描本机 CLI、版本与 `PLAN` / `DESIGN` / `CODE` / `REVIEW` / `EXPLORE` / `JUDGE` 能力矩阵，支持 `--probe` 并发实测。内置 `cursor` 直接调用官方独立 CLI `cursor-agent`（不走 IDE shim `cursor agent`，也不使用 `~/.local/bin/agent`），并额外搜索 `/Applications/Cursor.app/Contents/Resources/app/bin`。
2. **Coordinator-Worker 团队 (`steam team`)**
   - 固定 Coordinator 做规划与审查，Worker 池按 `assignedWorker` 接编码任务。`steam team` 展示当前 Coordinator、故障转移链，以及每个 Worker 的健康状态和特长分。
3. **共享项目 / 全局规则 (`steam rules`)**
   - 可选的 `~/.config/steam/rules.md`（或 `$XDG_CONFIG_HOME/steam/rules.md`）与 `<repo>/.steam/rules.md` 会自动组装进设计（`DESIGN`）、Worker（`CODE`）与审查（`REVIEW`）提示词。全局在前、项目在后；`steam review` 若发现工作区 `.steam/rules.md`（含符号链接目标）已被审查 diff 修改，则忽略工作区副本并改用可信的 `baseRef` 版本；在干净工作区回退审查 `HEAD` 时改用 `HEAD^`（绝不用正在审查的 `HEAD` 本身）。`steam rules` / `/rules` 可查看生效来源与文本。超长内容会截断并标注 `...[truncated]`。
4. **DESIGN 阶段门控**
   - 复杂任务可先只读产出设计提案，写入 `.steam/runs/<runId>/<taskId>.design.md`，经 Coordinator `APPROVE`/`REVISE` 后再编码。含大写字母、非 ASCII 字符、特殊字符或前导点的运行和任务 ID 会追加短哈希后缀，以减少文件名冲突。每次运行的设计产物可在 `.steam/runs/` 中查阅，目录内容由 `.steam/runs/.gitignore` 忽略。`--require-design` / `--skip-design` 可强制或跳过；`--max-design-rounds` 默认 3。简单任务零开销直达 `CODE`。单 Agent 安装（设计者与审查者只能是同一 CLI）在 AUTO 模式下会告警并跳过设计门控以免卡死；`--require-design` 则失败并提示使用 `--skip-design`。
5. **429 / 配额耗尽自动熔断 (`FailoverExecutor` + `CooldownStore`)**
   - 识别 HTTP 429、`RESOURCE_EXHAUSTED`、配额窗口（如 `Resets in 1h36m25s`）、鉴权失效（含 Cursor 的 `Authentication required` / `cursor_api_key`）与超时，持久化冷却并切到下一顺位健康 CLI。
6. **Git Worktree 隔离 + Coordinator 审查**
   - Worker 在临时 Worktree 提交后，由 Coordinator（若与作者同身份则退回异构交叉审查）审 Diff。`REVISE` 打回返工，`APPROVE` 后合入当前分支。
7. **结构化 Worker 退出协议 + 卡死环路升级**
   - Worker 必须以 stdout 最后一行 `STEAM_STATUS: READY: …` / `STEAM_STATUS: QUESTION: …` / `STEAM_STATUS: BLOCKED: …` / `STEAM_STATUS: FAILED: …` 结束（以最后一个标记为准）。`CODE` 的写权限限定在任务 Worktree 内，因此 Steam 不会要求 Worker 把状态文件写到其他位置。`QUESTION` 由 Coordinator 在临时 scratch 目录只读澄清后同 Worktree 续跑（每任务最多 2 轮），多行回答最多保留 8,000 个字符原样交给 Worker，空白回答会停止任务；`BLOCKED`/`FAILED` 或重复相同审查意见时，仅在 Coordinator 返回非空引导时做一次诊断重试，若仍重复或引导为空则立刻停任务并保留分支/Worktree，绝不静默批准合入，也不盲目耗尽审查轮次。`steam race` 只会提交、评审或采纳 `READY` 的参赛方案。格式错误的显式 `STEAM_STATUS` 标记即便退出码为 `0` 也会判定为 `FAILED`。不含 `STEAM_STATUS` 标记且首行没有裸状态的传统零退出码输出仍会判定为 `READY`。
8. **DAG 并发与多 CLI 竞速 (`steam race`)**
   - 无文件冲突的子任务用虚拟线程并行推进。`steam race` 让多个 CLI 同时解题，由独立裁判择优合入。
9. **统一的 stderr 徽章（`agent:phase`）**
   - 启动、重试、失败、规划完成、审查修订/通过以及竞速参赛完成等真实 agent+phase 成对输出共用同一 `agent:phase` 格式（如 `cursor:code`、`claude:review`、`cursor:design`）。`task:t1`、`git:merge`、`race`、`race:winner` 等任务 ID / 工作流标签保持独立。

## 安装

### Homebrew（默认推荐）

适用于 macOS（Apple Silicon 与 Intel）以及已安装 Homebrew 的 Linux 环境。Homebrew 会自动提供 Java 21；Maven 仅在构建阶段使用。

```sh
brew tap teramoby/steam https://github.com/teramoby/steam.git
if brew command trust >/dev/null 2>&1; then brew trust --formula teramoby/steam/steam; fi
brew install teramoby/steam/steam
steam --help
st --version
```

如果 Homebrew 的 `bin` 目录尚未加入 `PATH`，请按 Homebrew 的 `shellenv` 提示进行配置。

**升级：**

```sh
brew update
brew upgrade teramoby/steam/steam
```

**卸载：**

```sh
brew uninstall teramoby/steam/steam
brew untap teramoby/steam # 可选
```

### 从 GitHub 源码安装（无 Homebrew）

**前置条件：** Git、JDK 21+（配置 `JAVA_HOME` 或确保 `java` 在 `PATH` 中），以及 Maven 3.9+（仅构建时需要）。

```sh
git clone https://github.com/teramoby/steam.git
cd steam
mvn -B clean package
sh scripts/install.sh
```

`scripts/install.sh` 默认安装前缀为 `$HOME/.local`，并在 `<prefix>/bin` 下创建 `steam` 与 `st` 链接（例如 `$HOME/.local/bin/steam` 与 `$HOME/.local/bin/st`）。如需自定义前缀，可传入绝对路径：`sh scripts/install.sh /absolute/prefix`。

在当前会话中将安装目录的 `bin` 加入 `PATH`：

```sh
export PATH="$HOME/.local/bin:$PATH"
```

请将等效的 `PATH` 配置持久化到你的 Shell 启动文件以及子进程或定时任务环境中，确保新进程可直接找到 `steam` 与 `st`，不要使用 Shell 别名（alias）。

**验证：**

```sh
steam --help
st --version
```

**升级：** 在源码目录中执行：

```sh
git pull --ff-only
mvn -B clean package
sh scripts/install.sh # 如使用了自定义前缀，请传入相同的 /absolute/prefix
```

**卸载：** 在源码目录中执行 `sh scripts/install.sh --uninstall`（如使用了自定义前缀，请传入相同的 `/absolute/prefix`）。构建并安装完成后，已安装的 CLI 可独立于源码目录运行；若源码目录已删除，可从对应版本重新获取 `scripts/install.sh` 执行卸载。

### 说明

- 卸载不会删除 `~/.config/steam/` 中的用户配置及仓库内的 `.steam/` 目录。
- 请在目标项目的 Git 仓库目录中运行 `steam` / `st`。

## 快速上手

```bash
# 查看 / 保存团队：Coordinator、故障转移链、Worker 池的健康状态与特长分
# 可用模型取决于账号，Kiro 可运行 kiro-cli chat --list-models 查看，其余 <...> 请替换为对应模型 ID
steam team
steam team --set-coordinator agy --set-workers kiro-cli,cursor,codex --set-backups claude,codex \
  --coordinator-model 'agy=<agy-model>' \
  --coordinator-model 'codex=<codex-coordinator-model>' --coordinator-effort codex=high \
  --worker-model kiro-cli=claude-haiku-5.5 --worker-effort kiro-cli=low \
  --worker-model 'codex=<codex-worker-model>' --worker-effort codex=medium
steam team --set-coordinator claude --set-workers kiro --global
steam team --reset

# 单条任务：Coordinator 拆解，Workers 在隔离 Worktree 编码，审查通过后合入
steam "为 StringUtils 增加空安全处理并补齐单元测试"
steam --coordinator agy --workers kiro-cli,codex \
  --coordinator-model 'agy=<agy-model>' \
  --worker-model kiro-cli=claude-haiku-5.5 --worker-effort kiro-cli=low \
  --worker-model 'codex=<codex-worker-model>' --worker-effort codex=medium \
  "把默认端口改为 9090"

# 单任务直跑（跳过拆解）
steam --direct "把配置文件中的默认端口改为 9090"

# 多 CLI 竞速。默认前 2 名在各自 Worktree 同时实现，裁判择优合入
steam race --top 2 "实现一个高性能线程安全 LRU 缓存并附带边界测试"

# 对当前工作区变更做审查（优先使用 Coordinator）
steam review

# 查看注入到 CODE / REVIEW 提示词中的共享全局 / 项目规则
steam rules
steam rules --json

# 429 冷却名单
steam cooldowns
steam cooldowns --clear

# 执行期间，在另一终端给任务补充、撤回指令并查看确认状态（签名需要经 stdin 传入操作员令牌，见下文）
your-secret-tool read steam-operator-token | steam run --operator-token-stdin "<目标>"
your-secret-tool read steam-operator-token | steam tell --operator-token-stdin task-1 "保留旧配置兼容性"
your-secret-tool read steam-operator-token | steam inbox --operator-token-stdin --withdraw task-1 2
steam inbox
steam inbox task-1 --run RUN_ID --json

# 交互会话：/team /coordinator /workers /rules /tell /withdraw /inbox /race /review /prefer
steam

# bash/zsh 补全
source <(steam completion)
```

未登录的 Cursor CLI（`Error: Authentication required. Please run 'cursor agent login' first.`）会记为 `AUTH_REQUIRED` 并自动换下一个健康 CLI，而不是把整次任务打失败。

## 任务收件箱与操作员令牌

`steam tell`、`steam inbox --withdraw <taskId> <seq>` 以及 REPL 的 `/tell`、`/withdraw` 会签名写入任务收件箱，必须提供操作员凭据；`steam inbox` 与 `/inbox` 只读查看，无需凭据。

在另一终端运行 `steam inbox` 时，命令经本机回环代理向正在运行的进程查询，无需令牌。运行中的 Coordinator 自行计算 ACK 状态，可能刷新收件箱镜像，再返回状态；这条路径没有任何签名权限。代理不可用时，无法从其他终端以受支持的方式查看状态，`.steam/runs/` 下的收件箱文件仅供参考。

1. 默认情况下（`steam "<目标>"`、不带 `--operator-token-stdin` 的 `steam run`，以及所有 REPL 运行），Steam 为每次运行生成仅存在于本进程内存中的凭据：只有启动该运行的 REPL 会话能凭其进程内持有的注册用 `/tell`、`/withdraw` 签名，其他终端和其他 REPL 都无法签名。
2. 若需要让其他终端签名，请在启动运行时显式经 stdin 传入令牌。令牌为 32 到 1024 个可见 ASCII 字符，建议用安全随机源生成后直接存入你信任的密钥存储，再通过管道读取（不要写进仓库、聊天、命令行参数、环境变量或日志）：

   ```sh
   openssl rand -hex 32 | your-secret-tool store steam-operator-token
   your-secret-tool read steam-operator-token | steam run --operator-token-stdin "<目标>"
   ```

   `your-secret-tool` 代表你自己的密钥存储命令。Steam 只读取 stdin 的第一行（有长度上限），读完即关闭 stdin，然后才加载团队并启动 Coordinator / Worker 进程。令牌过短、过长或含非法字符时，Steam 以用法错误退出，不会开始编排，错误信息也不包含令牌。运行只在 Coordinator 进程内存中保存操作员身份，Steam 不会为它写入令牌、校验值或密钥文件。使用 `--operator-token-stdin` 时，若运行无法绑定回环代理，会在任何 Worker 执行前失败。默认的进程内 REPL 在无法绑定回环接口时仍可运行；此时只有该 REPL 会话能为运行签名，其他终端无法查看其状态。
3. 在另一终端签名时，同样经 stdin 传入同一个令牌（Steam 不接受命令行参数形式的令牌）：

   ```sh
   your-secret-tool read steam-operator-token | steam tell --operator-token-stdin task-1 "保留旧配置兼容性"
   your-secret-tool read steam-operator-token | steam inbox --operator-token-stdin --withdraw task-1 2
   ```

   命令通过仅监听本机回环接口、只在运行期间存在的代理连接正在运行的 Coordinator。它针对本次请求的挑战计算证明，只发送该证明，令牌本身不会被传输。令牌缺失或不匹配时 Steam 拒绝签名；运行结束后的签名请求同样会被拒绝。

   如果命令已发出请求后连接中断，运行可能已经记录了该请求。请勿盲目重试：先用 `steam inbox` 查看，只有在指令或撤回记录确实不存在时才重新发送。
4. Worker 无法 ACK 的指令，可在任务仍在运行时撤回（见上例）。撤回会写入一条签名记录，可重复执行，不会复用序号；已 ACK 的指令不能撤回。重复撤回不会再次签名，但会重建此前写入失败的收件箱镜像；记录已写入任务日志而镜像写入失败时，错误信息会给出已持久化的序号，请勿重发。`steam inbox` 会显示 `WITHDRAWN`、撤回数量与 `closed` 状态。
5. 已签名的任务日志只归正在运行的 Steam 进程所有，该进程内的逐任务锁串行化日志读写与合入。任务合入前，Steam 在该锁内确认没有待处理指令，并确认已签名的任务日志仍与运行固定在内存中的摘要一致，再持久化关闭该任务收件箱，然后执行合并；日志记录缺失或被改动、或关闭失败时不合并，并保留分支与 Worktree。关闭后的追加和撤回都会被拒绝。

**保护范围：** 运行的签名与 ACK 根密钥以及操作员身份只存在于 Coordinator 进程内存中。因为不存在密钥文件，即使是同一用户运行的进程也无法通过读取文件获得它们。这不能防御能够跟踪或检查 Coordinator 进程内存的进程；如果主机允许同一用户跟踪其他进程，请用真正的操作系统隔离运行 Worker，例如独立用户、容器或虚拟机。运行结束时，Steam 会撤销代理与内存中的状态，此后任何人都无法再为该运行签名或查询其状态。`.steam/runs/` 下留下的收件箱文件仅供参考，Steam 不会离线校验它们，也不会据此恢复运行。

**迁移说明：** `STEAM_INBOX_OPERATOR_TOKEN` 环境变量不再授予任何权限。在 Linux 等平台上，同一用户运行的 Worker 可能读取父进程的初始环境，仅清理子进程环境并不足以保护它。Steam 启动运行时不再读取它，`steam tell`、`steam inbox --withdraw` 与 REPL 也不会用它签名。请从 Shell 启动文件和环境中移除该变量，改用上面的 `steam run --operator-token-stdin` 与 `--operator-token-stdin` 管道方式。Steam 仍会把该变量名视为保留名，从所有子进程中移除，并拒绝 Profile 或透传规则设置它。

Worker 的 ACK 凭据（`STEAM_INBOX_ACK_SECRET`）只通过所属任务 CODE Worker 的环境变量传递，提示词中只出现变量名。Worker 通过隐藏的辅助命令 `steam ack --inbox <收件箱路径> <序号> <摘要>` 记录 ACK：该命令只从环境变量读取所属任务的 ACK 凭据，在 ACK 文件自身的文件锁内写入绑定运行、任务、序号、指令令牌、时间戳与摘要的逐条 HMAC 证明，凭据本身不会写入 ACK 文件；手写、复制原始凭据或使用其他任务凭据的 ACK 行一律无效。详见 [architecture](docs/architecture.md#mid-run-task-inbox)。

## 串行合并队列

审查本地分支后，在集成工作区运行 `steam queue add <branch> [--base main] [--priority] [--summary "..."]`。用 `steam queue list [--json]` 查看队列，并通过 `steam queue` 的 `hold <id> [--reason "..."]`、`release <id>`、`priority <id> [--clear]` 和 `remove <id>` 管理条目。优先条目先处理；挂起条目保留原位置，不阻塞后续条目。

`steam queue run [--all] [--json]` 逐项验证，通过后快进本地目标分支。刷新和检查在临时工作区内进行，不改源分支；若分支头变动、刷新冲突、补丁变化或检查失败，条目会挂起。分支变更后请重新审查，再移除旧条目并重新入队。可选的 `.steam/checks.json` 使用参数数组，例如 `{"checks":[["mvn","-B","test"]]}`。每条检查最多运行 10 分钟；检查会执行本地项目代码，临时工作区并非沙箱，请在可信的工作区运行。

## 巡检与 Worker 停滞检测

在集成工作区运行 `steam patrol`，只读检查陈旧或可清理的 worktree、未结束的运行、冷却中的 Worker 和合并队列。`--stale-minutes` 可调整默认的 60 分钟阈值，`--max-lines` 可调整默认的 15 行上限。显式传入 `--github` 才检查开放 PR 的合并冲突和失败检查。`steam patrol --watch 30 --json` 每次输出一个 JSON 对象，可用 `--max-iterations` 限制采样次数。`--summarize` 可选，只把发现的类别和固定建议传给禁用工具的 Claude Code Haiku，并将建议输出到 stderr。持续监测时，只有存在警告或严重问题，且其级别、类别和对象组成的集合与上次总结不同时，才会再次调用。

运行 `steam run --stall-timeout 60 "任务"` 后，若 Worker 连续 60 秒没有 stdout 或 stderr 输出，Steam 会终止该进程树并尝试切换 Worker。默认不启用此检测，单步硬超时仍由 `--timeout` 控制。

## 自定义 CLI

可在 `~/.config/steam/agents.json` 注册本地 CLI，或覆盖内置参数；项目 `.steam/agents.json` 只能为已有 Agent 追加禁用规则，未知 id 会被跳过并给出警告。内置 id 仍是 `cursor`，实际可执行文件是 `cursor-agent`。别名 `cursor-cli` 与 `cursor-agent` 都会解析为 `cursor`。

### 多账号 / 多 Profile 轮换

同一个 `executable` 可以在用户级 `~/.config/steam/agents.json` 中注册多个条目，每个条目拥有独立的 `id`、独立的配额冷却，并在 `steam agents` 与 `steam team` 中分别显示。可选字段 `env`（该 Agent 进程的环境变量，`~/` 开头的值会展开为用户主目录，不允许 `DEEPSEEK_API_KEY`、`STEAM_INBOX_OPERATOR_TOKEN` 与 `STEAM_INBOX_ACK_SECRET`）与 `extraArgs`（插入在子命令之后、模型与模板参数之前，例如 `["--settings", "~/.claude/settings.json.alt"]`）用于选择 Profile。`env` 设置 `CLAUDE_CONFIG_DIR` 时，会先移除继承的 Claude 登录令牌变量。Steam 不会读取这些设置文件，也不会在输出中打印 `env` 的值；项目级 `.steam/agents.json` 中的 `env` 与 `extraArgs` 会被忽略。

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

`claude-a` 触发 429 / `usage_limit_reached` 时只有 `claude-a` 进入冷却，故障转移会带着原提示切换到 `claude-b`：

```bash
steam team --set-coordinator claude-a --set-backups claude-b
```

## Pull request 审查

ReviewBot 已配置为审查来自本仓库的非草稿 PR；Codex 已配置为在每次推送时自动审查所有 PR。支持的触发方式和审查边界见[自动审查配置与命令](.github/REVIEWBOT.md)。

使用审查结论前，请[核对审查结果及对应提交](.github/REVIEWBOT.md#checking-a-review)。记录了触发事件或构建成功，并不代表模型审查已完成。

GitHub issue 与 PR 沟通统一使用英语。

## License

[Apache License, Version 2.0](LICENSE).

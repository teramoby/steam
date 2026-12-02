# steam — Multi-LLM CLI Orchestrator

**简体中文** | [English](README.en.md)

[steam](https://github.com/teramoby/steam) 是一个基于 **Java 21 + Picocli + Virtual Threads** 的多 LLM CLI 协同编排工具，采用 **Coordinator-Worker** 团队架构。

产品网站：[Steam Beta](https://steam.speedle.io/) · [中文介绍](https://steam.speedle.io/zh/)

**Coordinator**（`claude`、`agy`、`kiro`、`codex`、`cursor`，或 `auto`）负责 `PLAN` / `EXPLORE` / `REVIEW` / `JUDGE`：拆解目标、把每个子任务的 `assignedWorker` 指派给最合适的 Worker，并审查 Worker 的 Diff。**Workers** 只在隔离 Git Worktree 里执行 `CODE`。主 Coordinator 遇到 **HTTP 429 / `RESOURCE_EXHAUSTED` / 配额耗尽 / 超时 / 鉴权失败** 时，按故障转移链自动切换到备用 Coordinator，无需人工接手。

本机自动发现并驱动 `claude`、`codex`、`cursor`（官方独立二进制 `cursor-agent`）、`kiro-cli`、`agy`、`gemini`、`dsh` 以及 `~/.config/steam/agents.json` 里注册的自定义 CLI。

## Coordinator-Worker

| 角色 | 阶段 | 行为 |
| --- | --- | --- |
| Coordinator | `PLAN` `EXPLORE` `REVIEW` `JUDGE` | 按特长拆任务、指定 `assignedWorker`、审查 Worker Diff。429 时备用 Coordinator 接管。 |
| Worker | `CODE` | 在独立 Git Worktree 中改代码。指定 Worker 限流时，在 Worker 池内自动故障转移。 |

配置优先级：`CLI flags` (`--coordinator` / `--workers`) > `<repo>/.steam/team.json` > `$XDG_CONFIG_HOME/steam/team.json`（默认 `~/.config/steam/team.json`）> `auto`。

```json
{
  "coordinator": "agy",
  "backupCoordinators": ["claude", "codex"],
  "workers": ["kiro", "cursor", "codex"],
  "maxParallelWorkers": 3
}
```

## 核心特性

1. **零配置自动发现 (`steam agents` / `steam doctor`)**
   - 扫描本机 CLI、版本与 `PLAN` / `CODE` / `REVIEW` / `EXPLORE` / `JUDGE` 能力矩阵，支持 `--probe` 并发实测。内置 `cursor` 直接调用官方独立 CLI `cursor-agent`（不走 IDE shim `cursor agent`，也不使用 `~/.local/bin/agent`），并额外搜索 `/Applications/Cursor.app/Contents/Resources/app/bin`。
2. **Coordinator-Worker 团队 (`steam team`)**
   - 固定 Coordinator 做规划与审查，Worker 池按 `assignedWorker` 接编码任务。`steam team` 展示当前 Coordinator、故障转移链，以及每个 Worker 的健康状态和特长分。
3. **429 / 配额耗尽自动熔断 (`FailoverExecutor` + `CooldownStore`)**
   - 识别 HTTP 429、`RESOURCE_EXHAUSTED`、配额窗口（如 `Resets in 1h36m25s`）、鉴权失效（含 Cursor 的 `Authentication required` / `cursor_api_key`）与超时，持久化冷却并切到下一顺位健康 CLI。
4. **Git Worktree 隔离 + Coordinator 审查**
   - Worker 在临时 Worktree 提交后，由 Coordinator（若与作者同身份则退回异构交叉审查）审 Diff。`REVISE` 打回返工，`APPROVE` 后合入当前分支。
5. **DAG 并发与多 CLI 竞速 (`steam race`)**
   - 无文件冲突的子任务用虚拟线程并行推进。`steam race` 让多个 CLI 同时解题，由独立裁判择优合入。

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
steam team
steam team --set-coordinator agy --set-workers kiro,cursor,codex --set-backups claude
steam team --set-coordinator claude --set-workers kiro --global
steam team --reset

# 单条任务：Coordinator 拆解，Workers 在隔离 Worktree 编码，审查通过后合入
steam "为 StringUtils 增加空安全处理并补齐单元测试"
steam --coordinator agy --workers kiro,cursor "把默认端口改为 9090"

# 单任务直跑（跳过拆解）
steam --direct "把配置文件中的默认端口改为 9090"

# 多 CLI 竞速。默认前 2 名在各自 Worktree 同时实现，裁判择优合入
steam race --top 2 "实现一个高性能线程安全 LRU 缓存并附带边界测试"

# 对当前工作区变更做审查（优先使用 Coordinator）
steam review

# 429 冷却名单
steam cooldowns
steam cooldowns --clear

# 交互会话：/team /coordinator /workers /race /review /prefer
steam

# bash/zsh 补全
source <(steam completion)
```

未登录的 Cursor CLI（`Error: Authentication required. Please run 'cursor agent login' first.`）会记为 `AUTH_REQUIRED` 并自动换下一个健康 CLI，而不是把整次任务打失败。

## 自定义 CLI

可在 `~/.config/steam/agents.json` 或项目 `.steam/agents.json` 注册本地 CLI，或覆盖内置参数。内置 id 仍是 `cursor`，实际可执行文件是 `cursor-agent`。别名 `cursor-cli` 与 `cursor-agent` 都会解析为 `cursor`。

## Pull request 审查

ReviewBot 已配置为审查来自本仓库的非草稿 PR；Codex 已配置为在每次推送时自动审查所有 PR。支持的触发方式和审查边界见[自动审查配置与命令](.github/REVIEWBOT.md)。

使用审查结论前，请[核对审查结果及对应提交](.github/REVIEWBOT.md#checking-a-review)。记录了触发事件或构建成功，并不代表模型审查已完成。

GitHub issue 与 PR 沟通统一使用英语。

## License

[Apache License, Version 2.0](LICENSE).

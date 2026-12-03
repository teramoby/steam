# Automated pull-request review

Steam uses ReviewBot and Codex for automated GitHub pull-request reviews. Reviews and replies are written in English.

## ReviewBot

This implementation is ported from [teramoby/speedle-hub at e5a9143](https://github.com/teramoby/speedle-hub/tree/e5a9143a9c623d47fea39800dec536f69bcf8c32), retaining its trusted workflow stages, response validation and regression tests. The original Pavu Apache 2.0 attribution is preserved in `.github/codex/PAVU-LICENSE.txt` and `PAVU-NOTICE.txt`. Steam adapts the prompts, review markers and runner routing.

Opening, updating, reopening or marking a same-repository PR ready starts automatic review. Draft and fork PRs are skipped. Each head commit receives a formal `COMMENT` review identifying the commit and actual model. Existing results suppress duplicate reviews for the same head.

The PR-event workflow is a pointer only: it has no checkout, secrets or token scopes. A `workflow_run` workflow from the default branch revalidates the authoritative PR, its repository and its current head before analysis. It fetches Git objects to construct a static diff; it does not check out, build or execute PR code. Authorization and publication run on GitHub-hosted `ubuntu-24.04`. Model analysis selects Linux runners specifically from the existing `aliyun-reviewbot` group, because the first GitHub-hosted run timed out while connecting to Ark. This route is independent of the configured provider and applies to both automatic reviews and collaborator commands.

GitHub may hold a new or changed privileged workflow for approval. A maintainer should inspect the trusted default-branch workflow before approving that run. Keep this platform protection enabled; approval is separate from model analysis succeeding.

The analysis job has read-only repository and PR permissions. Its report is validated and scanned for available secret values before it is handed off through a same-run artifact. A separate publication job holds PR-write permission and revalidates the report's identity and head before publishing.

Collaborators with write, maintain or admin permission can request:

```text
@reviewbot review
@reviewbot review focus on worker lifecycle and worktree isolation
@reviewbot recheck
@reviewbot explain why this change could race
```

Commands work in ordinary PR comments and code-line discussions, including drafts. The trusted command workflow re-fetches the comment, authorizes the human commenter and captures the current PR head. Repeated delivery of the same command is handled once.

### Configuration

The active provider is DeepSeek. The repository variable `REVIEWBOT_PROVIDER=deepseek` selects it, and requests go to the DeepSeek chat-completions API with the `DEEPSEEK_API_KEY` secret. Credentials remain in GitHub Actions secrets.

The effective model is `deepseek-flash`, the adapter default in `.github/codex/reviewbot_deepseek.py`. `DEEPSEEK_REVIEW_MODEL` can override it. The DeepSeek provider uses a single model with no fallback chain; the Ark-only `ARK_REVIEW_*` variables do not apply to it.

The Ark provider remains available in the framework. Setting `REVIEWBOT_PROVIDER=ark`, or leaving the variable empty, selects it with the `ARK_API_KEY` secret and the inherited model chain `kimi-k3.1-pro`, `deepseek-v4.1-flash`, then `glm-5.3`. `ARK_REVIEW_MODELS` can select a supported Ark chain.

Model response validation, bounded transport retries and output-limit handling remain in the shared helper implementation. Failed or incomplete analysis is not published as a clean review. ReviewBot does not approve, request changes or merge through GitHub's merge controls.

### Checking a review

Match the head commit and actual model shown in the formal ReviewBot `COMMENT` review to the PR revision you intend to merge. A successful PR-event pointer only confirms that the event was recorded; it does not establish that model analysis or publication succeeded. If a review is missing, inspect the downstream **ReviewBot** run, including its analysis and publication jobs. Treat a failed, cancelled or approval-pending run as incomplete.

HTTP failures report the status and, when recognized, a fixed allowlisted provider error code. Provider messages and response bodies stay out of logs. For example, `InvalidSubscription` identifies an account subscription problem without disclosing the account identifier from the error message.

### Local checks

```bash
python3 -I -m unittest discover -s .github/codex/tests
node --test .github/codex/tests/reviewbot_github.test.js
actionlint .github/workflows/reviewbot*.yml
```

The ReviewBot tests workflow runs the helper suites on relevant pull requests.

## Codex

Codex repository settings enable automatic code review for all pull requests on every push. Repository review guidance is in `AGENTS.md`. A collaborator can also request a review with:

```text
@codex review
```

Codex's cloud GitHub integration runs independently of the ReviewBot GitHub Actions workflows. Review findings complement the repository's CI checks.

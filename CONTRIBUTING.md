# Contributing to steam

Thanks for contributing to [steam](https://github.com/teramoby/steam) — a multi-LLM CLI orchestration engine with Coordinator-Worker teams.

## Prerequisites

- **JDK 21+**
- **Maven 3.9+**

## Build & test

```bash
mvn clean test package
```

This compiles the project, runs the JUnit 5 + AssertJ suite, and produces the shaded `steam` jar under `target/`.

## Website

The English and Chinese product pages live in `website/`. To preview them locally:

```bash
python3 website/check.py
python3 -m http.server 8765 --directory website
```

Open `http://localhost:8765/` or `http://localhost:8765/zh/`. The Website workflow validates pull requests and publishes changes on `main` to GitHub Pages.

The canonical domain is `steam.speedle.io`, with HTTPS enforced in the repository's Pages settings. Cloudflare redirects `team.speedle.io` to it, preserving paths and query strings.

Keep the page descriptions, JSON-LD, `llms.txt` and bilingual sitemap aligned with the implementation. The public Cloudflare beacon token belongs only to `steam.speedle.io`; each public page should include it exactly once. Its source is the site's Web Analytics configuration, not an API credential.

The social preview image is `website/assets/social-card.png` (1200 × 630). Its editable HTML source lives in `website-tools/social-card.html`. To refresh it, copy that source to `website/__social-card-preview.html`, open it in the local preview at a 1200 × 630 viewport, capture a CSS-pixel screenshot to the PNG path, then remove the temporary preview HTML before committing.

## Add a custom CLI worker

Register or override a local CLI in `~/.config/steam/agents.json` (global) or `<repo>/.steam/agents.json` (project). Entries are a JSON array of agent specs; later files override earlier ones by `id`.

```json
[
  {
    "id": "mycli",
    "displayName": "My CLI",
    "vendor": "local",
    "executable": "mycli",
    "readOnlyArgs": ["--plan", "-p"],
    "writeArgs": ["--write", "-p"],
    "versionArgs": ["--version"],
    "modelFlag": "--model",
    "defaultModel": null,
    "strengths": {
      "PLAN": 80,
      "CODE": 90,
      "REVIEW": 75,
      "EXPLORE": 70,
      "JUDGE": 70
    },
    "specialties": ["refactor", "tests"],
    "enabled": true
  }
]
```

Command templates may use `{prompt}` as a positional placeholder; otherwise steam pipes the UTF-8 prompt on stdin.

## Pull request workflow

steam uses a **Coordinator-Worker** contribution model:

1. Open an issue or pick an existing one and keep the change focused.
2. Fork, branch from `main`, and implement with clear commits.
3. Ensure `mvn clean test package` passes locally.
4. Open a PR against [teramoby/steam](https://github.com/teramoby/steam) describing the goal, workers/CLIs involved if relevant, and how you verified the change.

Reviewers act as Coordinators: they plan scope, request revisions, and approve before merge. Keep PRs small enough for an independent Worker-sized review when possible.

## License

By contributing, you agree that your contributions are licensed under the [Apache License 2.0](LICENSE).

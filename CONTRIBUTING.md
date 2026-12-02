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

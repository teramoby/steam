package io.speedle.steam.orchestrator;

import static org.assertj.core.api.Assertions.assertThat;

import io.speedle.steam.agent.AgentRegistry;
import io.speedle.steam.agent.BuiltInAgents;
import io.speedle.steam.agent.CooldownStore;
import io.speedle.steam.agent.TeamConfigStore;
import io.speedle.steam.model.AgentSpec;
import io.speedle.steam.model.FailureKind;
import io.speedle.steam.model.ModelOptions;
import io.speedle.steam.model.TaskPhase;
import io.speedle.steam.util.ConsoleUi;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class TeamCoordinatorWorkerTest {

    private static final Set<PosixFilePermission> EXECUTABLE =
            PosixFilePermissions.fromString("rwxr-xr-x");

    private static final String ASSIGNING_COORDINATOR = """
            #!/bin/sh
            prompt=$(/bin/cat)
            if printf '%s' "$prompt" | /usr/bin/grep -q "lead architect"; then
              printf '%s\\n' '{"mode":"EXECUTE","summary":"Split across the worker pool","directResponse":null,"tasks":[{"id":"t1","title":"Write alpha","description":"Create alpha.txt in the worktree.","acceptance":"alpha.txt exists.","dependsOn":[],"targetFiles":["alpha.txt"],"preferredSpecialty":"code","assignedWorker":"kiro-worker"},{"id":"t2","title":"Write beta","description":"Create beta.txt in the worktree.","acceptance":"beta.txt exists.","dependsOn":[],"targetFiles":["beta.txt"],"preferredSpecialty":"code","assignedWorker":"codex-worker"}]}'
              exit 0
            fi
            if printf '%s' "$prompt" | /usr/bin/grep -q "code reviewer"; then
              printf '%s\\n' '{"decision":"APPROVE","summary":"Coordinator approved","issues":[]}'
              exit 0
            fi
            printf '%s\\n' 'coordinator does not code' >&2
            exit 1
            """;

    private static final String QUOTA_COORDINATOR = """
            #!/bin/sh
            /bin/cat >/dev/null
            printf '%s\\n' 'RESOURCE_EXHAUSTED (code 429): Individual quota reached. Resets in 30m' >&2
            exit 3
            """;

    private static final String BACKUP_COORDINATOR = """
            #!/bin/sh
            prompt=$(/bin/cat)
            if printf '%s' "$prompt" | /usr/bin/grep -q "lead architect"; then
              printf '%s\\n' '{"mode":"EXECUTE","summary":"Backup coordinator dispatched coding","directResponse":null,"tasks":[{"id":"t1","title":"Write marker","description":"Create marker.txt in the worktree.","acceptance":"marker.txt contains kiro-worker.","dependsOn":[],"targetFiles":["marker.txt"],"preferredSpecialty":"code","assignedWorker":"kiro-worker"}]}'
              exit 0
            fi
            if printf '%s' "$prompt" | /usr/bin/grep -q "code reviewer"; then
              printf '%s\\n' '{"decision":"APPROVE","summary":"Backup coordinator approved","issues":[]}'
              exit 0
            fi
            printf '%s\\n' 'backup coordinator does not code' >&2
            exit 1
            """;

    @TempDir
    Path tempDir;

    @Test
    void cursorCliIsRegisteredWithAliasesAndAppBundleFallback() {
        AgentSpec cursor = BuiltInAgents.defaults().stream()
                .filter(spec -> "cursor".equals(spec.id()))
                .findFirst()
                .orElseThrow();
        assertThat(cursor.displayName()).isEqualTo("Cursor CLI");
        assertThat(cursor.vendor()).isEqualTo("cursor");
        assertThat(cursor.executable()).isEqualTo("cursor-agent");
        assertThat(cursor.readOnlyArgs()).containsExactly(
                "--trust", "--print", "--output-format", "text", "--mode", "plan", "{prompt}");
        assertThat(cursor.writeArgs()).containsExactly(
                "--trust", "--force", "--print", "--output-format", "text", "{prompt}");
        assertThat(cursor.versionArgs()).containsExactly("--version");
        assertThat(cursor.modelFlag()).isEqualTo("--model");
        assertThat(cursor.defaultModel()).isNull();
        assertThat(cursor.strengthFor(TaskPhase.PLAN)).isEqualTo(92);
        assertThat(cursor.strengthFor(TaskPhase.DESIGN)).isEqualTo(91);
        assertThat(cursor.strengthFor(TaskPhase.CODE)).isEqualTo(95);
        assertThat(cursor.strengthFor(TaskPhase.REVIEW)).isEqualTo(92);
        assertThat(cursor.strengthFor(TaskPhase.EXPLORE)).isEqualTo(90);
        assertThat(cursor.strengthFor(TaskPhase.JUDGE)).isEqualTo(92);
        assertThat(cursor.specialties()).containsExactly("code", "refactor", "fullstack", "tests", "ide-edit");

        CooldownStore store = new CooldownStore(tempDir.resolve("cursor-cooldowns.json"));
        AgentRegistry registry = new AgentRegistry(store, BuiltInAgents.defaults(), List.of(tempDir));
        assertThat(registry.findSpec("cursor-cli")).get().extracting(AgentSpec::id).isEqualTo("cursor");
        assertThat(registry.findSpec("cursor-agent")).get().extracting(AgentSpec::id).isEqualTo("cursor");
        assertThat(AgentRegistry.defaultSearchDirs())
                .contains(Path.of("/Applications/Cursor.app/Contents/Resources/app/bin"));
    }

    @Test
    void teamConfigStorePrefersCliOverProjectOverGlobal() throws Exception {
        Path configHome = tempDir.resolve("xdg");
        Path workspace = tempDir.resolve("ws");
        Files.createDirectories(workspace);
        TeamConfigStore store = new TeamConfigStore(configHome);

        var defaults = store.loadEffective(workspace, null, null, null);
        assertThat(defaults.coordinator()).isNull();
        assertThat(defaults.backupCoordinators()).isEmpty();
        assertThat(defaults.workers()).isEmpty();
        assertThat(defaults.maxParallelWorkers()).isEqualTo(3);
        assertThat(defaults.isAutoCoordinator()).isTrue();

        store.saveGlobal(new io.speedle.steam.model.TeamConfig(
                "claude", List.of("agy"), List.of("kiro"), 2));
        assertThat(store.globalFile()).isEqualTo(configHome.resolve("steam").resolve("team.json"));
        var globalOnly = store.loadEffective(workspace, null, null, null);
        assertThat(globalOnly.coordinator()).isEqualTo("claude");
        assertThat(globalOnly.backupCoordinators()).containsExactly("agy");
        assertThat(globalOnly.workers()).containsExactly("kiro");
        assertThat(globalOnly.maxParallelWorkers()).isEqualTo(2);
        assertThat(store.describeSource(workspace, false)).isEqualTo("global");

        store.saveProject(workspace, new io.speedle.steam.model.TeamConfig(
                "codex", List.of("claude"), List.of("codex-worker", "kiro-worker"), 4));
        assertThat(store.projectFile(workspace)).isEqualTo(workspace.resolve(".steam").resolve("team.json"));
        var projectWins = store.loadEffective(workspace, null, null, null);
        assertThat(projectWins.coordinator()).isEqualTo("codex");
        assertThat(projectWins.backupCoordinators()).containsExactly("claude");
        assertThat(projectWins.workers()).containsExactly("codex-worker", "kiro-worker");
        assertThat(projectWins.maxParallelWorkers()).isEqualTo(4);
        assertThat(store.describeSource(workspace, false)).isEqualTo("project");

        var cliWins = store.loadEffective(workspace, "agy", List.of("kiro-worker"), 5);
        assertThat(cliWins.coordinator()).isEqualTo("agy");
        assertThat(cliWins.workers()).containsExactly("kiro-worker");
        assertThat(cliWins.maxParallelWorkers()).isEqualTo(5);
        assertThat(cliWins.backupCoordinators()).containsExactly("claude");
        assertThat(store.describeSource(workspace, true)).isEqualTo("cli");

        store.clearProject(workspace);
        assertThat(Files.exists(store.projectFile(workspace))).isFalse();
        var backToGlobal = store.loadEffective(workspace, null, null, null);
        assertThat(backToGlobal.coordinator()).isEqualTo("claude");
        assertThat(backToGlobal.workers()).containsExactly("kiro");
        assertThat(backToGlobal.maxParallelWorkers()).isEqualTo(2);
        assertThat(backToGlobal.backupCoordinators()).containsExactly("agy");

        store.clearGlobal();
        var backToAuto = store.loadEffective(workspace, null, null, null);
        assertThat(backToAuto.coordinator()).isNull();
        assertThat(backToAuto.workers()).isEmpty();
        assertThat(backToAuto.maxParallelWorkers()).isEqualTo(3);
        assertThat(store.describeSource(workspace, false)).isEqualTo("auto");
    }

    @Test
    void coordinatorAssignsWorkersReviewsAndMergesOntoMain() throws Exception {
        Path repo = tempDir.resolve("assign-repo");
        Files.createDirectories(repo);
        initRepo(repo);

        Path coordBin = writeExecutable(tempDir.resolve("coord-cli"), ASSIGNING_COORDINATOR);
        Path kiroBin = writeExecutable(tempDir.resolve("kiro-worker"), workerScript("alpha.txt", "kiro-worker"));
        Path codexBin = writeExecutable(tempDir.resolve("codex-worker"), workerScript("beta.txt", "codex-worker"));
        AgentSpec coord = agent("coord-cli", "vendor-coord", coordBin, Map.of(
                TaskPhase.PLAN, 99,
                TaskPhase.CODE, 10,
                TaskPhase.REVIEW, 99,
                TaskPhase.JUDGE, 90
        ));
        AgentSpec kiro = agent("kiro-worker", "vendor-kiro", kiroBin, Map.of(
                TaskPhase.PLAN, 40,
                TaskPhase.CODE, 96,
                TaskPhase.REVIEW, 40
        ));
        AgentSpec codex = agent("codex-worker", "vendor-codex", codexBin, Map.of(
                TaskPhase.PLAN, 40,
                TaskPhase.CODE, 95,
                TaskPhase.REVIEW, 40
        ));

        OrchestratorEngine engine = engine(repo, tempDir.resolve("assign-cooldowns.json"), coord, kiro, codex);
        OrchestratorEngine.RunOutcome outcome = engine.run(
                "Implement disjoint worker files",
                List.of(),
                teamOptions("coord-cli", List.of(), Set.of("kiro-worker", "codex-worker"))
        );

        assertThat(outcome.mode()).isEqualTo("EXECUTE");
        assertThat(outcome.plannerAgentId()).isEqualTo("coord-cli");
        assertThat(outcome.allSucceeded()).isTrue();
        assertThat(outcome.taskRecords()).hasSize(2);

        OrchestratorEngine.TaskExecutionRecord t1 = record(outcome, "t1");
        OrchestratorEngine.TaskExecutionRecord t2 = record(outcome, "t2");
        assertThat(t1.authorAgentId()).isEqualTo("kiro-worker");
        assertThat(t1.reviewerAgentId()).isEqualTo("coord-cli");
        assertThat(t1.approved()).isTrue();
        assertThat(t1.merged()).isTrue();
        assertThat(t1.summary()).isEqualTo("Coordinator approved");

        assertThat(t2.authorAgentId()).isEqualTo("codex-worker");
        assertThat(t2.reviewerAgentId()).isEqualTo("coord-cli");
        assertThat(t2.approved()).isTrue();
        assertThat(t2.merged()).isTrue();
        assertThat(t2.summary()).isEqualTo("Coordinator approved");

        assertThat(repo.resolve("alpha.txt")).content(StandardCharsets.UTF_8).isEqualTo("kiro-worker\n");
        assertThat(repo.resolve("beta.txt")).content(StandardCharsets.UTF_8).isEqualTo("codex-worker\n");
        assertThat(git(repo, "branch", "--show-current").trim()).isEqualTo("main");
        assertThat(git(repo, "ls-files")).contains("alpha.txt", "beta.txt");
        assertCleanRepo(repo);
    }

    @Test
    void primaryCoordinatorQuotaFailsOverToBackupCoordinator() throws Exception {
        Path repo = tempDir.resolve("failover-repo");
        Files.createDirectories(repo);
        initRepo(repo);

        Path agyBin = writeExecutable(tempDir.resolve("agy-coord"), requireFlag("--model", "primary-model", QUOTA_COORDINATOR));
        Path claudeBin = writeExecutable(tempDir.resolve("claude-coord"), requireFlag("--model", "backup-model", BACKUP_COORDINATOR));
        Path kiroBin = writeExecutable(tempDir.resolve("kiro-worker"), workerScript("marker.txt", "kiro-worker"));
        AgentSpec agy = agent("agy-coord", "vendor-agy", agyBin, Map.of(
                TaskPhase.PLAN, 99,
                TaskPhase.CODE, 10,
                TaskPhase.REVIEW, 99,
                TaskPhase.JUDGE, 90
        ));
        AgentSpec claude = agent("claude-coord", "vendor-claude", claudeBin, Map.of(
                TaskPhase.PLAN, 90,
                TaskPhase.CODE, 10,
                TaskPhase.REVIEW, 94,
                TaskPhase.JUDGE, 90
        ));
        AgentSpec kiro = agent("kiro-worker", "vendor-kiro", kiroBin, Map.of(
                TaskPhase.PLAN, 50,
                TaskPhase.CODE, 96,
                TaskPhase.REVIEW, 40
        ));

        Path cooldownFile = tempDir.resolve("failover-cooldowns.json");
        CooldownStore store = new CooldownStore(cooldownFile);
        AgentRegistry registry = new AgentRegistry(store, List.of(agy, claude, kiro), List.of(repo.getParent()));
        ConsoleUi ui = new ConsoleUi(new PrintStream(OutputStream.nullOutputStream()), false, true, false);
        OrchestratorEngine engine = new OrchestratorEngine(repo, registry, store, ui);

        OrchestratorEngine.RunOutcome outcome = engine.run(
                "Implement the marker file",
                List.of(),
                teamOptions("agy-coord", List.of("claude-coord"), Set.of("kiro-worker"), true, 3,
                        Map.of("agy-coord", new ModelOptions("primary-model", null),
                                "claude-coord", new ModelOptions("backup-model", null)),
                        Map.of())
        );

        assertThat(store.activeFor("agy-coord", Instant.now().getEpochSecond())).isPresent();
        assertThat(store.activeFor("agy-coord", Instant.now().getEpochSecond()).orElseThrow().kind())
                .isEqualTo(FailureKind.QUOTA_EXHAUSTED);
        assertThat(outcome.mode()).isEqualTo("EXECUTE");
        assertThat(outcome.plannerAgentId()).isEqualTo("claude-coord");
        assertThat(outcome.allSucceeded()).isTrue();

        OrchestratorEngine.TaskExecutionRecord task = record(outcome, "t1");
        assertThat(task.authorAgentId()).isEqualTo("kiro-worker");
        assertThat(task.reviewerAgentId()).isEqualTo("claude-coord");
        assertThat(task.approved()).isTrue();
        assertThat(task.merged()).isTrue();
        assertThat(task.summary()).isEqualTo("Backup coordinator approved");
        assertThat(repo.resolve("marker.txt")).content(StandardCharsets.UTF_8).isEqualTo("kiro-worker\n");
        assertThat(git(repo, "branch", "--show-current").trim()).isEqualTo("main");
        assertThat(git(repo, "ls-files")).contains("marker.txt");
        assertCleanRepo(repo);
    }

    @Test
    void kiroCoordinatorAndWorkerPoolDeliverDistinctModelAndEffortFlags() throws Exception {
        Path repo = tempDir.resolve("kiro-options-repo");
        Files.createDirectories(repo);
        initRepo(repo);

        String kiroScript = """
                #!/bin/sh
                m=""; e=""
                while [ $# -gt 0 ]; do
                  case "$1" in
                    --model) m="$2"; shift 2 ;;
                    --effort) e="$2"; shift 2 ;;
                    *) shift ;;
                  esac
                done
                prompt=$(/bin/cat)
                if printf '%s' "$prompt" | /usr/bin/grep -q "lead architect"; then
                  [ "$m" = "coord-model" ] && [ "$e" = "high" ] || { printf 'bad coord flags: %s/%s\\n' "$m" "$e" >&2; exit 2; }
                  printf '%s\\n' '{"mode":"EXECUTE","summary":"Assign claude","directResponse":null,"tasks":[{"id":"t1","title":"Write out","description":"Create out.txt","acceptance":"out.txt exists","dependsOn":[],"targetFiles":["out.txt"],"preferredSpecialty":"code","assignedWorker":"claude"}]}'
                  exit 0
                fi
                if printf '%s' "$prompt" | /usr/bin/grep -q "implementation agent"; then
                  [ "$m" = "worker-model" ] && [ "$e" = "low" ] || { printf 'bad worker flags: %s/%s\\n' "$m" "$e" >&2; exit 2; }
                  printf '%s\\n' "$m:$e" > out.txt
                  printf '%s\\n' 'implemented'
                  exit 0
                fi
                exit 2
                """;
        Path kiroBin = writeExecutable(tempDir.resolve("kiro-cli"), kiroScript);
        Path claudeBin = writeExecutable(tempDir.resolve("claude"),
                requireFlag("--model", "claude-model", requireFlag("--effort", "medium", QUOTA_COORDINATOR)));

        AgentSpec kiro = agent("kiro", "kiro", kiroBin, List.of("chat", "--v2", "--no-interactive"),
                Map.of(TaskPhase.PLAN, 95, TaskPhase.CODE, 90, TaskPhase.REVIEW, 85));
        AgentSpec claude = agent("claude", "anthropic", claudeBin, List.of("-p"),
                Map.of(TaskPhase.PLAN, 80, TaskPhase.CODE, 95, TaskPhase.REVIEW, 90));

        OrchestratorEngine engine = engine(repo, tempDir.resolve("kiro-options-cooldowns.json"), kiro, claude);
        OrchestratorEngine.RunOutcome outcome = engine.run(
                "Create out.txt",
                List.of(),
                teamOptions("kiro", List.of(), Set.of("claude", "kiro"), false, 1,
                        Map.of("kiro", new ModelOptions("coord-model", "high")),
                        Map.of("claude", new ModelOptions("claude-model", "medium"),
                                "kiro", new ModelOptions("worker-model", "low")))
        );

        assertThat(outcome.mode()).isEqualTo("EXECUTE");
        assertThat(outcome.plannerAgentId()).isEqualTo("kiro");
        assertThat(outcome.allSucceeded()).isTrue();
        OrchestratorEngine.TaskExecutionRecord task = record(outcome, "t1");
        assertThat(task.authorAgentId()).isEqualTo("kiro");
        assertThat(task.failoverTrail()).containsExactly("claude:quota_exhausted", "kiro:ok");
        assertThat(task.approved()).isTrue();
        assertThat(task.merged()).isTrue();
        assertThat(repo.resolve("out.txt")).content(StandardCharsets.UTF_8).isEqualTo("worker-model:low\n");
        assertThat(git(repo, "ls-files")).contains("out.txt");
        assertCleanRepo(repo);
    }

    @Test
    void defaultCoordinatorModelRejectionAllowsSameCliAsOnlyWorker() throws Exception {
        Path repo = tempDir.resolve("same-cli-worker-repo");
        Files.createDirectories(repo);
        initRepo(repo);

        Path traceFile = tempDir.resolve("kiro-default-reject.log");
        String workerBody = workerScript("marker.txt", "kiro-worker").substring("#!/bin/sh\n".length());
        String kiroScript = """
                #!/bin/sh
                valid=0; p=""
                for a in "$@"; do
                  [ "$p" = "--model" ] && [ "$a" = "valid-worker-model" ] && valid=1
                  p="$a"
                done
                if [ "$valid" = 1 ]; then
                """ + workerBody + """
                fi
                /bin/cat >/dev/null
                printf 'default-rejected\\n' >> 'TRACE_FILE'
                printf 'unknown model\\n' >&2
                exit 2
                """.replace("TRACE_FILE", traceFile.toAbsolutePath().toString());

        Path kiroBin = writeExecutable(tempDir.resolve("kiro-worker"), kiroScript);
        Path claudeBin = writeExecutable(tempDir.resolve("claude-coord"), BACKUP_COORDINATOR);
        AgentSpec kiro = agent("kiro-worker", "vendor-kiro", kiroBin, Map.of(
                TaskPhase.PLAN, 99,
                TaskPhase.CODE, 96,
                TaskPhase.REVIEW, 99,
                TaskPhase.JUDGE, 90
        ));
        AgentSpec claude = agent("claude-coord", "vendor-claude", claudeBin, Map.of(
                TaskPhase.PLAN, 90,
                TaskPhase.CODE, 10,
                TaskPhase.REVIEW, 94,
                TaskPhase.JUDGE, 90
        ));

        Path cooldownFile = tempDir.resolve("same-cli-cooldowns.json");
        CooldownStore store = new CooldownStore(cooldownFile);
        AgentRegistry registry = new AgentRegistry(store, List.of(kiro, claude), List.of(repo.getParent()));
        ConsoleUi ui = new ConsoleUi(new PrintStream(OutputStream.nullOutputStream()), false, true, false);
        OrchestratorEngine engine = new OrchestratorEngine(repo, registry, store, ui);

        OrchestratorEngine.RunOutcome outcome = engine.run(
                "Implement the marker file",
                List.of(),
                teamOptions("kiro-worker", List.of("claude-coord"), Set.of("kiro-worker"), true, 3,
                        Map.of(),
                        Map.of("kiro-worker", new ModelOptions("valid-worker-model", null)))
        );

        assertThat(traceFile).exists();
        assertThat(Files.readString(traceFile, StandardCharsets.UTF_8)).contains("default-rejected");
        assertThat(store.activeFor("kiro-worker", Instant.now().getEpochSecond())).isEmpty();
        assertThat(outcome.mode()).isEqualTo("EXECUTE");
        assertThat(outcome.plannerAgentId()).isEqualTo("claude-coord");
        assertThat(outcome.allSucceeded()).isTrue();

        OrchestratorEngine.TaskExecutionRecord task = record(outcome, "t1");
        assertThat(task.authorAgentId()).isEqualTo("kiro-worker");
        assertThat(task.reviewerAgentId()).isEqualTo("claude-coord");
        assertThat(task.approved()).isTrue();
        assertThat(task.merged()).isTrue();
        assertThat(task.summary()).isEqualTo("Backup coordinator approved");
        assertThat(repo.resolve("marker.txt")).content(StandardCharsets.UTF_8).isEqualTo("kiro-worker\n");
        assertThat(git(repo, "branch", "--show-current").trim()).isEqualTo("main");
        assertThat(git(repo, "ls-files")).contains("marker.txt");
        assertCleanRepo(repo);
    }

    private static String requireFlag(String flag, String value, String script) {
        String shebang = "#!/bin/sh\n";
        if (!script.startsWith(shebang)) {
            throw new IllegalArgumentException("Expected #!/bin/sh shebang");
        }
        String check = """
                ok=0; p=""
                for a in "$@"; do
                  [ "$p" = "FLAG" ] && [ "$a" = "VALUE" ] && ok=1
                  p="$a"
                done
                [ "$ok" = 1 ] || { printf 'missing FLAG VALUE\\n' >&2; exit 2; }
                """
                .replace("FLAG", flag)
                .replace("VALUE", value);
        return shebang + check + script.substring(shebang.length());
    }

    private static String workerScript(String fileName, String body) {
        return """
                #!/bin/sh
                prompt=$(/bin/cat)
                if printf '%s' "$prompt" | /usr/bin/grep -q "implementation agent"; then
                  if printf '%s' "$prompt" | /usr/bin/grep -q "FILE_NAME"; then
                    printf '%s\\n' 'WORKER_BODY' > FILE_NAME
                    printf '%s\\n' 'implemented'
                    exit 0
                  fi
                fi
                printf '%s\\n' 'worker refused unexpected role' >&2
                exit 1
                """.replace("FILE_NAME", fileName).replace("WORKER_BODY", body);
    }

    private static OrchestratorEngine.OrchestrationOptions teamOptions(
            String coordinator,
            List<String> backups,
            Set<String> workers
    ) {
        return teamOptions(coordinator, backups, workers, true, 3, Map.of(), Map.of());
    }

    private static OrchestratorEngine.OrchestrationOptions teamOptions(
            String coordinator,
            List<String> backups,
            Set<String> workers,
            boolean enableCrossReview,
            int maxParallel,
            Map<String, ModelOptions> coordinatorOptions,
            Map<String, ModelOptions> workerOptions
    ) {
        return new OrchestratorEngine.OrchestrationOptions(
                Set.of(),
                null,
                enableCrossReview,
                true,
                false,
                maxParallel,
                2,
                2,
                true,
                Duration.ofSeconds(30),
                coordinator,
                workers,
                backups,
                coordinatorOptions,
                workerOptions
        );
    }

    private static OrchestratorEngine engine(Path repo, Path cooldownFile, AgentSpec... specs) {
        CooldownStore store = new CooldownStore(cooldownFile);
        AgentRegistry registry = new AgentRegistry(store, List.of(specs), List.of(repo.getParent()));
        ConsoleUi ui = new ConsoleUi(new PrintStream(OutputStream.nullOutputStream()), false, true, false);
        return new OrchestratorEngine(repo, registry, store, ui);
    }

    private static AgentSpec agent(String id, String vendor, Path executable, Map<TaskPhase, Integer> strengths) {
        return agent(id, vendor, executable, List.of(), strengths);
    }

    private static AgentSpec agent(String id, String vendor, Path executable, List<String> args, Map<TaskPhase, Integer> strengths) {
        AgentSpec.EffortSpec effort = BuiltInAgents.defaults().stream()
                .filter(spec -> id.equals(spec.id()))
                .findFirst()
                .map(AgentSpec::effort)
                .orElse(null);
        return new AgentSpec(
                id,
                id,
                vendor,
                executable.toAbsolutePath().toString(),
                args,
                args,
                List.of("--version"),
                "--model",
                null,
                strengths,
                List.of("code"),
                true,
                effort
        );
    }

    private static OrchestratorEngine.TaskExecutionRecord record(OrchestratorEngine.RunOutcome outcome, String id) {
        return outcome.taskRecords().stream()
                .filter(r -> id.equals(r.taskId()))
                .findFirst()
                .orElseThrow();
    }

    private static void initRepo(Path repo) throws Exception {
        git(repo, "init", "-b", "main");
        git(repo, "config", "user.email", "steam@localhost");
        git(repo, "config", "user.name", "steam");
        git(repo, "config", "commit.gpgsign", "false");
        git(repo, "config", "core.autocrlf", "false");
        Path noHooks = repo.resolve("no-hooks");
        Files.createDirectories(noHooks);
        git(repo, "config", "core.hooksPath", noHooks.toAbsolutePath().toString());
        Files.writeString(repo.resolve("README.md"), "init\n");
        git(repo, "add", "README.md");
        git(repo, "commit", "-m", "init");
    }

    private static void assertCleanRepo(Path repo) throws Exception {
        assertThat(git(repo, "status", "--porcelain")).isBlank();
        long worktrees = git(repo, "worktree", "list", "--porcelain").lines()
                .filter(line -> line.startsWith("worktree "))
                .count();
        assertThat(worktrees).isEqualTo(1);
        assertThat(git(repo, "branch", "--list", "steam/*")).isBlank();
        Path leftovers = repo.resolve(".git/steam-worktrees");
        if (Files.exists(leftovers)) {
            try (var children = Files.list(leftovers)) {
                assertThat(children.toList()).isEmpty();
            }
        }
    }

    private static Path writeExecutable(Path path, String script) throws Exception {
        String body = script.stripIndent();
        if (!body.endsWith("\n")) {
            body = body + "\n";
        }
        Files.writeString(path, body);
        Files.setPosixFilePermissions(path, EXECUTABLE);
        return path;
    }

    private static String git(Path cwd, String... args) throws Exception {
        List<String> command = new ArrayList<>();
        command.add("git");
        command.addAll(List.of(args));
        ProcessBuilder pb = new ProcessBuilder(command);
        pb.directory(cwd.toFile());
        pb.environment().put("GIT_CONFIG_GLOBAL", "/dev/null");
        pb.environment().put("GIT_CONFIG_SYSTEM", "/dev/null");
        pb.environment().put("GIT_TERMINAL_PROMPT", "0");
        Process process = pb.start();
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<String> outF = pool.submit(() -> new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8));
            Future<String> errF = pool.submit(() -> new String(process.getErrorStream().readAllBytes(), StandardCharsets.UTF_8));
            if (!process.waitFor(30, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                throw new IllegalStateException("git timed out: " + command);
            }
            String out = outF.get(5, TimeUnit.SECONDS);
            String err = errF.get(5, TimeUnit.SECONDS);
            if (process.exitValue() != 0) {
                throw new IllegalStateException("git " + List.of(args) + " failed (" + process.exitValue() + "): " + err + out);
            }
            return out;
        }
    }
}

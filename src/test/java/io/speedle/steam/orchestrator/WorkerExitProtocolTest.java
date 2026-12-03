package io.speedle.steam.orchestrator;

import static org.assertj.core.api.Assertions.assertThat;

import io.speedle.steam.agent.AgentRegistry;
import io.speedle.steam.agent.CooldownStore;
import io.speedle.steam.model.AgentSpec;
import io.speedle.steam.model.TaskNode;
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
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class WorkerExitProtocolTest {
    private static final Set<PosixFilePermission> EXECUTABLE =
            PosixFilePermissions.fromString("rwxr-xr-x");

    @TempDir
    Path tempDir;

    @Test
    void questionThenCoordinatorAnswerResumesAndApproves() throws Exception {
        Path repo = tempDir.resolve("question-repo");
        Files.createDirectories(repo);
        initRepo(repo);
        Path marker = tempDir.resolve("question-asked");

        String script = """
                #!/bin/sh
                prompt=$(/bin/cat)
                if printf '%%s' "$prompt" | /usr/bin/grep -q "lead architect"; then
                  printf '%%s\\n' '{"mode":"EXECUTE","summary":"one task","directResponse":null,"tasks":[{"id":"t1","title":"Write answer","description":"Create answer.txt with the chosen color.","acceptance":"answer.txt exists","dependsOn":[],"targetFiles":["answer.txt"],"preferredSpecialty":"modules"}]}'
                  exit 0
                fi
                if printf '%%s' "$prompt" | /usr/bin/grep -q "READ-ONLY clarification"; then
                  printf '%%s\\n' 'Use blue.'
                  exit 0
                fi
                if printf '%%s' "$prompt" | /usr/bin/grep -q "code reviewer"; then
                  printf '%%s\\n' '{"decision":"APPROVE","summary":"Looks great","issues":[]}'
                  exit 0
                fi
                if printf '%%s' "$prompt" | /usr/bin/grep -q "implementation agent"; then
                  if [ ! -f "%1$s" ]; then
                    /usr/bin/touch "%1$s"
                    printf '%%s\\n' 'QUESTION: which color should answer.txt use?'
                    exit 0
                  fi
                  printf '%%s\\n' 'blue' > answer.txt
                  printf '%%s\\n' 'READY: wrote blue'
                  exit 0
                fi
                printf '%%s\\n' 'ok'
                exit 0
                """.formatted(marker.toAbsolutePath());

        OrchestratorEngine.RunOutcome outcome = runDual(repo, "q", script);
        OrchestratorEngine.TaskExecutionRecord t1 = record(outcome, "t1");
        assertThat(outcome.allSucceeded()).isTrue();
        assertThat(t1.approved()).isTrue();
        assertThat(t1.merged()).isTrue();
        assertThat(repo.resolve("answer.txt")).content(StandardCharsets.UTF_8).isEqualTo("blue\n");
        assertThat(t1.summary()).isEqualTo("Looks great");
    }

    @Test
    void questionBudgetExhaustionHaltsCleanly() throws Exception {
        Path repo = tempDir.resolve("q-budget-repo");
        Files.createDirectories(repo);
        initRepo(repo);

        String script = """
                #!/bin/sh
                prompt=$(/bin/cat)
                if printf '%s' "$prompt" | /usr/bin/grep -q "lead architect"; then
                  printf '%s\\n' '{"mode":"EXECUTE","summary":"one task","directResponse":null,"tasks":[{"id":"t1","title":"Ambiguous","description":"Create x.txt","acceptance":"x.txt exists","dependsOn":[],"targetFiles":["x.txt"],"preferredSpecialty":"modules"}]}'
                  exit 0
                fi
                if printf '%s' "$prompt" | /usr/bin/grep -q "READ-ONLY clarification"; then
                  printf '%s\\n' 'Still unclear — pick anything.'
                  exit 0
                fi
                if printf '%s' "$prompt" | /usr/bin/grep -q "implementation agent"; then
                  printf '%s\\n' 'QUESTION: still ambiguous about format'
                  exit 0
                fi
                printf '%s\\n' 'ok'
                exit 0
                """;

        OrchestratorEngine.RunOutcome outcome = runDual(repo, "qb", script);
        OrchestratorEngine.TaskExecutionRecord t1 = record(outcome, "t1");
        assertThat(outcome.allSucceeded()).isFalse();
        assertThat(t1.approved()).isFalse();
        assertThat(t1.merged()).isFalse();
        assertThat(t1.summary()).contains("QUESTION budget exhausted").contains("分支/worktree 已保留");
        assertThat(repo.resolve("x.txt")).doesNotExist();
        assertThat(git(repo, "branch", "--list", "steam/*")).isNotBlank();
    }

    @Test
    void blockedThenGuidanceRecoversAndApproves() throws Exception {
        Path repo = tempDir.resolve("blocked-repo");
        Files.createDirectories(repo);
        initRepo(repo);
        Path marker = tempDir.resolve("blocked-guided");

        String script = """
                #!/bin/sh
                prompt=$(/bin/cat)
                if printf '%%s' "$prompt" | /usr/bin/grep -q "lead architect"; then
                  printf '%%s\\n' '{"mode":"EXECUTE","summary":"one task","directResponse":null,"tasks":[{"id":"t1","title":"Write ok","description":"Create ok.txt with ok.","acceptance":"ok.txt exists","dependsOn":[],"targetFiles":["ok.txt"],"preferredSpecialty":"modules"}]}'
                  exit 0
                fi
                if printf '%%s' "$prompt" | /usr/bin/grep -q "READ-ONLY recovery"; then
                  printf '%%s\\n' 'Delete the lock file and write ok.txt.'
                  exit 0
                fi
                if printf '%%s' "$prompt" | /usr/bin/grep -q "code reviewer"; then
                  printf '%%s\\n' '{"decision":"APPROVE","summary":"Looks great","issues":[]}'
                  exit 0
                fi
                if printf '%%s' "$prompt" | /usr/bin/grep -q "implementation agent"; then
                  if [ ! -f "%1$s" ]; then
                    /usr/bin/touch "%1$s"
                    printf '%%s\\n' 'BLOCKED: lock file keeps failing - need recovery steps'
                    exit 0
                  fi
                  printf '%%s\\n' 'ok' > ok.txt
                  printf '%%s\\n' 'READY: recovered'
                  exit 0
                fi
                printf '%%s\\n' 'ok'
                exit 0
                """.formatted(marker.toAbsolutePath());

        OrchestratorEngine.RunOutcome outcome = runDual(repo, "b", script);
        OrchestratorEngine.TaskExecutionRecord t1 = record(outcome, "t1");
        assertThat(outcome.allSucceeded()).isTrue();
        assertThat(t1.approved()).isTrue();
        assertThat(t1.merged()).isTrue();
        assertThat(repo.resolve("ok.txt")).content(StandardCharsets.UTF_8).isEqualTo("ok\n");
    }

    @Test
    void persistentBlockedHaltsEarlyWithoutApproveOrMerge() throws Exception {
        Path repo = tempDir.resolve("persist-blocked-repo");
        Files.createDirectories(repo);
        initRepo(repo);

        String script = """
                #!/bin/sh
                prompt=$(/bin/cat)
                if printf '%s' "$prompt" | /usr/bin/grep -q "lead architect"; then
                  printf '%s\\n' '{"mode":"EXECUTE","summary":"one task","directResponse":null,"tasks":[{"id":"t1","title":"Impossible","description":"Create never.txt","acceptance":"never.txt exists","dependsOn":[],"targetFiles":["never.txt"],"preferredSpecialty":"modules"}]}'
                  exit 0
                fi
                if printf '%s' "$prompt" | /usr/bin/grep -q "READ-ONLY recovery"; then
                  printf '%s\\n' 'Try again with more logging.'
                  exit 0
                fi
                if printf '%s' "$prompt" | /usr/bin/grep -q "implementation agent"; then
                  printf '%s\\n' 'partial' > never.txt
                  printf '%s\\n' 'BLOCKED: same toolchain error - still stuck'
                  exit 0
                fi
                printf '%s\\n' 'ok'
                exit 0
                """;

        OrchestratorEngine engine = engine(repo, tempDir.resolve("pb-cd.json"),
                agent("alpha", "vendor-a", writeExecutable(tempDir.resolve("pb-alpha"), script), strengths()),
                agent("beta", "vendor-b", writeExecutable(tempDir.resolve("pb-beta"), script), strengths()));
        OrchestratorEngine.OrchestrationOptions opts = new OrchestratorEngine.OrchestrationOptions(
                Set.of(), null, true, true, false, 3, 6, 2, true, Duration.ofSeconds(30));
        OrchestratorEngine.RunOutcome outcome = engine.run("Implement", List.of(), opts);
        OrchestratorEngine.TaskExecutionRecord t1 = record(outcome, "t1");

        assertThat(outcome.allSucceeded()).isFalse();
        assertThat(t1.approved()).isFalse();
        assertThat(t1.merged()).isFalse();
        assertThat(t1.reviewRounds()).isLessThan(6);
        assertThat(t1.summary()).contains("BLOCKED").contains("escalated").contains("已保留");
        assertThat(repo.resolve("never.txt")).doesNotExist();
        assertThat(git(repo, "branch", "--list", "steam/*")).isNotBlank();
    }

    @Test
    void nonZeroExitWithReadyHeaderNeverApprovesOrMerges() throws Exception {
        Path repo = tempDir.resolve("ready-nonzero-repo");
        Files.createDirectories(repo);
        initRepo(repo);

        String script = """
                #!/bin/sh
                prompt=$(/bin/cat)
                if printf '%s' "$prompt" | /usr/bin/grep -q "lead architect"; then
                  printf '%s\\n' '{"mode":"EXECUTE","summary":"one task","directResponse":null,"tasks":[{"id":"t1","title":"Claim ready","description":"Create claim.txt","acceptance":"claim.txt exists","dependsOn":[],"targetFiles":["claim.txt"],"preferredSpecialty":"modules"}]}'
                  exit 0
                fi
                if printf '%s' "$prompt" | /usr/bin/grep -q "READ-ONLY recovery"; then
                  printf '%s\\n' 'Non-zero READY is a failure; do not approve.'
                  exit 0
                fi
                if printf '%s' "$prompt" | /usr/bin/grep -q "implementation agent"; then
                  printf '%s\\n' 'READY: claimed success with no changes'
                  exit 1
                fi
                printf '%s\\n' 'ok'
                exit 0
                """;

        OrchestratorEngine.RunOutcome outcome = runDual(repo, "rn", script);
        OrchestratorEngine.TaskExecutionRecord t1 = record(outcome, "t1");
        assertThat(outcome.allSucceeded()).isFalse();
        assertThat(t1.approved()).isFalse();
        assertThat(t1.merged()).isFalse();
        assertThat(t1.summary()).contains("FAILED").contains("已保留");
        assertThat(repo.resolve("claim.txt")).doesNotExist();
        assertThat(git(repo, "log", "--format=%s")).doesNotContain("t1");
    }

    @Test
    void failedNeverApprovesOrMerges() throws Exception {
        Path repo = tempDir.resolve("failed-repo");
        Files.createDirectories(repo);
        initRepo(repo);

        String script = """
                #!/bin/sh
                prompt=$(/bin/cat)
                if printf '%s' "$prompt" | /usr/bin/grep -q "lead architect"; then
                  printf '%s\\n' '{"mode":"EXECUTE","summary":"one task","directResponse":null,"tasks":[{"id":"t1","title":"Fail","description":"Create fail.txt","acceptance":"fail.txt exists","dependsOn":[],"targetFiles":["fail.txt"],"preferredSpecialty":"modules"}]}'
                  exit 0
                fi
                if printf '%s' "$prompt" | /usr/bin/grep -q "READ-ONLY recovery"; then
                  printf '%s\\n' 'Cannot recover this failure.'
                  exit 0
                fi
                if printf '%s' "$prompt" | /usr/bin/grep -q "implementation agent"; then
                  printf '%s\\n' 'FAILED: unsupported platform'
                  exit 1
                fi
                printf '%s\\n' 'ok'
                exit 0
                """;

        OrchestratorEngine.RunOutcome outcome = runDual(repo, "f", script);
        OrchestratorEngine.TaskExecutionRecord t1 = record(outcome, "t1");
        assertThat(t1.approved()).isFalse();
        assertThat(t1.merged()).isFalse();
        assertThat(t1.summary()).contains("FAILED").contains("已保留");
        assertThat(repo.resolve("fail.txt")).doesNotExist();
        assertThat(git(repo, "log", "--format=%s")).doesNotContain("t1");
    }

    @Test
    void repeatedReviewGuidanceRespectsMaxRoundsBudget() throws Exception {
        Path repo = tempDir.resolve("max-rounds-repo");
        Files.createDirectories(repo);
        initRepo(repo);

        String script = """
                #!/bin/sh
                prompt=$(/bin/cat)
                if printf '%s' "$prompt" | /usr/bin/grep -q "lead architect"; then
                  printf '%s\\n' '{"mode":"EXECUTE","summary":"one task","directResponse":null,"tasks":[{"id":"t1","title":"Write capped","description":"Create capped.txt","acceptance":"capped.txt exists","dependsOn":[],"targetFiles":["capped.txt"],"preferredSpecialty":"modules"}]}'
                  exit 0
                fi
                if printf '%s' "$prompt" | /usr/bin/grep -q "READ-ONLY recovery"; then
                  printf '%s\\n' 'Fix the repeated issue.'
                  exit 0
                fi
                if printf '%s' "$prompt" | /usr/bin/grep -q "code reviewer"; then
                  printf '%s\\n' '{"decision":"REVISE","summary":"Missing null check","issues":["Add null check"]}'
                  exit 0
                fi
                if printf '%s' "$prompt" | /usr/bin/grep -q "implementation agent"; then
                  printf '%s\\n' 'capped' > capped.txt
                  printf '%s\\n' 'READY: attempted fix'
                  exit 0
                fi
                printf '%s\\n' 'ok'
                exit 0
                """;

        OrchestratorEngine engine = engine(repo, tempDir.resolve("mr-cd.json"),
                agent("alpha", "vendor-a", writeExecutable(tempDir.resolve("mr-alpha"), script), strengths()),
                agent("beta", "vendor-b", writeExecutable(tempDir.resolve("mr-beta"), script), strengths()));
        OrchestratorEngine.OrchestrationOptions opts = new OrchestratorEngine.OrchestrationOptions(
                Set.of(), null, true, true, false, 3, 2, 2, true, Duration.ofSeconds(30));
        OrchestratorEngine.RunOutcome outcome = engine.run("Implement", List.of(), opts);
        OrchestratorEngine.TaskExecutionRecord t1 = record(outcome, "t1");

        assertThat(outcome.allSucceeded()).isFalse();
        assertThat(t1.approved()).isFalse();
        assertThat(t1.merged()).isFalse();
        assertThat(t1.reviewRounds()).isLessThanOrEqualTo(2);
        assertThat(t1.summary()).contains("最大审查修订轮次").contains("2");
        assertThat(git(repo, "branch", "--list", "steam/*")).isNotBlank();
    }

    @Test
    void stuckReviewLoopHaltsBeforeBurningAllRounds() throws Exception {
        Path repo = tempDir.resolve("stuck-review-repo");
        Files.createDirectories(repo);
        initRepo(repo);

        String script = """
                #!/bin/sh
                prompt=$(/bin/cat)
                if printf '%s' "$prompt" | /usr/bin/grep -q "lead architect"; then
                  printf '%s\\n' '{"mode":"EXECUTE","summary":"one task","directResponse":null,"tasks":[{"id":"t1","title":"Write mod","description":"Create mod.txt","acceptance":"mod.txt exists","dependsOn":[],"targetFiles":["mod.txt"],"preferredSpecialty":"modules"}]}'
                  exit 0
                fi
                if printf '%s' "$prompt" | /usr/bin/grep -q "READ-ONLY recovery"; then
                  printf '%s\\n' 'Address the null check carefully.'
                  exit 0
                fi
                if printf '%s' "$prompt" | /usr/bin/grep -q "code reviewer"; then
                  printf '%s\\n' '{"decision":"REVISE","summary":"Missing null check","issues":["Add null check"]}'
                  exit 0
                fi
                if printf '%s' "$prompt" | /usr/bin/grep -q "implementation agent"; then
                  printf '%s\\n' 'mod' > mod.txt
                  printf '%s\\n' 'READY: attempted fix'
                  exit 0
                fi
                printf '%s\\n' 'ok'
                exit 0
                """;

        OrchestratorEngine engine = engine(repo, tempDir.resolve("sr-cd.json"),
                agent("alpha", "vendor-a", writeExecutable(tempDir.resolve("sr-alpha"), script), strengths()),
                agent("beta", "vendor-b", writeExecutable(tempDir.resolve("sr-beta"), script), strengths()));
        OrchestratorEngine.OrchestrationOptions opts = new OrchestratorEngine.OrchestrationOptions(
                Set.of(), null, true, true, false, 3, 8, 2, true, Duration.ofSeconds(30));
        OrchestratorEngine.RunOutcome outcome = engine.run("Implement", List.of(), opts);
        OrchestratorEngine.TaskExecutionRecord t1 = record(outcome, "t1");

        assertThat(outcome.allSucceeded()).isFalse();
        assertThat(t1.approved()).isFalse();
        assertThat(t1.merged()).isFalse();
        assertThat(t1.reviewRounds()).isLessThan(8);
        assertThat(t1.summary()).containsIgnoringCase("stuck").contains("已保留");
        assertThat(git(repo, "branch", "--list", "steam/*")).isNotBlank();
    }

    @Test
    void codePromptIncludesExitProtocol() throws Exception {
        Path workspace = Files.createDirectories(tempDir.resolve("prompt-ws"));
        OrchestratorEngine engine = engine(workspace, tempDir.resolve("prompt-cd.json"),
                agent("alpha", "vendor-a", writeExecutable(tempDir.resolve("prompt-bin"), "#!/bin/sh\nexit 0\n"),
                        strengths()));
        String prompt = engine.buildCodeTaskPrompt(
                new TaskNode("t1", "Title", "Do it", "Done", List.of(), List.of("a.txt"), "modules"),
                List.of());
        assertThat(prompt).contains("STRUCTURED EXIT PROTOCOL");
        assertThat(prompt).contains("READY:");
        assertThat(prompt).contains("QUESTION:");
        assertThat(prompt).contains("BLOCKED:");
        assertThat(prompt).contains("FAILED:");
        assertThat(prompt).contains(".steam/runs/local/t1.last.md");
    }

    private OrchestratorEngine.RunOutcome runDual(Path repo, String prefix, String script) throws Exception {
        OrchestratorEngine engine = engine(repo, tempDir.resolve(prefix + "-cd.json"),
                agent("alpha", "vendor-a", writeExecutable(tempDir.resolve(prefix + "-alpha"), script), strengths()),
                agent("beta", "vendor-b", writeExecutable(tempDir.resolve(prefix + "-beta"), script), strengths()));
        return engine.run("Implement", List.of(), options());
    }

    private static Map<TaskPhase, Integer> strengths() {
        return Map.of(
                TaskPhase.PLAN, 90,
                TaskPhase.CODE, 90,
                TaskPhase.REVIEW, 80,
                TaskPhase.EXPLORE, 85,
                TaskPhase.JUDGE, 40
        );
    }

    private static OrchestratorEngine engine(Path repo, Path cooldownFile, AgentSpec... specs) {
        ConsoleUi ui = new ConsoleUi(new PrintStream(OutputStream.nullOutputStream()), false, true, false);
        CooldownStore store = new CooldownStore(cooldownFile);
        AgentRegistry registry = new AgentRegistry(store, List.of(specs), List.of(repo.getParent()));
        return new OrchestratorEngine(repo, registry, store, ui);
    }

    private static OrchestratorEngine.OrchestrationOptions options() {
        return new OrchestratorEngine.OrchestrationOptions(
                Set.of(), null, true, true, false, 3, 4, 2, true, Duration.ofSeconds(30));
    }

    private static AgentSpec agent(String id, String vendor, Path executable, Map<TaskPhase, Integer> strengths) {
        return new AgentSpec(
                id, id, vendor, executable.toAbsolutePath().toString(),
                List.of(), List.of(), List.of("--version"), null, null, strengths, List.of("modules"), true);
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

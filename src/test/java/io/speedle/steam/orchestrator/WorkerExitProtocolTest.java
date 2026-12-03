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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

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
                  printf '%s\\n' 'partial draft' > x.txt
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
        assertThat(t1.preserveWorktree()).isTrue();
        Path worktree = preservedWorktree(repo);
        assertThat(worktree.resolve("x.txt")).content(StandardCharsets.UTF_8).isEqualTo("partial draft\n");
        assertThat(git(worktree, "status", "--porcelain")).contains("?? x.txt");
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

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void stuckReviewLoopsUseAtMostOneGuidedRetry(boolean changeFeedback) throws Exception {
        Path repo = tempDir.resolve("stuck-review-repo");
        Files.createDirectories(repo);
        initRepo(repo);
        Path recoveryLog = tempDir.resolve("sr-recovery.log");

        String script = """
                #!/bin/sh
                prompt=$(/bin/cat)
                if printf '%%s' "$prompt" | /usr/bin/grep -q "lead architect"; then
                  printf '%%s\\n' '{"mode":"EXECUTE","summary":"one task","directResponse":null,"tasks":[{"id":"t1","title":"Write mod","description":"Create mod.txt","acceptance":"mod.txt exists","dependsOn":[],"targetFiles":["mod.txt"],"preferredSpecialty":"modules"}]}'
                  exit 0
                fi
                if printf '%%s' "$prompt" | /usr/bin/grep -q "READ-ONLY recovery"; then
                  printf '%%s\\n' 'guided' >> "%s"
                  printf '%%s\\n' 'Address the null check carefully.'
                  exit 0
                fi
                if printf '%%s' "$prompt" | /usr/bin/grep -q "code reviewer"; then
                  if [ "%s" = true ] && [ "$(/usr/bin/wc -l < mod.txt)" -ge 3 ]; then
                    printf '%%s\\n' '{"decision":"REVISE","summary":"Missing bounds check","issues":["Add bounds check"]}'
                  else
                    printf '%%s\\n' '{"decision":"REVISE","summary":"Missing null check","issues":["Add null check"]}'
                  fi
                  exit 0
                fi
                if printf '%%s' "$prompt" | /usr/bin/grep -q "implementation agent"; then
                  printf '%%s\\n' 'mod' >> mod.txt
                  printf '%%s\\n' 'READY: attempted fix'
                  exit 0
                fi
                printf '%%s\\n' 'ok'
                exit 0
                """.formatted(recoveryLog, changeFeedback);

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
        assertThat(t1.reviewRounds()).isEqualTo(changeFeedback ? 4 : 3);
        assertThat(t1.summary()).containsIgnoringCase("stuck").contains("已保留");
        assertThat(recoveryLog).content(StandardCharsets.UTF_8).isEqualTo("guided\n");
        assertThat(t1.preserveWorktree()).isTrue();
        assertThat(preservedWorktree(repo).resolve("mod.txt")).exists();
    }

    @Test
    void codePromptMandatesFinalStdoutStatusAndAdvertisesNoReportFile() throws Exception {
        Path workspace = Files.createDirectories(tempDir.resolve("prompt-ws"));
        OrchestratorEngine engine = engine(workspace, tempDir.resolve("prompt-cd.json"),
                agent("alpha", "vendor-a", writeExecutable(tempDir.resolve("prompt-bin"), "#!/bin/sh\nexit 0\n"),
                        strengths()));
        String prompt = engine.buildCodeTaskPrompt(
                new TaskNode("t1", "Title", "Do it", "Done", List.of(), List.of("a.txt"), "modules"),
                List.of(), new io.speedle.steam.agent.PromptRulesLoader.LoadedRules(List.of(), "", false));
        assertThat(prompt).contains("STRUCTURED EXIT PROTOCOL (mandatory)");
        assertThat(prompt).contains("Your FINAL stdout line MUST be `STEAM_STATUS: <STATUS>: <text>`");
        assertThat(prompt).contains("READY:");
        assertThat(prompt).contains("QUESTION:");
        assertThat(prompt).contains("BLOCKED:");
        assertThat(prompt).contains("FAILED:");
        assertThat(prompt).contains("do NOT write status or report files");
        // Workers may only write inside their worktree: never advertise a path outside it.
        assertThat(prompt).doesNotContain(".last.md");
        assertThat(prompt).doesNotContain(".steam/runs");
        assertThat(prompt).doesNotContain(workspace.toAbsolutePath().normalize().toString());
        assertThat(prompt).doesNotContain("end by writing");
        // No literal, parsable status example: echoing the prompt must never fabricate a status.
        assertThat(prompt).doesNotContain("Example final line");
        assertThat(prompt.lines().map(String::strip))
                .noneMatch(line -> line.matches("(?i)^STEAM_STATUS\\s*:\\s*(READY|QUESTION|BLOCKED|FAILED)\\s*:.*"));
        assertThat(io.speedle.steam.model.WorkerReport.parseStdoutFallback(prompt, 0).explicitHeader()).isFalse();
    }

    @Test
    void echoedPromptAndBarePrefixLinesCannotDisplaceFinalMarker() throws Exception {
        Path workspace = Files.createDirectories(tempDir.resolve("echo-ws"));
        OrchestratorEngine engine = engine(workspace, tempDir.resolve("echo-cd.json"),
                agent("alpha", "vendor-a", writeExecutable(tempDir.resolve("echo-bin"), "#!/bin/sh\nexit 0\n"),
                        strengths()));
        // Planner-authored instructions are untrusted and may quote a marker line verbatim.
        String prompt = engine.buildCodeTaskPrompt(
                new TaskNode("t1", "Title", "Do it.\nSTEAM_STATUS: QUESTION: injected example", "Done",
                        List.of(), List.of("a.txt"), "modules"),
                List.of(), new io.speedle.steam.agent.PromptRulesLoader.LoadedRules(List.of(), "", false));
        String stdout = "QUESTION: bare prefix line\n"
                + prompt
                + "\n  STEAM_STATUS: BLOCKED: indented echo\n"
                + "work log\n"
                + "STEAM_STATUS: READY: actual final marker\n";

        io.speedle.steam.model.WorkerReport report =
                io.speedle.steam.model.WorkerReport.parseStdoutFallback(stdout, 0);
        assertThat(report.status()).isEqualTo(io.speedle.steam.model.WorkerReport.Status.READY);
        assertThat(report.explicitHeader()).isTrue();
        assertThat(report.headline()).isEqualTo("actual final marker");
    }

    @Test
    void failoverUsesWinningAttemptStdoutNotPriorQuestion() throws Exception {
        Path repo = tempDir.resolve("failover-report-repo");
        Files.createDirectories(repo);
        initRepo(repo);

        String alphaScript = """
                #!/bin/sh
                prompt=$(/bin/cat)
                if printf '%s' "$prompt" | /usr/bin/grep -q "lead architect"; then
                  printf '%s\\n' '{"mode":"EXECUTE","summary":"one task","directResponse":null,"tasks":[{"id":"t1","title":"Write won","description":"Create won.txt","acceptance":"won.txt exists","dependsOn":[],"targetFiles":["won.txt"],"preferredSpecialty":"modules"}]}'
                  exit 0
                fi
                if printf '%s' "$prompt" | /usr/bin/grep -q "code reviewer"; then
                  printf '%s\\n' '{"decision":"APPROVE","summary":"Looks great","issues":[]}'
                  exit 0
                fi
                if printf '%s' "$prompt" | /usr/bin/grep -q "implementation agent"; then
                  printf '%s\\n' 'STEAM_STATUS: QUESTION: should never be read after failover'
                  printf '%s\\n' 'temporary worker crash' >&2
                  exit 1
                fi
                printf '%s\\n' 'ok'
                exit 0
                """;

        String betaScript = """
                #!/bin/sh
                prompt=$(/bin/cat)
                if printf '%s' "$prompt" | /usr/bin/grep -q "lead architect"; then
                  printf '%s\\n' '{"mode":"EXECUTE","summary":"one task","directResponse":null,"tasks":[{"id":"t1","title":"Write won","description":"Create won.txt","acceptance":"won.txt exists","dependsOn":[],"targetFiles":["won.txt"],"preferredSpecialty":"modules"}]}'
                  exit 0
                fi
                if printf '%s' "$prompt" | /usr/bin/grep -q "code reviewer"; then
                  printf '%s\\n' '{"decision":"APPROVE","summary":"Looks great","issues":[]}'
                  exit 0
                fi
                if printf '%s' "$prompt" | /usr/bin/grep -q "implementation agent"; then
                  printf '%s\\n' 'won' > won.txt
                  printf '%s\\n' 'STEAM_STATUS: READY: failover winner'
                  exit 0
                fi
                printf '%s\\n' 'ok'
                exit 0
                """;

        OrchestratorEngine engine = engine(repo, tempDir.resolve("fo-cd.json"),
                agent("alpha", "vendor-a", writeExecutable(tempDir.resolve("fo-alpha"), alphaScript),
                        Map.of(TaskPhase.PLAN, 99, TaskPhase.CODE, 99, TaskPhase.REVIEW, 80,
                                TaskPhase.EXPLORE, 85, TaskPhase.JUDGE, 40)),
                agent("beta", "vendor-b", writeExecutable(tempDir.resolve("fo-beta"), betaScript),
                        Map.of(TaskPhase.PLAN, 50, TaskPhase.CODE, 90, TaskPhase.REVIEW, 95,
                                TaskPhase.EXPLORE, 85, TaskPhase.JUDGE, 40)));
        OrchestratorEngine.RunOutcome outcome = engine.run("Implement", List.of(), options());
        OrchestratorEngine.TaskExecutionRecord t1 = record(outcome, "t1");

        assertThat(outcome.allSucceeded()).isTrue();
        assertThat(t1.approved()).isTrue();
        assertThat(t1.merged()).isTrue();
        assertThat(t1.authorAgentId()).isEqualTo("beta");
        assertThat(t1.failoverTrail().toString()).contains("alpha:").contains("beta:ok");
        assertThat(t1.summary()).isEqualTo("Looks great");
        assertThat(repo.resolve("won.txt")).content(StandardCharsets.UTF_8).isEqualTo("won\n");
        assertThat(t1.summary()).doesNotContainIgnoringCase("QUESTION");
    }

    @Test
    void blankRecoveryGuidanceHaltsWithoutConsumingGuidedRetry() throws Exception {
        Path repo = tempDir.resolve("blank-recovery-repo");
        Files.createDirectories(repo);
        initRepo(repo);
        Path attempts = tempDir.resolve("blank-recovery-attempts");

        String script = """
                #!/bin/sh
                prompt=$(/bin/cat)
                if printf '%%s' "$prompt" | /usr/bin/grep -q "lead architect"; then
                  printf '%%s\\n' '{"mode":"EXECUTE","summary":"one task","directResponse":null,"tasks":[{"id":"t1","title":"Blocked","description":"Create blank.txt","acceptance":"blank.txt exists","dependsOn":[],"targetFiles":["blank.txt"],"preferredSpecialty":"modules"}]}'
                  exit 0
                fi
                if printf '%%s' "$prompt" | /usr/bin/grep -q "READ-ONLY recovery"; then
                  # Blank stdout — Coordinator failed to provide guidance
                  exit 0
                fi
                if printf '%%s' "$prompt" | /usr/bin/grep -q "implementation agent"; then
                  printf '%%s\\n' '1' >> "%1$s"
                  printf '%%s\\n' 'BLOCKED: need recovery - still stuck'
                  exit 0
                fi
                printf '%%s\\n' 'ok'
                exit 0
                """.formatted(attempts.toAbsolutePath());

        OrchestratorEngine.RunOutcome outcome = runDual(repo, "br", script);
        OrchestratorEngine.TaskExecutionRecord t1 = record(outcome, "t1");

        assertThat(outcome.allSucceeded()).isFalse();
        assertThat(t1.approved()).isFalse();
        assertThat(t1.merged()).isFalse();
        assertThat(t1.summary()).contains("Coordinator failed to provide recovery guidance");
        assertThat(t1.summary()).contains("已保留");
        // Worker ran once; blank recovery must halt instead of counting as the guided retry
        assertThat(Files.readString(attempts).trim()).isEqualTo("1");
        assertThat(git(repo, "branch", "--list", "steam/*")).isNotBlank();
    }

    @Test
    void readyStatusTakesNoChangePathWithoutCreatingRunArtifacts() throws Exception {
        Path repo = tempDir.resolve("report-only-repo");
        Files.createDirectories(repo);
        initRepo(repo);

        String script = """
                #!/bin/sh
                prompt=$(/bin/cat)
                if printf '%s' "$prompt" | /usr/bin/grep -q "lead architect"; then
                  printf '%s\\n' '{"mode":"EXECUTE","summary":"one task","directResponse":null,"tasks":[{"id":"t1","title":"Noop ready","description":"Nothing to change.","acceptance":"READY with no source edits","dependsOn":[],"targetFiles":[],"preferredSpecialty":"modules"}]}'
                  exit 0
                fi
                if printf '%s' "$prompt" | /usr/bin/grep -q "implementation agent"; then
                  printf '%s\\n' 'checked the tree'
                  printf '%s\\n' 'STEAM_STATUS: READY: nothing to change'
                  exit 0
                fi
                printf '%s\\n' 'ok'
                exit 0
                """;

        OrchestratorEngine.RunOutcome outcome = runDual(repo, "ro", script);
        OrchestratorEngine.TaskExecutionRecord t1 = record(outcome, "t1");
        assertThat(outcome.allSucceeded()).isTrue();
        assertThat(t1.approved()).isTrue();
        assertThat(t1.merged()).isTrue();
        assertThat(t1.summary()).isEqualTo("nothing to change");
        assertThat(git(repo, "log", "--format=%s")).doesNotContain("t1");
        // No report-file channel: the engine never creates per-run CODE report artifacts.
        var runsDir = repo.resolve(".steam/runs");
        if (Files.exists(runsDir)) {
            try (var paths = Files.walk(runsDir)) {
                assertThat(paths.map(p -> p.getFileName().toString()))
                        .noneMatch(name -> name.endsWith(".last.md"));
            }
        }
        assertThat(git(repo, "status", "--porcelain")).isBlank();
    }

    @Test
    void reportFileNeverAppearsInCommittedDiff() throws Exception {
        Path repo = tempDir.resolve("report-exclude-repo");
        Files.createDirectories(repo);
        initRepo(repo);

        String script = """
                #!/bin/sh
                prompt=$(/bin/cat)
                if printf '%s' "$prompt" | /usr/bin/grep -q "lead architect"; then
                  printf '%s\\n' '{"mode":"EXECUTE","summary":"one task","directResponse":null,"tasks":[{"id":"t1","title":"Write hello","description":"Create hello.txt","acceptance":"hello.txt exists","dependsOn":[],"targetFiles":["hello.txt"],"preferredSpecialty":"modules"}]}'
                  exit 0
                fi
                if printf '%s' "$prompt" | /usr/bin/grep -q "code reviewer"; then
                  printf '%s\\n' '{"decision":"APPROVE","summary":"Looks great","issues":[]}'
                  exit 0
                fi
                if printf '%s' "$prompt" | /usr/bin/grep -q "implementation agent"; then
                  # Plant a decoy report inside the worktree .steam/ — must not be committed or read
                  /bin/mkdir -p .steam/runs/decoy
                  printf '%s\\n' 'QUESTION: decoy' > .steam/runs/decoy/t1.last.md
                  printf '%s\\n' 'hello' > hello.txt
                  printf '%s\\n' 'STEAM_STATUS: READY: wrote hello'
                  exit 0
                fi
                printf '%s\\n' 'ok'
                exit 0
                """;

        OrchestratorEngine.RunOutcome outcome = runDual(repo, "re", script);
        OrchestratorEngine.TaskExecutionRecord t1 = record(outcome, "t1");
        assertThat(outcome.allSucceeded()).isTrue();
        assertThat(t1.approved()).isTrue();
        assertThat(t1.merged()).isTrue();
        assertThat(repo.resolve("hello.txt")).content(StandardCharsets.UTF_8).isEqualTo("hello\n");
        String names = git(repo, "log", "--name-only", "--pretty=format:");
        assertThat(names).contains("hello.txt");
        assertThat(names).doesNotContain(".steam/");
        assertThat(names).doesNotContain(".last.md");
    }

    @Test
    void finalSteamStatusMarkerOverridesEarlierBareHeader() throws Exception {
        Path repo = tempDir.resolve("final-marker-repo");
        Files.createDirectories(repo);
        initRepo(repo);

        String script = """
                #!/bin/sh
                prompt=$(/bin/cat)
                if printf '%s' "$prompt" | /usr/bin/grep -q "lead architect"; then
                  printf '%s\\n' '{"mode":"EXECUTE","summary":"one task","directResponse":null,"tasks":[{"id":"t1","title":"Write marker","description":"Create marker.txt","acceptance":"marker.txt exists","dependsOn":[],"targetFiles":["marker.txt"],"preferredSpecialty":"modules"}]}'
                  exit 0
                fi
                if printf '%s' "$prompt" | /usr/bin/grep -q "code reviewer"; then
                  printf '%s\\n' '{"decision":"APPROVE","summary":"Looks great","issues":[]}'
                  exit 0
                fi
                if printf '%s' "$prompt" | /usr/bin/grep -q "implementation agent"; then
                  printf '%s\\n' 'marker' > marker.txt
                  printf '%s\\n' 'FAILED: 2 tests on first attempt'
                  printf '%s\\n' 'fixed and re-ran'
                  printf '%s\\n' 'STEAM_STATUS: READY: wrote marker'
                  exit 0
                fi
                printf '%s\\n' 'ok'
                exit 0
                """;

        OrchestratorEngine.RunOutcome outcome = runDual(repo, "fm", script);
        OrchestratorEngine.TaskExecutionRecord t1 = record(outcome, "t1");
        assertThat(outcome.allSucceeded()).isTrue();
        assertThat(t1.approved()).isTrue();
        assertThat(t1.merged()).isTrue();
        assertThat(repo.resolve("marker.txt")).content(StandardCharsets.UTF_8).isEqualTo("marker\n");
    }

    @Test
    void multilineCoordinatorClarificationReachesWorkerBeyondUiTrim() throws Exception {
        Path repo = tempDir.resolve("long-answer-repo");
        Files.createDirectories(repo);
        initRepo(repo);
        Path marker = tempDir.resolve("long-answer-asked");
        String longLine = "x".repeat(200) + " TAIL_TOKEN_END";

        String script = """
                #!/bin/sh
                prompt=$(/bin/cat)
                if printf '%%s' "$prompt" | /usr/bin/grep -q "lead architect"; then
                  printf '%%s\\n' '{"mode":"EXECUTE","summary":"one task","directResponse":null,"tasks":[{"id":"t1","title":"Write answer","description":"Create answer.txt with the chosen color.","acceptance":"answer.txt exists","dependsOn":[],"targetFiles":["answer.txt"],"preferredSpecialty":"modules"}]}'
                  exit 0
                fi
                if printf '%%s' "$prompt" | /usr/bin/grep -q "READ-ONLY clarification"; then
                  printf '%%s\\n' 'Use blue.' '' '' '' '%2$s' 'Second line LINE2_TOKEN'
                  exit 0
                fi
                if printf '%%s' "$prompt" | /usr/bin/grep -q "code reviewer"; then
                  printf '%%s\\n' '{"decision":"APPROVE","summary":"Looks great","issues":[]}'
                  exit 0
                fi
                if printf '%%s' "$prompt" | /usr/bin/grep -q "implementation agent"; then
                  if [ ! -f "%1$s" ]; then
                    /usr/bin/touch "%1$s"
                    printf '%%s\\n' 'STEAM_STATUS: QUESTION: which color should answer.txt use?'
                    exit 0
                  fi
                  if printf '%%s' "$prompt" | /usr/bin/grep -q 'TAIL_TOKEN_END' \\
                      && printf '%%s' "$prompt" | /usr/bin/grep -q '^  Second line LINE2_TOKEN$'; then
                    printf '%%s\\n' 'blue' > answer.txt
                    printf '%%s\\n' 'STEAM_STATUS: READY: wrote blue'
                    exit 0
                  fi
                  printf '%%s\\n' 'STEAM_STATUS: FAILED: clarification was truncated'
                  exit 0
                fi
                printf '%%s\\n' 'ok'
                exit 0
                """.formatted(marker.toAbsolutePath(), longLine);

        OrchestratorEngine.RunOutcome outcome = runDual(repo, "la", script);
        OrchestratorEngine.TaskExecutionRecord t1 = record(outcome, "t1");
        assertThat(t1.summary()).isEqualTo("Looks great");
        assertThat(t1.approved()).isTrue();
        assertThat(t1.merged()).isTrue();
        assertThat(repo.resolve("answer.txt")).content(StandardCharsets.UTF_8).isEqualTo("blue\n");
    }

    @Test
    void coordinatorGuidanceKeepsLinesBoundsSizeAndRejectsBlank() {
        assertThat(OrchestratorEngine.coordinatorGuidanceForPrompt(null)).isNull();
        assertThat(OrchestratorEngine.coordinatorGuidanceForPrompt("")).isNull();
        assertThat(OrchestratorEngine.coordinatorGuidanceForPrompt(" \r\n\t\n ")).isNull();

        String longLine = "y".repeat(300);
        String kept = OrchestratorEngine.coordinatorGuidanceForPrompt(
                "\r\nStep 1: rerun\r\n\r\n\r\n\r\n" + longLine + "  \r\nStep 3: done\n");
        assertThat(kept).isEqualTo("Step 1: rerun\n\n" + longLine + "\nStep 3: done");

        String huge = "z".repeat(io.speedle.steam.model.WorkerReport.MAX_PROMPT_BODY_CHARS * 2);
        String bounded = OrchestratorEngine.coordinatorGuidanceForPrompt(huge);
        assertThat(bounded).startsWith("z".repeat(io.speedle.steam.model.WorkerReport.MAX_PROMPT_BODY_CHARS));
        assertThat(bounded).contains("...[truncated,");
        assertThat(bounded.length())
                .isLessThanOrEqualTo(io.speedle.steam.model.WorkerReport.MAX_PROMPT_BODY_CHARS + 80);
    }

    @ParameterizedTest
    @ValueSource(strings = {"QUESTION", "BLOCKED", "FAILED"})
    void raceRejectsNonReadyContestantEvenWithCleanExitAndChanges(String status) throws Exception {
        Path repo = tempDir.resolve("race-" + status.toLowerCase() + "-repo");
        Files.createDirectories(repo);
        initRepo(repo);

        String rejectedScript = """
                #!/bin/sh
                prompt=$(/bin/cat)
                if printf '%%s' "$prompt" | /usr/bin/grep -q "implementation agent"; then
                  printf '%%s\\n' 'rejected' > rejected.txt
                  printf '%%s\\n' 'did some work'
                  printf '%%s\\n' 'STEAM_STATUS: %s: not actually done'
                  exit 0
                fi
                printf '%%s\\n' 'ok'
                exit 0
                """.formatted(status);
        String legacyReadyScript = """
                #!/bin/sh
                prompt=$(/bin/cat)
                if printf '%s' "$prompt" | /usr/bin/grep -q "implementation agent"; then
                  printf '%s\\n' 'ready' > ready.txt
                  printf '%s\\n' 'implemented ready.txt'
                  exit 0
                fi
                printf '%s\\n' 'ok'
                exit 0
                """;

        OrchestratorEngine engine = engine(repo, tempDir.resolve("race-" + status + "-cd.json"),
                agent("alpha", "vendor-a", writeExecutable(tempDir.resolve("race-" + status + "-alpha"),
                        rejectedScript), strengths()),
                agent("beta", "vendor-b", writeExecutable(tempDir.resolve("race-" + status + "-beta"),
                        legacyReadyScript), strengths()));
        io.speedle.steam.model.RaceOutcome outcome = engine.race("Implement the race output files", options());

        io.speedle.steam.model.RaceOutcome.CandidateResult alpha = outcome.candidates().stream()
                .filter(c -> c.agentId().equals("alpha")).findFirst().orElseThrow();
        io.speedle.steam.model.RaceOutcome.CandidateResult beta = outcome.candidates().stream()
                .filter(c -> c.agentId().equals("beta")).findFirst().orElseThrow();
        assertThat(alpha.succeeded()).isFalse();
        assertThat(alpha.diffPatch()).isEmpty();
        assertThat(alpha.failureReason()).contains(status).contains("not actually done");
        assertThat(beta.succeeded()).isTrue();
        assertThat(outcome.winnerAgentId()).isEqualTo("beta");
        assertThat(outcome.appliedToWorkspace()).isTrue();
        assertThat(repo.resolve("ready.txt")).content(StandardCharsets.UTF_8).isEqualTo("ready\n");
        assertThat(repo.resolve("rejected.txt")).doesNotExist();
        assertThat(git(repo, "log", "--all", "--format=%s")).doesNotContain("steam race [alpha]");
    }

    @Test
    void clarificationRunsInScratchDirNotWorkspace() throws Exception {
        Path repo = tempDir.resolve("scratch-coord-repo");
        Files.createDirectories(repo);
        initRepo(repo);
        Path cwdMarker = tempDir.resolve("clarify-cwd.txt");
        Path workspaceMarker = tempDir.resolve("clarify-workspace.txt");
        Files.writeString(workspaceMarker, repo.toAbsolutePath().normalize().toString());

        String script = """
                #!/bin/sh
                prompt=$(/bin/cat)
                if printf '%%s' "$prompt" | /usr/bin/grep -q "lead architect"; then
                  printf '%%s\\n' '{"mode":"EXECUTE","summary":"one task","directResponse":null,"tasks":[{"id":"t1","title":"Ask then write","description":"Create color.txt with the chosen color.","acceptance":"color.txt exists","dependsOn":[],"targetFiles":["color.txt"],"preferredSpecialty":"modules"}]}'
                  exit 0
                fi
                if printf '%%s' "$prompt" | /usr/bin/grep -q "READ-ONLY clarification"; then
                  /bin/pwd > "%1$s"
                  printf '%%s\\n' 'Use green.'
                  exit 0
                fi
                if printf '%%s' "$prompt" | /usr/bin/grep -q "code reviewer"; then
                  printf '%%s\\n' '{"decision":"APPROVE","summary":"Looks great","issues":[]}'
                  exit 0
                fi
                if printf '%%s' "$prompt" | /usr/bin/grep -q "implementation agent"; then
                  if [ ! -f "%1$s" ]; then
                    printf '%%s\\n' 'QUESTION: which color?'
                    exit 0
                  fi
                  printf '%%s\\n' 'green' > color.txt
                  printf '%%s\\n' 'READY: wrote green'
                  exit 0
                fi
                printf '%%s\\n' 'ok'
                exit 0
                """.formatted(cwdMarker.toAbsolutePath());

        OrchestratorEngine.RunOutcome outcome = runDual(repo, "sc", script);
        OrchestratorEngine.TaskExecutionRecord t1 = record(outcome, "t1");
        assertThat(outcome.allSucceeded()).isTrue();
        assertThat(t1.approved()).isTrue();
        assertThat(Files.readString(cwdMarker).trim())
                .isNotEqualTo(Files.readString(workspaceMarker).trim());
        assertThat(Files.readString(cwdMarker).trim()).contains("steam-coord-");
        assertThat(repo.resolve("color.txt")).content(StandardCharsets.UTF_8).isEqualTo("green\n");
    }

    @Test
    void stuckDetectionUsesBoundedBodyForHugeBlockedReport() throws Exception {
        Path repo = tempDir.resolve("huge-blocked-repo");
        Files.createDirectories(repo);
        initRepo(repo);
        Path hugeFile = tempDir.resolve("huge-body.txt");
        Files.writeString(hugeFile, "x".repeat(io.speedle.steam.model.WorkerReport.MAX_PROMPT_BODY_CHARS + 1200));

        String script = """
                #!/bin/sh
                prompt=$(/bin/cat)
                if printf '%%s' "$prompt" | /usr/bin/grep -q "lead architect"; then
                  printf '%%s\\n' '{"mode":"EXECUTE","summary":"one task","directResponse":null,"tasks":[{"id":"t1","title":"Huge block","description":"Create huge.txt","acceptance":"huge.txt exists","dependsOn":[],"targetFiles":["huge.txt"],"preferredSpecialty":"modules"}]}'
                  exit 0
                fi
                if printf '%%s' "$prompt" | /usr/bin/grep -q "READ-ONLY recovery"; then
                  # Recovery prompt must carry a truncated body, not the full multi-KB dump
                  if printf '%%s' "$prompt" | /usr/bin/grep -q '\\.\\.\\.\\[truncated'; then
                    printf '%%s\\n' 'Recover with a smaller log.'
                    exit 0
                  fi
                  printf '%%s\\n' 'MISSING_TRUNCATION'
                  exit 1
                fi
                if printf '%%s' "$prompt" | /usr/bin/grep -q "implementation agent"; then
                  body=$(/bin/cat "%1$s")
                  printf '%%s\\n' "BLOCKED: same OOM - still stuck"
                  printf '%%s\\n' "$body"
                  exit 0
                fi
                printf '%%s\\n' 'ok'
                exit 0
                """.formatted(hugeFile.toAbsolutePath());

        OrchestratorEngine engine = engine(repo, tempDir.resolve("hb-cd.json"),
                agent("alpha", "vendor-a", writeExecutable(tempDir.resolve("hb-alpha"), script), strengths()),
                agent("beta", "vendor-b", writeExecutable(tempDir.resolve("hb-beta"), script), strengths()));
        OrchestratorEngine.OrchestrationOptions opts = new OrchestratorEngine.OrchestrationOptions(
                Set.of(), null, true, true, false, 3, 6, 2, true, Duration.ofSeconds(30));
        OrchestratorEngine.RunOutcome outcome = engine.run("Implement", List.of(), opts);
        OrchestratorEngine.TaskExecutionRecord t1 = record(outcome, "t1");

        assertThat(outcome.allSucceeded()).isFalse();
        assertThat(t1.approved()).isFalse();
        assertThat(t1.merged()).isFalse();
        assertThat(t1.reviewRounds()).isLessThan(6);
        assertThat(t1.summary()).contains("BLOCKED").contains("escalated");
        assertThat(t1.failoverTrail().toString()).doesNotContain("MISSING_TRUNCATION");
    }

    @Test
    void coordinatorUnavailableDuringQuestionHaltsTaskAndPreservesSibling() throws Exception {
        runCoordinatorUnavailableScenario("cu-question", "QUESTION: coordinator routing is unavailable");
    }

    @Test
    void coordinatorUnavailableDuringBlockedHaltsTaskAndPreservesSibling() throws Exception {
        runCoordinatorUnavailableScenario("cu-blocked", "BLOCKED: coordinator routing is unavailable");
    }

    private void runCoordinatorUnavailableScenario(String prefix, String statusLine) throws Exception {
        Path repo = tempDir.resolve(prefix + "-repo");
        Files.createDirectories(repo);
        initRepo(repo);
        Path cooldownFile = tempDir.resolve(prefix + "-cooldowns.json");

        // The blocked task cools down every coordinator candidate after PLAN has already run, so
        // the clarification/recovery routing has no healthy candidate and throws IllegalStateException.
        String script = """
                #!/bin/sh
                prompt=$(/bin/cat)
                if printf '%%s' "$prompt" | /usr/bin/grep -q "lead architect"; then
                  printf '%%s\\n' '{"mode":"EXECUTE","summary":"two tasks","directResponse":null,"tasks":[{"id":"t1","title":"Blocked task","description":"Create blocked.txt.","acceptance":"blocked.txt exists","dependsOn":[],"targetFiles":["blocked.txt"],"preferredSpecialty":"modules"},{"id":"t2","title":"Sibling task","description":"Create sibling.txt.","acceptance":"sibling.txt exists","dependsOn":[],"targetFiles":["sibling.txt"],"preferredSpecialty":"modules"}]}'
                  exit 0
                fi
                if printf '%%s' "$prompt" | /usr/bin/grep -q "implementation agent"; then
                  if printf '%%s' "$prompt" | /usr/bin/grep -q "blocked.txt"; then
                    printf '%%s\\n' '{"alpha":{"agentId":"alpha","kind":"RATE_LIMITED","reason":"test","triggeredAtEpochSec":1000,"untilEpochSec":9999999999}}' > "%1$s"
                    printf '%%s\\n' '%2$s'
                    exit 0
                  fi
                  printf '%%s\\n' 'sibling' > sibling.txt
                  printf '%%s\\n' 'READY: wrote sibling'
                  exit 0
                fi
                printf '%%s\\n' 'ok'
                exit 0
                """.formatted(cooldownFile.toAbsolutePath(), statusLine);

        Path binary = writeExecutable(tempDir.resolve(prefix + "-bin"), script);
        OrchestratorEngine engine = engine(repo, cooldownFile,
                agent("alpha", "vendor-a", binary, strengths()),
                agent("beta", "vendor-b", binary, strengths()),
                agent("gamma", "vendor-c", binary, strengths()));
        // Coordinator chain is alpha + an unregistered backup; workers are beta/gamma only, so
        // cooling alpha leaves the sibling's CODE phase untouched. Cross-review is disabled to
        // isolate the Coordinator-unavailability path.
        OrchestratorEngine.OrchestrationOptions opts = new OrchestratorEngine.OrchestrationOptions(
                Set.of(), null, false, true, false, 2, 2, 2, true, Duration.ofSeconds(30),
                "alpha", Set.of("beta", "gamma"), List.of("ghost-coordinator"));
        OrchestratorEngine.RunOutcome outcome = engine.run("Implement", List.of(), opts);

        OrchestratorEngine.TaskExecutionRecord t1 = record(outcome, "t1");
        OrchestratorEngine.TaskExecutionRecord t2 = record(outcome, "t2");

        assertThat(outcome.taskRecords()).hasSize(2);
        assertThat(outcome.allSucceeded()).isFalse();
        assertThat(t1.approved()).isFalse();
        assertThat(t1.merged()).isFalse();
        assertThat(t1.summary()).contains("Coordinator failed").contains("已保留");
        assertThat(repo.resolve("blocked.txt")).doesNotExist();

        assertThat(t2.approved()).isTrue();
        assertThat(t2.merged()).isTrue();
        assertThat(repo.resolve("sibling.txt")).content(StandardCharsets.UTF_8).isEqualTo("sibling\n");
        String branches = git(repo, "branch", "--list", "steam/*");
        assertThat(branches).contains("/t1").doesNotContain("/t2");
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

    private static Path preservedWorktree(Path repo) throws Exception {
        String branch = git(repo, "branch", "--list", "--format=%(refname)", "steam/*").trim();
        assertThat(branch).startsWith("refs/heads/steam/");
        for (String entry : git(repo, "worktree", "list", "--porcelain").split("\n\n")) {
            if (entry.lines().anyMatch(("branch " + branch)::equals)) {
                Path worktree = Path.of(entry.lines().findFirst().orElseThrow().substring("worktree ".length()));
                assertThat(worktree).isDirectory();
                return worktree;
            }
        }
        throw new AssertionError("No worktree registered for " + branch);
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

package io.speedle.steam.orchestrator;

import static org.assertj.core.api.Assertions.assertThat;

import io.speedle.steam.agent.AgentRegistry;
import io.speedle.steam.agent.CooldownStore;
import io.speedle.steam.agent.PromptRulesLoader;
import io.speedle.steam.git.WorktreeManager;
import io.speedle.steam.model.AgentSpec;
import io.speedle.steam.model.ExecutionResult;
import io.speedle.steam.model.FailureKind;
import io.speedle.steam.model.ModelOptions;
import io.speedle.steam.model.RaceOutcome;
import io.speedle.steam.model.TaskNode;
import io.speedle.steam.model.TaskPhase;
import io.speedle.steam.util.ConsoleUi;
import java.io.ByteArrayOutputStream;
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

class WorktreeAndOrchestratorTest {

    private static final Set<PosixFilePermission> EXECUTABLE =
            PosixFilePermissions.fromString("rwxr-xr-x");

    private static final String ORCHESTRATOR_CLI = """
            #!/bin/sh
            prompt=$(/bin/cat)
            if printf '%s' "$prompt" | /usr/bin/grep -q "lead architect"; then
              printf '%s\\n' '{"mode":"EXECUTE","summary":"Split into two disjoint modules","directResponse":null,"tasks":[{"id":"t1","title":"Write module A","description":"Create module_a.txt in the worktree.","acceptance":"module_a.txt exists with the requested body.","dependsOn":[],"targetFiles":["module_a.txt"],"preferredSpecialty":"modules"},{"id":"t2","title":"Write module B","description":"Create module_b.txt in the worktree.","acceptance":"module_b.txt exists with the requested body.","dependsOn":[],"targetFiles":["module_b.txt"],"preferredSpecialty":"modules"}]}'
              exit 0
            fi
            if printf '%s' "$prompt" | /usr/bin/grep -q "code reviewer"; then
              if printf '%s' "$prompt" | /usr/bin/grep -q "module_a.txt"; then
                if printf '%s' "$prompt" | /usr/bin/grep -q "HEADER"; then
                  printf '%s\\n' '{"decision":"APPROVE","summary":"Looks great","issues":[]}'
                else
                  printf '%s\\n' '{"decision":"REVISE","summary":"Add header","issues":["Missing header"]}'
                fi
              else
                printf '%s\\n' '{"decision":"APPROVE","summary":"Looks great","issues":[]}'
              fi
              exit 0
            fi
            if printf '%s' "$prompt" | /usr/bin/grep -q "implementation agent"; then
              if printf '%s' "$prompt" | /usr/bin/grep -q "module_a.txt"; then
                if printf '%s' "$prompt" | /usr/bin/grep -q "Missing header"; then
                  printf '%s\\n' 'HEADER' 'module-a' > module_a.txt
                else
                  printf '%s\\n' 'module-a' > module_a.txt
                fi
              fi
              if printf '%s' "$prompt" | /usr/bin/grep -q "module_b.txt"; then
                printf '%s\\n' 'module-b' > module_b.txt
              fi
              printf '%s\\n' 'implemented'
              exit 0
            fi
            printf '%s\\n' 'ok'
            exit 0
            """;

    @TempDir
    Path tempDir;

    @Test
    void runsDisjointTasksThroughReviseLoopAndMergesCleanly() throws Exception {
        Path repo = tempDir.resolve("repo");
        Files.createDirectories(repo);
        initRepo(repo);

        Path alphaBin = writeExecutable(tempDir.resolve("alpha-cli"), ORCHESTRATOR_CLI);
        Path betaBin = writeExecutable(tempDir.resolve("beta-cli"), ORCHESTRATOR_CLI);
        AgentSpec alpha = agent("alpha", "vendor-a", alphaBin, Map.of(
                TaskPhase.PLAN, 96,
                TaskPhase.CODE, 92,
                TaskPhase.REVIEW, 80,
                TaskPhase.JUDGE, 40
        ));
        AgentSpec beta = agent("beta", "vendor-b", betaBin, Map.of(
                TaskPhase.PLAN, 90,
                TaskPhase.CODE, 88,
                TaskPhase.REVIEW, 80,
                TaskPhase.JUDGE, 40
        ));

        ByteArrayOutputStream uiOut = new ByteArrayOutputStream();
        ConsoleUi ui = new ConsoleUi(new PrintStream(uiOut, true, StandardCharsets.UTF_8), false, false, false);
        OrchestratorEngine engine = engine(repo, tempDir.resolve("run-cooldowns.json"), ui, alpha, beta);
        OrchestratorEngine.RunOutcome outcome = engine.run(
                "Implement disjoint module files",
                List.of(),
                options(2)
        );

        assertThat(outcome.mode()).isEqualTo("EXECUTE");
        assertThat(outcome.allSucceeded()).isTrue();
        assertThat(outcome.taskRecords()).hasSize(2);

        OrchestratorEngine.TaskExecutionRecord t1 = record(outcome, "t1");
        OrchestratorEngine.TaskExecutionRecord t2 = record(outcome, "t2");
        assertThat(t1.authorAgentId()).isEqualTo("alpha");
        assertThat(t1.reviewerAgentId()).isEqualTo("beta");
        assertThat(t1.approved()).isTrue();
        assertThat(t1.merged()).isTrue();
        assertThat(t1.reviewRounds()).isEqualTo(2);
        assertThat(t1.summary()).isEqualTo("Looks great");

        assertThat(t2.authorAgentId()).isEqualTo("beta");
        assertThat(t2.reviewerAgentId()).isEqualTo("alpha");
        assertThat(t2.approved()).isTrue();
        assertThat(t2.merged()).isTrue();
        assertThat(t2.reviewRounds()).isEqualTo(1);
        assertThat(List.of(t2.authorAgentId(), t2.reviewerAgentId())).doesNotHaveDuplicates();

        assertThat(repo.resolve("module_a.txt")).content(StandardCharsets.UTF_8).isEqualTo("HEADER\nmodule-a\n");
        assertThat(repo.resolve("module_b.txt")).content(StandardCharsets.UTF_8).isEqualTo("module-b\n");
        assertThat(git(repo, "ls-files")).contains("module_a.txt", "module_b.txt");
        assertCleanRepo(repo);

        String uiText = uiOut.toString(StandardCharsets.UTF_8);
        assertThat(uiText)
                .contains(
                        "▸ [alpha:plan]",
                        "✔ [alpha:plan]",
                        "▸ [task:t1]",
                        "▸ [task:t2]",
                        "▸ [alpha:code]",
                        "▸ [beta:code]",
                        "▸ [beta:review]",
                        "⚡ [beta:review]",
                        "✔ [beta:review]",
                        "▸ [alpha:review]",
                        "✔ [alpha:review]",
                        "✔ [git:merge]"
                )
                .contains("第 1 轮审查要求修订")
                .doesNotContain("[plan:alpha]", "[review:beta]", "[review:alpha]", "[race:alpha]");
    }

    @Test
    void raceMergesJudgeSelectedWinnerAndLeavesCleanStatus() throws Exception {
        Path repo = tempDir.resolve("race-repo");
        Files.createDirectories(repo);
        initRepo(repo);

        Path alphaBin = writeExecutable(tempDir.resolve("alpha-cli"), raceScript("alpha"));
        Path betaBin = writeExecutable(tempDir.resolve("beta-cli"), raceScript("beta"));
        Path judgeBin = writeExecutable(tempDir.resolve("judge-cli"), """
                #!/bin/sh
                /bin/cat >/dev/null
                printf '%s\\n' '{"winner":"beta","rationale":"Cleaner implementation","scores":{"alpha":82,"beta":95}}'
                exit 0
                """);
        AgentSpec alpha = agent("alpha", "vendor-a", alphaBin, Map.of(
                TaskPhase.CODE, 96,
                TaskPhase.JUDGE, 40
        ));
        AgentSpec beta = agent("beta", "vendor-b", betaBin, Map.of(
                TaskPhase.CODE, 90,
                TaskPhase.JUDGE, 40
        ));
        AgentSpec judge = agent("judge", "vendor-c", judgeBin, Map.of(
                TaskPhase.CODE, 10,
                TaskPhase.JUDGE, 95
        ));

        OrchestratorEngine engine = engine(repo, tempDir.resolve("race-cooldowns.json"), alpha, beta, judge);
        RaceOutcome outcome = engine.race("Implement a racing solution", options(2));

        assertThat(outcome.winnerAgentId()).isEqualTo("beta");
        assertThat(outcome.judgeAgentId()).isEqualTo("judge");
        assertThat(outcome.rationale()).isEqualTo("Cleaner implementation");
        assertThat(outcome.scores()).containsEntry("alpha", 82).containsEntry("beta", 95);
        assertThat(outcome.appliedToWorkspace()).isTrue();
        assertThat(outcome.candidates())
                .extracting(RaceOutcome.CandidateResult::agentId)
                .containsExactly("alpha", "beta");
        assertThat(outcome.candidates()).allMatch(RaceOutcome.CandidateResult::succeeded);
        assertThat(repo.resolve("solution.txt")).content(StandardCharsets.UTF_8).isEqualTo("beta-solution\n");
        assertCleanRepo(repo);
    }

    @Test
    void pureQuestionRaceAndAskPassDistinctWorkerAndCoordinatorModels() throws Exception {
        Path repo = tempDir.resolve("question-race-repo");
        Files.createDirectories(repo);
        initRepo(repo);

        Path alphaBin = writeExecutable(tempDir.resolve("alpha-model-cli"), """
                #!/bin/sh
                if [ "$1" = "--version" ]; then
                  printf '1.0\\n'
                  exit 0
                fi
                /bin/cat >/dev/null
                if [ "$1" != "--model" ] || [ -z "$2" ]; then
                  exit 1
                fi
                printf 'alpha-answer:%s\\n' "$2"
                exit 0
                """);
        Path betaBin = writeExecutable(tempDir.resolve("beta-model-cli"), """
                #!/bin/sh
                if [ "$1" = "--version" ]; then
                  printf '1.0\\n'
                  exit 0
                fi
                /bin/cat >/dev/null
                if [ "$1" != "--model" ] || [ "$2" != "beta-worker-model" ]; then
                  exit 1
                fi
                printf 'beta-answer:%s\\n' "$2"
                exit 0
                """);
        Path judgeBin = writeExecutable(tempDir.resolve("judge-model-cli"), """
                #!/bin/sh
                if [ "$1" = "--version" ]; then
                  printf '1.0\\n'
                  exit 0
                fi
                /bin/cat >/dev/null
                if [ "$1" != "--model" ] || [ "$2" != "judge-coord-model" ]; then
                  exit 1
                fi
                printf '{"winner":"beta","rationale":"Judged with %s","scores":{"alpha":80,"beta":94}}\\n' "$2"
                exit 0
                """);

        AgentSpec alpha = agent("alpha", "vendor-a", alphaBin, "--model", Map.of(
                TaskPhase.EXPLORE, 95,
                TaskPhase.CODE, 96,
                TaskPhase.JUDGE, 40
        ));
        AgentSpec beta = agent("beta", "vendor-b", betaBin, "--model", Map.of(
                TaskPhase.EXPLORE, 90,
                TaskPhase.CODE, 90,
                TaskPhase.JUDGE, 40
        ));
        AgentSpec judge = agent("judge", "vendor-c", judgeBin, "--model", Map.of(
                TaskPhase.CODE, 10,
                TaskPhase.JUDGE, 95
        ));

        OrchestratorEngine.OrchestrationOptions opts = new OrchestratorEngine.OrchestrationOptions(
                Set.of(), null, true, true, false, 3, 2, 2, true, Duration.ofSeconds(30),
                alpha.id(), Set.of(), List.of(),
                Map.of(
                        alpha.id(), new ModelOptions("alpha-coord-model", null),
                        judge.id(), new ModelOptions("judge-coord-model", null)
                ),
                Map.of(
                        alpha.id(), new ModelOptions("alpha-worker-model", null),
                        beta.id(), new ModelOptions("beta-worker-model", null)
                )
        );

        OrchestratorEngine engine = engine(repo, tempDir.resolve("question-race-cooldowns.json"), alpha, beta, judge);
        RaceOutcome race = engine.race("How does steam route tasks?", opts);

        assertThat(race.winnerAgentId()).isEqualTo("beta");
        assertThat(race.judgeAgentId()).isEqualTo("judge");
        assertThat(race.rationale()).isEqualTo("Judged with judge-coord-model");
        assertThat(race.scores()).containsEntry("alpha", 80).containsEntry("beta", 94);
        assertThat(race.appliedToWorkspace()).isFalse();
        assertThat(race.candidates()).hasSize(2).allMatch(RaceOutcome.CandidateResult::succeeded);
        assertThat(race.candidates())
                .extracting(RaceOutcome.CandidateResult::agentId, RaceOutcome.CandidateResult::summaryText)
                .containsExactly(
                        org.assertj.core.groups.Tuple.tuple("alpha", "alpha-answer:alpha-worker-model"),
                        org.assertj.core.groups.Tuple.tuple("beta", "beta-answer:beta-worker-model")
                );

        ExecutionResult ask = engine.ask("How does steam route tasks?", List.of(), opts);
        assertThat(ask.isSuccess()).isTrue();
        assertThat(ask.agentId()).isEqualTo("alpha");
        assertThat(ask.stdout().trim()).isEqualTo("alpha-answer:alpha-coord-model");
        assertCleanRepo(repo);
    }

    private static String reviewGateScript(String reviewBody) {
        return """
                #!/bin/sh
                prompt=$(/bin/cat)
                if printf '%s' "$prompt" | /usr/bin/grep -q "lead architect"; then
                  printf '%s\\n' '{"mode":"EXECUTE","summary":"s","directResponse":null,"tasks":[{"id":"t1","title":"Write A","description":"Create module_a.txt","acceptance":"exists","dependsOn":[],"targetFiles":["module_a.txt"],"preferredSpecialty":"modules"},{"id":"t2","title":"Write B","description":"Create module_b.txt","acceptance":"exists","dependsOn":["t1"],"targetFiles":["module_b.txt"],"preferredSpecialty":"modules"}]}'
                  exit 0
                fi
                if printf '%s' "$prompt" | /usr/bin/grep -q "code reviewer"; then
                  REVIEW_BODY
                  exit 0
                fi
                if printf '%s' "$prompt" | /usr/bin/grep -q "implementation agent"; then
                  if printf '%s' "$prompt" | /usr/bin/grep -q "module_a.txt"; then printf '%s\\n' a > module_a.txt; fi
                  if printf '%s' "$prompt" | /usr/bin/grep -q "module_b.txt"; then printf '%s\\n' b > module_b.txt; fi
                  printf '%s\\n' implemented
                  exit 0
                fi
                printf '%s\\n' ok
                exit 0
                """.replace("REVIEW_BODY", reviewBody);
    }

    private static String reply(String raw) {
        return "printf '%s\\n' '" + raw.replace("'", "'\\''") + "'";
    }

    private void assertReviewBlocks(String reviewBody, boolean singleAgent, String expectedReason) throws Exception {
        Path repo = tempDir.resolve("gate-repo");
        Files.createDirectories(repo);
        initRepo(repo);
        Map<TaskPhase, Integer> strengths = Map.of(
                TaskPhase.PLAN, 90, TaskPhase.CODE, 90, TaskPhase.REVIEW, 80, TaskPhase.JUDGE, 40);
        Path alphaBin = writeExecutable(tempDir.resolve("gate-alpha"), reviewGateScript(reviewBody));
        AgentSpec alpha = agent("alpha", "vendor-a", alphaBin, strengths);
        OrchestratorEngine engine;
        if (singleAgent) {
            engine = engine(repo, tempDir.resolve("gate-cooldowns.json"), alpha);
        } else {
            Path betaBin = writeExecutable(tempDir.resolve("gate-beta"), reviewGateScript(reviewBody));
            engine = engine(repo, tempDir.resolve("gate-cooldowns.json"), alpha,
                    agent("beta", "vendor-b", betaBin, strengths));
        }
        OrchestratorEngine.RunOutcome outcome = engine.run("Implement modules", List.of(), options(2));

        OrchestratorEngine.TaskExecutionRecord t1 = record(outcome, "t1");
        OrchestratorEngine.TaskExecutionRecord t2 = record(outcome, "t2");
        assertThat(outcome.allSucceeded()).isFalse();
        assertThat(t1.approved()).isFalse();
        assertThat(t1.merged()).isFalse();
        assertThat(t1.summary()).contains(expectedReason).contains("分支已保留");
        assertThat(t2.approved()).isFalse();
        assertThat(t2.merged()).isFalse();
        assertThat(t2.authorAgentId()).isEqualTo("skipped");
        assertThat(repo.resolve("module_a.txt")).doesNotExist();
        assertThat(repo.resolve("module_b.txt")).doesNotExist();
        assertThat(git(repo, "log", "--format=%s")).doesNotContain("t1");
        String branch = git(repo, "branch", "--list", "steam/*");
        assertThat(branch).isNotBlank();
        String branchName = branch.lines().findFirst().orElseThrow().replace("*", "").trim();
        assertThat(git(repo, "show", "--stat", "--format=", branchName)).contains("module_a.txt");
        assertThat(branch.lines().filter(l -> !l.isBlank())).hasSize(1);
    }

    @Test
    void reviewerProcessFailureDoesNotApproveOrMerge() throws Exception {
        assertReviewBlocks("exit 3", false, "审查进程失败");
    }

    @Test
    void unusableReviewVerdictDoesNotApproveOrMerge() throws Exception {
        assertReviewBlocks("printf '%s\\n' 'This is not approved, but looks fine'", false, "JSON");
    }

    @Test
    void approveExampleEmbeddedInProseDoesNotApproveOrMerge() throws Exception {
        assertReviewBlocks(reply("Example: {\"decision\":\"APPROVE\",\"summary\":\"ok\"}"), false, "JSON");
    }

    @Test
    void escapedDuplicateDecisionKeyDoesNotApproveOrMerge() throws Exception {
        assertReviewBlocks(reply("{\"decision\":\"REVISE\",\"\\u0064ecision\":\"APPROVE\",\"summary\":\"x\"}"),
                false, "JSON");
    }

    @Test
    void approveCarryingRealFindingDoesNotApproveOrMerge() throws Exception {
        assertReviewBlocks(reply("{\"decision\":\"APPROVE\",\"summary\":\"ok\",\"issues\":[\"NPE in parse()\"]}"),
                false, "自相矛盾");
    }

    @Test
    void standaloneReviewFailsClosedOnReviewerFailureAndProse() throws Exception {
        for (String body : List.of("exit 3", "printf '%s\\n' 'not approved, LGTM maybe'")) {
            Path repo = tempDir.resolve("standalone-" + Math.abs(body.hashCode()));
            Files.createDirectories(repo);
            initRepo(repo);
            Files.writeString(repo.resolve("README.md"), "changed\n");
            Map<TaskPhase, Integer> strengths = Map.of(
                    TaskPhase.PLAN, 90, TaskPhase.CODE, 90, TaskPhase.REVIEW, 80, TaskPhase.JUDGE, 40);
            Path bin = writeExecutable(tempDir.resolve("sa-" + Math.abs(body.hashCode())), reviewGateScript(body));
            OrchestratorEngine engine = engine(repo, tempDir.resolve("sa-cd-" + Math.abs(body.hashCode()) + ".json"),
                    agent("alpha", "vendor-a", bin, strengths));
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> engine.reviewCurrentChanges(null, options(2)))
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("独立审查结论");
        }
    }

    @Test
    void ambiguousReviewVerdictDoesNotApproveOrMerge() throws Exception {
        assertReviewBlocks("printf '%s\\n' '{\"decision\":\"APPROVE\",\"summary\":\"a\"} {\"decision\":\"REVISE\",\"summary\":\"b\"}'",
                false, "JSON");
    }

    @Test
    void reviewerThatIsTheAuthorDoesNotApproveOrMerge() throws Exception {
        assertReviewBlocks("printf '%s\\n' '{\"decision\":\"APPROVE\",\"summary\":\"ok\",\"issues\":[]}'",
                true, "审查者与作者相同");
    }

    @Test
    void noReviewModeStillMergesWithoutReviewer() throws Exception {
        Path repo = tempDir.resolve("noreview-repo");
        Files.createDirectories(repo);
        initRepo(repo);
        Map<TaskPhase, Integer> strengths = Map.of(
                TaskPhase.PLAN, 90, TaskPhase.CODE, 90, TaskPhase.REVIEW, 80, TaskPhase.JUDGE, 40);
        Path bin = writeExecutable(tempDir.resolve("nr-alpha"), reviewGateScript("exit 3"));
        OrchestratorEngine engine = engine(repo, tempDir.resolve("nr-cooldowns.json"),
                agent("alpha", "vendor-a", bin, strengths));
        OrchestratorEngine.OrchestrationOptions noReview = new OrchestratorEngine.OrchestrationOptions(
                Set.of(), null, false, true, false, 3, 2, 2, true, Duration.ofSeconds(30));
        OrchestratorEngine.RunOutcome outcome = engine.run("Implement modules", List.of(), noReview);
        assertThat(outcome.allSucceeded()).isTrue();
        assertThat(record(outcome, "t1").merged()).isTrue();
        assertThat(repo.resolve("module_a.txt")).exists();
        assertThat(repo.resolve("module_b.txt")).exists();
    }

    @Test
    void dagWaveContinuesAndMergesSiblingWhenOneTaskHitsAllModelsCooling() throws Exception {
        Path repo = tempDir.resolve("all-cooling-dag-repo");
        Files.createDirectories(repo);
        initRepo(repo);

        String script = """
                #!/bin/sh
                if [ "$1" = "--version" ]; then
                  printf '1.0\\n'
                  exit 0
                fi
                prompt=$(/bin/cat)
                if printf '%s' "$prompt" | /usr/bin/grep -q "code reviewer"; then
                  printf '%s\\n' '{"decision":"APPROVE","summary":"Looks great","issues":[]}'
                  exit 0
                fi
                if printf '%s' "$prompt" | /usr/bin/grep -q "module_a.txt"; then
                  printf '%s\\n' 'module-a' > module_a.txt
                  printf '%s\\n' 'implemented-a'
                  exit 0
                fi
                if printf '%s' "$prompt" | /usr/bin/grep -q "module_b.txt"; then
                  sleep 0.2
                  printf '%s\\n' 'module-b' > module_b.txt
                  printf '%s\\n' 'implemented-b'
                  exit 0
                fi
                printf '%s\\n' 'ok'
                exit 0
                """;
        Path alphaBin = writeExecutable(tempDir.resolve("dag-alpha-cli"), script);
        Path coordBin = writeExecutable(tempDir.resolve("dag-coord-cli"), script);
        Map<TaskPhase, Integer> strengths = Map.of(
                TaskPhase.PLAN, 90,
                TaskPhase.CODE, 90,
                TaskPhase.REVIEW, 90
        );
        AgentSpec alpha = agent("alpha", "vendor-a", alphaBin, "--model", strengths);
        AgentSpec coord = agent("coord", "vendor-b", coordBin, "--model", strengths);
        AgentSpec ghost = new AgentSpec(
                "ghost", "ghost", "vendor-c", tempDir.resolve("missing-ghost-cli").toString(),
                List.of(), List.of(), List.of("--version"), "--model", null, strengths, List.of(), false
        );

        Path cooldownFile = tempDir.resolve("dag-cooling-cooldowns.json");
        CooldownStore store = new CooldownStore(cooldownFile);
        store.recordModel("coord", "r1", FailureKind.QUOTA_EXHAUSTED, 600, "quota");
        store.recordModel("coord", "r2", FailureKind.RATE_LIMITED, 600, "rate limit");

        ConsoleUi ui = new ConsoleUi(new PrintStream(OutputStream.nullOutputStream()), false, true, false);
        AgentRegistry registry = new AgentRegistry(store, List.of(alpha, coord, ghost), List.of(tempDir));
        OrchestratorEngine engine = new OrchestratorEngine(repo, registry, store, ui);

        OrchestratorEngine.OrchestrationOptions opts = new OrchestratorEngine.OrchestrationOptions(
                Set.of(),
                null,
                true,
                true,
                false,
                2,
                2,
                2,
                true,
                Duration.ofSeconds(30),
                "coord",
                Set.of("alpha", "coord"),
                List.of("ghost"),
                Map.of(
                        "coord", new ModelOptions("r1", null, List.of("r2")),
                        "alpha", new ModelOptions("a-rev", null)
                ),
                Map.of(
                        "alpha", new ModelOptions("w1", null),
                        "coord", new ModelOptions("w2", null)
                ),
                Map.of()
        );

        TaskNode t1 = new TaskNode("t1", "Write module A", "Create module_a.txt",
                "module_a.txt exists", List.of(), List.of("module_a.txt"), "modules", "alpha");
        TaskNode t2 = new TaskNode("t2", "Write module B", "Create module_b.txt",
                "module_b.txt exists", List.of(), List.of("module_b.txt"), "modules", "coord");

        WorktreeManager.GitContext gitCtx = new WorktreeManager().detectContext(repo).orElseThrow();
        List<OrchestratorEngine.TaskExecutionRecord> records = engine.executeDagWaves(
                List.of(t1, t2),
                gitCtx,
                "run-cool",
                opts,
                new PromptRulesLoader.LoadedRules(List.of(), "", false)
        );

        assertThat(records).hasSize(2);
        OrchestratorEngine.TaskExecutionRecord rec1 = records.stream()
                .filter(r -> "t1".equals(r.taskId())).findFirst().orElseThrow();
        OrchestratorEngine.TaskExecutionRecord rec2 = records.stream()
                .filter(r -> "t2".equals(r.taskId())).findFirst().orElseThrow();

        assertThat(rec1.approved()).isFalse();
        assertThat(rec1.merged()).isFalse();
        assertThat(rec1.failoverTrail()).contains("coord/r1:model_cooldown", "coord/r2:model_cooldown");
        assertThat(git(repo, "branch", "--list", "steam/run-cool/t1")).contains("steam/run-cool/t1");

        assertThat(rec2.approved()).isTrue();
        assertThat(rec2.merged()).isTrue();
        assertThat(rec2.authorAgentId()).isEqualTo("coord");
        assertThat(rec2.reviewerAgentId()).isEqualTo("alpha");
        assertThat(repo.resolve("module_b.txt")).content(StandardCharsets.UTF_8).isEqualTo("module-b\n");
        assertThat(git(repo, "ls-files")).contains("module_b.txt");
    }

    private static String raceScript(String id) {
        return """
                #!/bin/sh
                prompt=$(/bin/cat)
                if printf '%s' "$prompt" | /usr/bin/grep -q "impartial Judge"; then
                  printf '%s\\n' '{"winner":"beta","rationale":"Cleaner implementation","scores":{"alpha":82,"beta":95}}'
                  exit 0
                fi
                if printf '%s' "$prompt" | /usr/bin/grep -q "implementation agent"; then
                  printf '%s\\n' 'ID-solution' > solution.txt
                  printf '%s\\n' 'coded'
                  exit 0
                fi
                printf '%s\\n' 'ok'
                exit 0
                """.replace("ID-solution", id + "-solution");
    }

    private static OrchestratorEngine engine(Path repo, Path cooldownFile, AgentSpec... specs) {
        ConsoleUi ui = new ConsoleUi(new PrintStream(OutputStream.nullOutputStream()), false, true, false);
        return engine(repo, cooldownFile, ui, specs);
    }

    private static OrchestratorEngine engine(Path repo, Path cooldownFile, ConsoleUi ui, AgentSpec... specs) {
        CooldownStore store = new CooldownStore(cooldownFile);
        AgentRegistry registry = new AgentRegistry(store, List.of(specs), List.of(repo.getParent()));
        return new OrchestratorEngine(repo, registry, store, ui);
    }

    private static OrchestratorEngine.OrchestrationOptions options(int raceCompetitors) {
        return new OrchestratorEngine.OrchestrationOptions(
                Set.of(),
                null,
                true,
                true,
                false,
                3,
                2,
                raceCompetitors,
                true,
                Duration.ofSeconds(30)
        );
    }

    private static AgentSpec agent(String id, String vendor, Path executable, Map<TaskPhase, Integer> strengths) {
        return agent(id, vendor, executable, null, strengths);
    }

    private static AgentSpec agent(String id, String vendor, Path executable, String modelFlag, Map<TaskPhase, Integer> strengths) {
        return new AgentSpec(
                id,
                id,
                vendor,
                executable.toAbsolutePath().toString(),
                List.of(),
                List.of(),
                List.of("--version"),
                modelFlag,
                null,
                strengths,
                List.of("modules"),
                true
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

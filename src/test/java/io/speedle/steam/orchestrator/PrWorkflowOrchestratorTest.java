package io.speedle.steam.orchestrator;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.speedle.steam.agent.AgentRegistry;
import io.speedle.steam.agent.CooldownStore;
import io.speedle.steam.model.AgentSpec;
import io.speedle.steam.model.CoordinatorDecision;
import io.speedle.steam.model.CoordinatorDecision.PrReviewFinding;
import io.speedle.steam.model.FindingDisposition;
import io.speedle.steam.model.FindingPriority;
import io.speedle.steam.model.PrFeedbackItem;
import io.speedle.steam.model.PrFeedbackItem.SourceType;
import io.speedle.steam.model.PullRequestFeedback;
import io.speedle.steam.model.PullRequestInfo;
import io.speedle.steam.model.TaskNode;
import io.speedle.steam.model.TaskPhase;
import io.speedle.steam.model.TaskPlan;
import io.speedle.steam.orchestrator.OrchestratorEngine.OrchestrationOptions;
import io.speedle.steam.orchestrator.OrchestratorEngine.PreparedPlan;
import io.speedle.steam.orchestrator.OrchestratorEngine.RunOutcome;
import io.speedle.steam.pr.GitHubPrClient;
import io.speedle.steam.util.ConsoleUi;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class PrWorkflowOrchestratorTest {
    private static final String CROSS_APPROVAL = """
            {"decision":"APPROVE","summary":"Cross-review passed","findings":[]}
            """;
    private static final String COORDINATOR_APPROVAL = """
            {"decision":"APPROVED","summary":"Gate passed","triagedPriorities":{},"rejectedDispositions":{},"newFindings":[]}
            """;
    private static final String AGENT = """
            #!/bin/sh
            set -eu
            if [ "${1:-}" = '--version' ]; then echo 'fake 1.0'; exit; fi
            state=${0%/*}
            agent=${0##*/}
            prompt=$(cat)
            case "$prompt" in
                'You are the independent cross-reviewer'*)
                    printf '%s\n' "$prompt" >> "$state/$agent.cross.log"
                    if [ -f "$state/cross-fails" ]; then exit 1; fi
                    if [ -f "$state/$agent.cross-down" ]; then
                        echo 'RESOURCE_EXHAUSTED (code 429): Individual quota reached. Resets in 30m' >&2
                        exit 3
                    fi
                    if [ -f "$state/cross-first.json" ] && [ ! -f "$state/cross-first-used" ]; then
                        touch "$state/cross-first-used"
                        cat "$state/cross-first.json"
                    else
                        cat "$state/cross.json"
                    fi ;;
                'You are the Steam Coordinator performing final PR review'*)
                    printf '%s\n' "$prompt" >> "$state/$agent.coordinator.log"
                    if [ "$agent" = primary ] && [ -f "$state/primary-down" ]; then
                        echo 'RESOURCE_EXHAUSTED (code 429): Individual quota reached. Resets in 30m' >&2
                        exit 3
                    fi
                    cat "$state/coordinator.json" ;;
                'You are the Steam Coordinator taking over'*)
                    printf '%s\n' "$prompt" >> "$state/$agent.coordinator-repair.log"
                    if [ -f "$state/coord-repair-edit" ]; then
                        target=$(ls *.txt 2>/dev/null | head -n 1)
                        if [ -n "$target" ]; then
                            echo 'coordinator-repair' >> "$target"
                        else
                            echo 'coordinator-repair' > alpha.txt
                        fi
                    fi
                    echo 'coordinator repaired the branch' ;;
                'You are the impartial Judge'*)
                    echo '{"winner":"alpha","rationale":"Selected alpha"}' ;;
                'You are an implementation agent'*)
                    printf '%s\n' "$prompt" >> "$state/$agent.code.log"
                    task=$(printf '%s\n' "$prompt" | sed -n 's/^TASK ID: //p' | head -n 1)
                    if [ -f "$state/parallel" ]; then
                        case "$task" in
                            alpha|beta)
                                touch "$state/started-$task"
                                tries=0
                                until [ -f "$state/started-alpha" ] && [ -f "$state/started-beta" ]; do
                                    [ "$tries" -lt 100 ] || exit 1
                                    tries=$((tries + 1))
                                    sleep 0.05
                                done ;;
                            gamma)
                                test -f alpha.txt && test -f beta.txt ;;
                        esac
                    fi
                    case "$prompt" in
                        *'OUTSTANDING PR FEEDBACK:'*)
                            if [ -f "$state/edit-on-fix" ]; then echo 'fixed' >> "$task.txt"; fi
                            cat "$state/fix.json" ;;
                        *)
                            printf '%s\n' "$agent" > "$task.txt" ;;
                    esac ;;
                *) echo 'unexpected prompt' >&2; exit 1 ;;
            esac
            """;

    @TempDir Path temp;
    private Path repo;
    private Path remote;
    private String initialHead;
    private FakePrClient github;

    @BeforeEach
    void setup() throws IOException {
        repo = Files.createDirectory(temp.resolve("repo"));
        remote = Files.createDirectory(temp.resolve("bare"));
        git(repo, "init", "-b", "main");
        git(repo, "config", "core.hooksPath", "/dev/null");
        write(repo.resolve("VERSION"), "1.2.3\n");
        write(repo.resolve("pom.xml"), "<project><version>1.2.3</version></project>\n");
        git(repo, "add", ".");
        git(repo, "commit", "-m", "initial");
        initialHead = git(repo, "rev-parse", "HEAD");
        git(remote, "init", "--bare", "-b", "main");
        git(remote, "fetch", repo.toString(), "refs/heads/main:refs/heads/main");
        git(repo, "remote", "add", "origin", remote.toString());
        github = new FakePrClient();
        write(temp.resolve("cross.json"), CROSS_APPROVAL);
        write(temp.resolve("coordinator.json"), COORDINATOR_APPROVAL);
        write(temp.resolve("fix.json"), "{\"dispositions\":[]}");
    }

    @Test
    void publishesReviewsAndMergesTheApprovedHeadEvenWithNoReviewOption() throws IOException {
        RunOutcome outcome = run(options(Set.of("alpha", "beta"), 2, false, false), task("alpha", "alpha"));

        assertThat(outcome.allSucceeded()).as(outcome.finalAnswer()).isTrue();
        var record = outcome.taskRecords().getFirst();
        var submitted = github.prs.get(1);
        assertThat(record.prNumber()).isEqualTo(1);
        assertThat(record.prUrl()).isEqualTo("https://github.example/steam/test/pull/1");
        assertThat(record.headSha()).isEqualTo(submitted.info().headSha());
        assertThat(record.authorAgentId()).isEqualTo("alpha");
        assertThat(record.reviewerAgentId()).isEqualTo("beta");
        assertThat(record.coordinatorAgentId()).isEqualTo("primary");
        assertThat(record.coordinatorDecision()).isEqualTo(CoordinatorDecision.APPROVED);
        assertThat(record.merged()).isTrue();
        assertThat(outcome.finalAnswer()).contains(record.prUrl(), "PR #1", record.headSha(), "reviewer=beta", "primary APPROVED");
        assertThat(submitted.request.title()).isEqualTo("[alpha] Write alpha");
        assertThat(submitted.request.body()).contains("Steam task: alpha", "Author Worker: alpha", "Expected alpha.txt");
        assertThat(github.events).containsExactly("cross:APPROVE:1", "coordinator:APPROVE:1", "merge:1");
        assertThat(github.mergeHeads).containsExactly(record.headSha());
        assertThat(log("alpha.code")).contains("Do NOT run local merges, self-review, or run gh pr merge");
        assertThat(log("alpha.cross")).isEmpty();
        assertThat(log("beta.cross")).contains("diff --git a/alpha.txt b/alpha.txt", record.headSha());
        assertThat(log("primary.coordinator")).contains("diff --git a/alpha.txt b/alpha.txt", record.headSha());
        assertThat(git(repo, "rev-parse", "HEAD")).isEqualTo(git(remote, "rev-parse", "main"));
        assertThat(Files.readString(repo.resolve("VERSION"))).isEqualTo("1.2.3\n");
        assertThat(git(repo, "branch", "--list", "steam/*")).isEmpty();
        assertThat(git(repo, "worktree", "list").lines()).hasSize(1);
    }

    @ParameterizedTest
    @CsvSource({"missing-gh,Install gh", "unauthenticated,gh auth login", "missing-remote,Git remote", "detached,named base branch"})
    void prPreflightFailsBeforeAnyWorkerRuns(String failure, String message) {
        switch (failure) {
            case "missing-gh" -> github.availability = new GitHubPrClient.PrAvailability(false, false, "");
            case "unauthenticated" -> github.availability = new GitHubPrClient.PrAvailability(true, false, "");
            case "missing-remote" -> git(repo, "remote", "remove", "origin");
            case "detached" -> git(repo, "update-ref", "--no-deref", "HEAD", initialHead);
            default -> throw new IllegalArgumentException(failure);
        }

        assertThatThrownBy(() -> run(options(Set.of("alpha"), 2, true, false), task("alpha", "alpha")))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining(message).hasMessageContaining("--local-merge");
        assertThat(log("alpha.code")).isEmpty();
        assertThat(github.prs).isEmpty();
        assertThat(git(repo, "rev-parse", "HEAD")).isEqualTo(initialHead);
    }

    @Test
    void localMergeRequiresExplicitOptIn() {
        git(repo, "remote", "remove", "origin");
        RunOutcome outcome = run(options(Set.of("alpha"), 2, false, true), task("alpha", "alpha"));

        assertThat(outcome.allSucceeded()).as(outcome.finalAnswer()).isTrue();
        assertThat(outcome.taskRecords().getFirst().prNumber()).isNull();
        assertThat(github.availabilityChecks).isZero();
        assertThat(repo.resolve("alpha.txt")).exists();
    }

    @Test
    void applyingTheRaceWinnerUsesTheSamePrGate() {
        var outcome = engine().race("Implement the racing solution", options(Set.of("alpha", "beta"), 2, false, false));

        assertThat(outcome.appliedToWorkspace()).as(outcome.rationale()).isTrue();
        assertThat(outcome.winnerAgentId()).isEqualTo("alpha");
        assertThat(outcome.rationale()).contains("https://github.example/steam/test/pull/1");
        assertThat(github.events).containsExactly("cross:APPROVE:1", "coordinator:APPROVE:1", "merge:1");
        assertThat(repo.resolve("race-alpha.txt")).hasContent("alpha");
        assertThat(repo.resolve("race-beta.txt")).doesNotExist();
    }

    @Test
    void blocksWhenTheAuthorIsTheOnlyAgent() {
        var opts = new OrchestrationOptions(Set.of("alpha"), null, false, true, false,
                1, 2, 2, true, Duration.ofSeconds(10));
        var outcome = run(opts, task("alpha", "alpha"));

        assertBlocked(outcome, "No healthy non-author agent");
        assertThat(log("alpha.cross")).isEmpty();
    }

    @Test
    void fallsBackToANonAuthorOutsideTheWorkerPool() {
        var outcome = run(options(Set.of("alpha"), 2, true, false), task("alpha", "alpha"));

        assertThat(outcome.allSucceeded()).as(outcome.finalAnswer()).isTrue();
        assertThat(outcome.taskRecords().getFirst().reviewerAgentId()).isEqualTo("beta");
    }

    @Test
    void fallsBackWhenTheOnlyOtherWorkerExhaustsItsQuotaDuringReview() {
        write(temp.resolve("beta.cross-down"), "");

        var outcome = run(options(Set.of("alpha", "beta"), 2, true, false), task("alpha", "alpha"));

        assertThat(outcome.allSucceeded()).as(outcome.finalAnswer()).isTrue();
        var record = outcome.taskRecords().getFirst();
        assertThat(record.reviewerAgentId()).isEqualTo("primary");
        assertThat(record.failoverTrail()).containsSubsequence("beta:quota_exhausted", "primary:ok");
        assertThat(log("alpha.cross")).isEmpty();
    }

    @Test
    void failedReviewCannotApprove() {
        write(temp.resolve("cross-fails"), "");
        var outcome = run(options(Set.of("alpha", "beta"), 2, true, false), task("alpha", "alpha"));

        assertBlocked(outcome, "Cross-review failed");
        assertThat(github.events).isEmpty();
        assertThat(log("primary.coordinator")).isEmpty();
    }

    @ParameterizedTest
    @CsvSource({
            "GITHUB_REVIEWER,P0", "GITHUB_REVIEWER,P3", "CODEX,P1", "CODEX,P3",
            "ISSUE_COMMENT,P2", "CROSS_REVIEWER,P3", "COORDINATOR,P3"
    })
    void unresolvedFindingsFromAnySourceBlockWithGreenChecksAndResolvedThreads(SourceType source, FindingPriority priority) {
        github.seed = List.of(finding("existing", source, priority));
        var outcome = run(options(Set.of("alpha", "beta"), 2, true, false), task("alpha", "alpha"));

        assertBlocked(outcome, priority + " finding existing needs a valid disposition");
        assertThat(github.prs.get(1).info().checksPassed()).isTrue();
        assertThat(github.events).containsOnly("cross:APPROVE:1");
        assertThat(log("alpha.code")).contains("existing", source.name(), "\"threadResolved\" : true", "thread-existing");
    }

    @Test
    void legacyCrossReviewIssueIsPostedAndFixedOnTheSamePrAtANewHead() {
        write(temp.resolve("cross-first.json"), """
                {"decision":"REVISE","summary":"Needs a test","issues":["[P1] Test the error path"]}
                """);
        write(temp.resolve("edit-on-fix"), "");
        github.afterReview = post -> {
            if (post.event() == GitHubPrClient.ReviewEvent.REQUEST_CHANGES) {
                var finding = post.findings().getFirst();
                assertThat(finding.priority()).isEqualTo(FindingPriority.P1);
                write(temp.resolve("fix.json"), """
                        {"dispositions":[{"findingId":"%s","status":"FIXED"}]}
                        """.formatted(finding.id()));
            }
        };

        var outcome = run(options(Set.of("alpha", "beta"), 2, true, false), task("alpha", "alpha"));

        assertThat(outcome.allSucceeded()).as(outcome.finalAnswer()).isTrue();
        assertThat(github.prs).hasSize(1);
        assertThat(github.events).containsExactly("cross:REQUEST_CHANGES:1", "disposition:1",
                "cross:APPROVE:1", "coordinator:APPROVE:1", "merge:1");
        var first = github.posts.getFirst();
        var verified = github.posts.get(1);
        assertThat(verified.head()).isNotEqualTo(first.head());
        assertThat(github.mergeHeads).containsExactly(verified.head());
        assertThat(log("beta.cross")).contains(first.head(), verified.head(), "FIXED");
    }

    @ParameterizedTest
    @CsvSource({"P0,true", "P1,true", "P2,true", "P3,true", "P3,false"})
    void triageAndInapplicableDispositionRequireAnExplicitReason(FindingPriority priority, boolean hasReason) {
        github.seed = List.of(finding("untriaged", SourceType.INLINE_THREAD, null));
        write(temp.resolve("coordinator.json"), """
                {"decision":"APPROVED","triagedPriorities":{"untriaged":"%s"}}
                """.formatted(priority));
        write(temp.resolve("fix.json"), """
                {"dispositions":[{"findingId":"untriaged","status":"INAPPLICABLE","reason":"%s"}]}
                """.formatted(hasReason ? "The feature is disabled on this path" : " "));
        github.afterDisposition = ignored -> write(temp.resolve("coordinator.json"), COORDINATOR_APPROVAL);

        var outcome = run(options(Set.of("alpha", "beta"), 2, true, false), task("alpha", "alpha"));

        assertThat(github.dispositions).singleElement().satisfies(post -> {
            assertThat(post.thread()).isEqualTo("thread-untriaged");
            assertThat(post.value().priority()).isEqualTo(priority);
            assertThat(post.value().status()).isEqualTo(FindingDisposition.Status.INAPPLICABLE);
        });
        assertThat(log("alpha.code")).contains("\"effectivePriority\" : \"" + priority + "\"");
        assertThat(outcome.allSucceeded()).as(outcome.finalAnswer()).isEqualTo(hasReason);
        if (!hasReason) {
            assertBlocked(outcome, priority + " finding untriaged needs a valid disposition");
        }
    }

    @Test
    void aFindingWithoutTriageStillBlocksAfterTheWorkerReturnsADisposition() {
        github.seed = List.of(finding("untriaged", SourceType.ISSUE_COMMENT, null));
        write(temp.resolve("fix.json"), """
                {"dispositions":[{"findingId":"untriaged","status":"FIXED","priority":"P3"}]}
                """);

        var outcome = run(options(Set.of("alpha", "beta"), 2, true, false), task("alpha", "alpha"));

        assertBlocked(outcome, "Finding untriaged needs a priority");
        assertThat(github.dispositions.getFirst().value().priority()).isNull();
    }

    @Test
    void coordinatorRejectionGoesBackToTheAuthorAndBlocksMerge() {
        github.seed = List.of(finding("invalid", SourceType.CODEX, FindingPriority.P3));
        write(temp.resolve("fix.json"), """
                {"dispositions":[{"findingId":"invalid","status":"INAPPLICABLE","reason":"Unreachable"}]}
                """);
        github.afterDisposition = ignored -> write(temp.resolve("coordinator.json"), """
                {"decision":"APPROVED","rejectedDispositions":{"invalid":"The public API reaches this branch"}}
                """);

        var outcome = run(options(Set.of("alpha", "beta"), 3, true, false), task("alpha", "alpha"));

        assertBlocked(outcome, "Coordinator rejected finding dispositions");
        assertThat(log("alpha.code")).contains("The public API reaches this branch");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void omittedRejectionClearsOnlyAfterAReplacementDisposition(boolean replaceDisposition) {
        github.seed = List.of(finding("invalid", SourceType.CODEX, FindingPriority.P3));
        write(temp.resolve("fix.json"), """
                {"dispositions":[{"findingId":"invalid","status":"INAPPLICABLE","reason":"Unreachable"}]}
                """);
        github.afterDisposition = ignored -> {
            if (github.dispositions.size() == 1) {
                write(temp.resolve("coordinator.json"), """
                        {"decision":"REVISE","rejectedDispositions":{"invalid":"The public API reaches this branch"}}
                        """);
                write(temp.resolve("fix.json"), replaceDisposition ? """
                        {"dispositions":[{"findingId":"invalid","status":"FIXED"}]}
                        """ : "{\"dispositions\":[]}");
            }
        };
        github.afterReview = post -> {
            if (github.posts.size() == 3) {
                write(temp.resolve("coordinator.json"), COORDINATOR_APPROVAL);
            }
        };

        var outcome = run(options(Set.of("alpha", "beta"), 3, true, false), task("alpha", "alpha"));

        assertThat(outcome.allSucceeded()).as(outcome.finalAnswer()).isEqualTo(replaceDisposition);
        assertThat(log("alpha.code")).contains("The public API reaches this branch");
        if (!replaceDisposition) {
            assertBlocked(outcome, "Coordinator rejected finding dispositions");
        }
    }

    @Test
    void newCoordinatorFindingIsPostedFixedAndReassessedBeforeMerge() {
        write(temp.resolve("coordinator.json"), """
                {"decision":"REVISE","newFindings":[{"id":"coord","priority":"P3","path":"alpha.txt","line":1,"message":"Clarify the input"}]}
                """);
        write(temp.resolve("fix.json"), """
                {"dispositions":[{"findingId":"coord","status":"FIXED"}]}
                """);
        github.afterDisposition = ignored -> write(temp.resolve("coordinator.json"), COORDINATOR_APPROVAL);

        var outcome = run(options(Set.of("alpha", "beta"), 2, true, false), task("alpha", "alpha"));

        assertThat(outcome.allSucceeded()).as(outcome.finalAnswer()).isTrue();
        assertThat(github.events).containsExactly("cross:APPROVE:1", "coordinator:COMMENT:1", "disposition:1",
                "cross:APPROVE:1", "coordinator:APPROVE:1", "merge:1");
        assertThat(log("alpha.code")).contains("Clarify the input", "COORDINATOR");
    }

    @Test
    void coordinatorBlockedStopsEvenWhenTheCrossReviewerApproved() {
        write(temp.resolve("coordinator.json"), """
                {"decision":"BLOCKED","summary":"Needs human validation"}
                """);

        var outcome = run(options(Set.of("alpha", "beta"), 3, true, false), task("alpha", "alpha"));

        assertBlocked(outcome, "Coordinator blocked the PR. Needs human validation");
        assertThat(outcome.taskRecords().getFirst().coordinatorDecision()).isEqualTo(CoordinatorDecision.BLOCKED);
        assertThat(log("alpha.code")).doesNotContain("OUTSTANDING PR FEEDBACK");
    }

    @Test
    void coordinatorDecisionForTheOldHeadDoesNotBlockTheNewHead() {
        github.afterDiff = number -> {
            if (github.diffReads == 2) {
                write(temp.resolve("coordinator.json"), "{\"decision\":\"BLOCKED\"}");
                github.advanceHead(number);
            } else if (github.diffReads == 4) {
                write(temp.resolve("coordinator.json"), COORDINATOR_APPROVAL);
            }
        };

        var outcome = run(options(Set.of("alpha", "beta"), 2, true, false), task("alpha", "alpha"));

        assertThat(outcome.allSucceeded()).as(outcome.finalAnswer()).isTrue();
        String oldHead = github.posts.getFirst().head();
        String newHead = outcome.taskRecords().getFirst().headSha();
        assertThat(newHead).isNotEqualTo(oldHead);
        assertThat(github.posts).extracting(ReviewPost::head).containsExactly(oldHead, newHead, newHead);
        assertThat(github.mergeHeads).containsExactly(newHead);
    }

    @Test
    void feedbackArrivingDuringFinalApprovalForcesCoordinatorReassessment() {
        github.afterReview = post -> {
            if (post.body().contains(GitHubPrClient.FINAL_APPROVAL_MARKER)) {
                github.prs.get(post.number()).items.add(finding("late", SourceType.CODEX, FindingPriority.P3));
            }
        };

        var outcome = run(options(Set.of("alpha", "beta"), 2, true, false), task("alpha", "alpha"));

        assertBlocked(outcome, "P3 finding late needs a valid disposition");
        assertThat(github.events).containsExactly("cross:APPROVE:1", "coordinator:APPROVE:1");
        assertThat(log("primary.coordinator")).contains("late");
        assertThat(log("beta.cross")).doesNotContain("late");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void headChangeRequiresNewCrossAndCoordinatorReview(boolean atMerge) {
        if (atMerge) {
            github.changeHeadAtMerge = true;
        } else {
            github.afterReview = post -> {
                if (post.body().contains(GitHubPrClient.FINAL_APPROVAL_MARKER) && github.posts.size() == 2) {
                    github.advanceHead(post.number());
                }
            };
        }

        var outcome = run(options(Set.of("alpha", "beta"), 2, true, false), task("alpha", "alpha"));

        assertThat(outcome.allSucceeded()).as(outcome.finalAnswer()).isTrue();
        String firstHead = github.posts.getFirst().head();
        String finalHead = outcome.taskRecords().getFirst().headSha();
        assertThat(finalHead).isNotEqualTo(firstHead);
        assertThat(github.mergeHeads).containsExactlyElementsOf(atMerge ? List.of(firstHead, finalHead) : List.of(finalHead));
        assertThat(github.posts.stream().filter(p -> p.event() == GitHubPrClient.ReviewEvent.APPROVE)
                .map(ReviewPost::head)).containsExactly(firstHead, firstHead, finalHead, finalHead);
    }

    @Test
    void parallelDagReviewsUseCoordinatorFailoverAndSyncBeforeDependentWave() {
        write(temp.resolve("parallel"), "");
        write(temp.resolve("primary-down"), "");
        var outcome = run(options(Set.of("alpha", "beta"), 2, true, false),
                task("alpha", "alpha"), task("beta", "beta"), task("gamma", "alpha", "alpha", "beta"));

        assertThat(outcome.allSucceeded()).as(outcome.finalAnswer()).isTrue();
        assertThat(outcome.taskRecords()).hasSize(3).allSatisfy(record -> {
            assertThat(record.coordinatorAgentId()).isEqualTo("backup");
            assertThat(record.authorAgentId()).isNotEqualTo(record.reviewerAgentId());
            assertThat(record.merged()).isTrue();
        });
        assertThat(outcome.taskRecords().stream().flatMap(r -> r.failoverTrail().stream()))
                .contains("primary:quota_exhausted", "backup:ok");
        assertThat(github.prs).hasSize(3);
        int dependentPr = outcome.taskRecords().getLast().prNumber();
        assertThat(github.events).last().isEqualTo("merge:" + dependentPr);
        assertThat(repo.resolve("alpha.txt")).hasContent("alpha");
        assertThat(repo.resolve("beta.txt")).hasContent("beta");
        assertThat(repo.resolve("gamma.txt")).hasContent("alpha");
        assertThat(git(repo, "rev-parse", "HEAD")).isEqualTo(git(remote, "rev-parse", "main"));
        assertThat(git(repo, "worktree", "list").lines()).hasSize(1);
    }

    @Test
    void repeatedFindingsAtTheSameHeadReturnResumablePendingWithoutAnotherRepair() {
        github.seed = List.of(finding("stuck", SourceType.CODEX, FindingPriority.P2));
        write(temp.resolve("edit-on-fix"), "");
        write(temp.resolve("fix.json"), """
                {"dispositions":[{"findingId":"stuck","status":"FIXED"}]}
                """);
        String[] frozenHead = {null};
        github.afterDisposition = ignored -> {
            var pr = github.prs.get(1);
            pr.dispositions.clear();
            // Rewind to the pre-revise head that was fingerprinted so the next pass sees a duplicate.
            if (frozenHead[0] == null) {
                frozenHead[0] = git(remote, "rev-parse", pr.request.headBranch() + "^");
            }
            git(remote, "update-ref", "refs/heads/" + pr.request.headBranch(), frozenHead[0]);
        };

        var first = run(options(Set.of("alpha", "beta"), 4, true, false, 16), task("alpha", "alpha"));
        assertThat(first.allSucceeded()).isFalse();
        assertThat(first.taskRecords().getFirst().coordinatorDecision()).isEqualTo(CoordinatorDecision.PENDING);
        assertThat(first.finalAnswer()).contains("Duplicate actionable findings", "Resumable pending");
        assertThat(first.taskRecords().getFirst().reviewRounds()).isEqualTo(1);
        int fixPrompts = log("alpha.code").split("OUTSTANDING PR FEEDBACK:", -1).length - 1;
        assertThat(fixPrompts).isEqualTo(1);
        assertThat(github.mergeHeads).isEmpty();
    }

    @Test
    void reconstructedRunWithSameIssueResumesExistingPrWithoutRegeneratingInitialWork() {
        github.checksPassed = false;

        var first = run(options(Set.of("alpha", "beta"), 3, true, false, 16), task("alpha", "alpha"));
        assertThat(first.allSucceeded()).isFalse();
        assertThat(first.taskRecords().getFirst().coordinatorDecision()).isEqualTo(CoordinatorDecision.PENDING);
        assertThat(first.finalAnswer()).containsIgnoringCase("waiting").contains("Resumable pending");
        assertThat(github.prs).hasSize(1);
        assertThat(github.mergeHeads).isEmpty();
        String branch = github.prs.get(1).request.headBranch();
        String head = github.prs.get(1).info().headSha();
        assertThat(log("alpha.code")).contains("TASK ID: alpha");
        assertThat(log("alpha.code")).doesNotContain("OUTSTANDING PR FEEDBACK");

        github.checksPassed = true;
        var second = run(options(Set.of("alpha", "beta"), 3, true, false, 16), task("alpha", "alpha"));
        assertThat(second.allSucceeded()).as(second.finalAnswer()).isTrue();
        assertThat(second.taskRecords().getFirst().prNumber()).isEqualTo(1);
        assertThat(github.prs).hasSize(1);
        assertThat(github.prs.get(1).request.headBranch()).isEqualTo(branch);
        assertThat(github.prs.get(1).info().headSha()).isEqualTo(head);
        String resumedCode = log("alpha.code");
        int initialPrompts = resumedCode.split("(?m)^TASK ID: alpha$", -1).length - 1;
        assertThat(initialPrompts).isEqualTo(1);
        assertThat(resumedCode).doesNotContain("OUTSTANDING PR FEEDBACK");
        assertThat(github.events).contains("merge:1");
    }

    @Test
    void tenthFreshRoundRunsTangibleCoordinatorRepairCommitThenEscalatesWhenStillBlocked() {
        github.seed = List.of(finding("stuck", SourceType.INLINE_THREAD, FindingPriority.P1));
        write(temp.resolve("edit-on-fix"), "");
        write(temp.resolve("coord-repair-edit"), "");
        write(temp.resolve("fix.json"), """
                {"dispositions":[{"findingId":"stuck","status":"FIXED"}]}
                """);
        github.afterDisposition = ignored -> github.clearDispositions(1);

        var outcome = run(options(Set.of("alpha", "beta"), 10, true, false, 16), task("alpha", "alpha"));

        assertThat(outcome.allSucceeded()).isFalse();
        var record = outcome.taskRecords().getFirst();
        assertThat(record.reviewRounds()).isGreaterThanOrEqualTo(10);
        assertThat(record.coordinatorDecision()).isEqualTo(CoordinatorDecision.BLOCKED);
        assertThat(outcome.finalAnswer()).contains("Escalated", "operational notification");
        assertThat(log("primary.coordinator-repair")).contains("COORDINATOR TAKEOVER REPAIR", "stuck");
        String branch = github.prs.get(1).request.headBranch();
        assertThat(git(remote, "log", "--oneline", branch)).contains("coordinator repair after review limit");
        assertThat(git(remote, "show", branch + ":alpha.txt")).contains("coordinator-repair");
        assertThat(github.mergeHeads).isEmpty();
        var progress = new io.speedle.steam.pr.PrProgressStore(repo)
                .load(16, 1, branch)
                .orElseThrow();
        assertThat(progress.status()).isEqualTo(io.speedle.steam.pr.PrProgressStore.STATUS_ESCALATED);
        assertThat(progress.completedReviewFixRounds()).isGreaterThanOrEqualTo(10);
    }

    private OrchestrationOptions options(Set<String> workers, int rounds, boolean review, boolean local) {
        return options(workers, rounds, review, local, local ? null : 16);
    }

    private OrchestrationOptions options(Set<String> workers, int rounds, boolean review, boolean local, Integer issue) {
        return new OrchestrationOptions(Set.of(), null, review, true, false,
                2, rounds, 2, true, Duration.ofSeconds(10), "primary", workers, List.of("backup"),
                Map.of(), Map.of(), local, issue);
    }

    private static TaskNode task(String id, String worker, String... dependencies) {
        return new TaskNode(id, "Write " + id, "Create " + id + ".txt", "Expected " + id + ".txt",
                List.of(dependencies), List.of(id + ".txt"), "code", worker);
    }

    private RunOutcome run(OrchestrationOptions options, TaskNode... tasks) {
        var plan = new TaskPlan(TaskPlan.PlanMode.EXECUTE, "Test plan", null, List.of(tasks));
        return engine().executePreparedPlan(new PreparedPlan("EXECUTE", "primary", null, plan, true), options);
    }

    private OrchestratorEngine engine() {
        var store = new CooldownStore(temp.resolve("cooldowns.json"));
        var registry = new AgentRegistry(store, List.of(agent("alpha", 100), agent("beta", 95),
                agent("primary", 30), agent("backup", 25)), List.of(temp));
        var ui = new ConsoleUi(new PrintStream(OutputStream.nullOutputStream()), false, true, false);
        return new OrchestratorEngine(repo, registry, store, ui, github);
    }

    private AgentSpec agent(String id, int strength) {
        Path executable = temp.resolve(id);
        write(executable, AGENT);
        try {
            Files.setPosixFilePermissions(executable, PosixFilePermissions.fromString("rwxr-xr-x"));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return new AgentSpec(id, id, id, executable.toString(), List.of(), List.of(),
                List.of("--version"), null, null, Map.of(TaskPhase.CODE, strength, TaskPhase.REVIEW, strength),
                List.of(), true);
    }

    private void assertBlocked(RunOutcome outcome, String reason) {
        assertThat(outcome.allSucceeded()).as(outcome.finalAnswer()).isFalse();
        assertThat(outcome.finalAnswer()).contains(reason, "Worktree and branch preserved");
        assertThat(outcome.taskRecords().getFirst().merged()).isFalse();
        assertThat(github.mergeHeads).isEmpty();
        assertThat(git(repo, "rev-parse", "HEAD")).isEqualTo(initialHead);
        assertThat(git(repo, "branch", "--list", "steam/*")).isNotEmpty();
        assertThat(git(repo, "worktree", "list").lines()).hasSize(2);
    }

    private static PrFeedbackItem finding(String id, SourceType source, FindingPriority priority) {
        return new PrFeedbackItem(id, source, "external-user", "Check this edge case", "alpha.txt", 1,
                "thread-" + id, true, priority, null, null);
    }

    private String log(String name) {
        Path path = temp.resolve(name + ".log");
        try {
            return Files.exists(path) ? Files.readString(path) : "";
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static void write(Path path, String text) {
        try {
            Files.writeString(path, text);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static String git(Path dir, String... args) {
        List<String> command = new ArrayList<>(List.of("git"));
        command.addAll(List.of(args));
        try {
            var builder = new ProcessBuilder(command).directory(dir.toFile()).redirectErrorStream(true);
            builder.environment().putAll(Map.of("GIT_CONFIG_GLOBAL", "/dev/null", "GIT_CONFIG_SYSTEM", "/dev/null",
                    "GIT_AUTHOR_NAME", "Steam test", "GIT_AUTHOR_EMAIL", "steam@localhost",
                    "GIT_COMMITTER_NAME", "Steam test", "GIT_COMMITTER_EMAIL", "steam@localhost"));
            var process = builder.start();
            String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8).strip();
            assertThat(process.waitFor()).as("%s in %s: %s", command, dir, output).isZero();
            return output;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    private record ReviewPost(int number, String head, GitHubPrClient.ReviewEvent event, String body,
                              List<PrReviewFinding> findings) {}

    private record DispositionPost(String thread, FindingDisposition value) {}

    private final class FakePrClient implements GitHubPrClient {
        private PrAvailability availability = new PrAvailability(true, true, "");
        private int availabilityChecks;
        private final Map<Integer, MockPr> prs = new HashMap<>();
        private final List<ReviewPost> posts = new ArrayList<>();
        private final List<DispositionPost> dispositions = new ArrayList<>();
        private final List<String> events = new ArrayList<>();
        private final List<String> mergeHeads = new ArrayList<>();
        private List<PrFeedbackItem> seed = List.of();
        private int diffReads;
        private Consumer<Integer> afterDiff = ignored -> {};
        private Consumer<ReviewPost> afterReview = ignored -> {};
        private Consumer<DispositionPost> afterDisposition = ignored -> {};
        private boolean changeHeadAtMerge;
        private boolean checksPassed = true;

        private void clearDispositions(int number) {
            prs.get(number).dispositions.clear();
        }

        @Override
        public PrAvailability checkAvailability(Path root) {
            availabilityChecks++;
            return availability;
        }

        @Override
        public synchronized java.util.Optional<PullRequestInfo> findOpenPullRequest(Path root, String head, String base) {
            return prs.values().stream()
                    .filter(pr -> pr.request.headBranch().equals(head) && pr.request.baseBranch().equals(base))
                    .map(MockPr::info)
                    .findFirst();
        }

        @Override
        public synchronized PullRequestInfo createPullRequest(Path root, CreatePrRequest request) {
            var pr = new MockPr(prs.size() + 1, request);
            prs.put(pr.number, pr);
            return pr.info();
        }

        @Override
        public synchronized void commentOnIssue(Path root, Integer issueNumber, String body) {
            // Progress comments are tracked separately so PR gate event assertions stay focused.
        }

        @Override
        public synchronized String getPullRequestDiff(Path root, int number, int maxChars) {
            MockPr pr = prs.get(number);
            String diff = git(remote, "diff", pr.request.baseBranch() + "..." + pr.request.headBranch());
            diffReads++;
            afterDiff.accept(number);
            return diff;
        }

        @Override
        public synchronized PullRequestFeedback getPullRequestFeedback(Path root, int number) {
            var pr = prs.get(number);
            PullRequestInfo info = pr.info();
            List<PrFeedbackItem> items = new ArrayList<>(pr.items);
            Map<String, FindingDisposition> dispositions = new HashMap<>(pr.dispositions);
            var completion = new io.speedle.steam.model.ReviewCompletion(io.speedle.steam.model.ReviewCompletion.Source.CODEX,
                    info.headSha(), "chatgpt-codex-connector[bot]", "official-bot-" + info.headSha(), null);
            return new PullRequestFeedback(info, items, dispositions, null, List.of(completion));
        }

        @Override
        public synchronized void submitReview(Path root, int number, String sha, ReviewEvent event, String body,
                                              List<PrReviewFinding> findings) {
            var pr = prs.get(number);
            boolean coordinator = body.startsWith("<!-- steam-coordinator -->");
            events.add((coordinator ? "coordinator:" : "cross:") + event + ":" + number);
            findings.forEach(f -> pr.items.add(new PrFeedbackItem(f.id(),
                    coordinator ? SourceType.COORDINATOR : SourceType.CROSS_REVIEWER, "steam", f.message(),
                    f.path(), f.line(), null, true, f.priority(), sha, null)));
            var post = new ReviewPost(number, sha, event, body, List.copyOf(findings));
            posts.add(post);
            afterReview.accept(post);
        }

        @Override
        public synchronized void recordDisposition(Path root, int number, String thread, FindingDisposition disposition) {
            events.add("disposition:" + number);
            prs.get(number).dispositions.put(disposition.findingId(), disposition);
            var post = new DispositionPost(thread, disposition);
            dispositions.add(post);
            afterDisposition.accept(post);
        }

        @Override
        public synchronized PrMergeResult mergePullRequest(Path root, int number, String expectedHeadSha) {
            mergeHeads.add(expectedHeadSha);
            var pr = prs.get(number);
            if (changeHeadAtMerge) {
                changeHeadAtMerge = false;
                advanceHead(number);
            }
            if (!pr.info().headSha().equals(expectedHeadSha)) {
                events.add("mismatch:" + number);
                return new PrMergeResult(false, true, null, "head changed");
            }
            String base = git(remote, "rev-parse", pr.request.baseBranch());
            String tree = git(remote, "merge-tree", "--write-tree", base, expectedHeadSha);
            String merge = git(remote, "commit-tree", tree, "-p", base, "-p", expectedHeadSha, "-m", "Merge test PR " + number);
            git(remote, "update-ref", "refs/heads/" + pr.request.baseBranch(), merge, base);
            events.add("merge:" + number);
            return new PrMergeResult(true, false, merge, "");
        }

        private void advanceHead(int number) {
            var pr = prs.get(number);
            String head = pr.info().headSha();
            String tree = git(remote, "rev-parse", head + "^{tree}");
            String advanced = git(remote, "commit-tree", tree, "-p", head, "-m", "Concurrent push");
            git(remote, "update-ref", "refs/heads/" + pr.request.headBranch(), advanced, head);
        }

        private final class MockPr {
            private final int number;
            private final CreatePrRequest request;
            private final List<PrFeedbackItem> items = new ArrayList<>(seed);
            private final Map<String, FindingDisposition> dispositions = new HashMap<>();

            private MockPr(int number, CreatePrRequest request) {
                this.number = number;
                this.request = request;
            }

            private PullRequestInfo info() {
                String head = git(remote, "rev-parse", request.headBranch());
                return new PullRequestInfo(number, "https://github.example/steam/test/pull/" + number,
                        request.headBranch(), request.baseBranch(), head, "OPEN", checksPassed,
                        checksPassed ? "green" : "pending");
            }
        }
    }
}

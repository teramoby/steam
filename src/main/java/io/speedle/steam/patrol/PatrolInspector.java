package io.speedle.steam.patrol;

import static io.speedle.steam.patrol.PatrolFinding.Severity.CRITICAL;
import static io.speedle.steam.patrol.PatrolFinding.Severity.INFO;
import static io.speedle.steam.patrol.PatrolFinding.Severity.WARN;
import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.speedle.steam.agent.CooldownStore;
import io.speedle.steam.merge.MergeQueueItem;
import io.speedle.steam.merge.MergeQueueStore;
import io.speedle.steam.patrol.PatrolFinding.Severity;
import io.speedle.steam.util.ChildEnvironment;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** Observes on-disk and optional GitHub state; never repairs it or runs queue operations. */
public final class PatrolInspector {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Duration GIT_TIMEOUT = Duration.ofSeconds(3);
    private static final Duration GH_TIMEOUT = Duration.ofSeconds(10);
    private static final int MAX_GITHUB_PRS = 100;
    private static final int OUTPUT_LIMIT = 2 * 1024 * 1024;
    private static final Set<String> FAILED_CHECKS =
            Set.of("FAILURE", "ERROR", "TIMED_OUT", "ACTION_REQUIRED", "STARTUP_FAILURE");
    private static final Set<String> GIT_REPO_ENV = Set.of("GIT_DIR", "GIT_COMMON_DIR", "GIT_WORK_TREE");
    private final Path workspace;
    private final CooldownStore cooldowns;
    private final Duration staleAfter;
    private final Clock clock;
    private final ReadCommand command;

    public PatrolInspector(Path workspace, CooldownStore cooldowns, Duration staleAfter, Clock clock) {
        this(workspace, cooldowns, staleAfter, clock, PatrolInspector::runReadCommand);
    }

    PatrolInspector(Path workspace, CooldownStore cooldowns, Duration staleAfter, Clock clock, ReadCommand command) {
        this.workspace = workspace.toAbsolutePath().normalize();
        this.cooldowns = cooldowns;
        this.staleAfter = staleAfter;
        this.clock = clock;
        this.command = command;
    }

    public PatrolReport inspect(boolean github) throws InterruptedException {
        Instant now = clock.instant();
        Instant cutoff = now.minus(staleAfter);
        List<PatrolFinding> findings = new ArrayList<>();
        Path repo = workspace;
        Path commonDir = null;
        try {
            repo = gitPath(workspace, "--show-toplevel");
            commonDir = gitPath(repo, "--git-common-dir");
        } catch (IOException e) {
            add(findings, WARN, "repo", workspace.toString(), "Could not resolve Git repository state",
                    "Check that git is installed and the checkout is a Git repository");
        }

        Path steam = repo.resolve(".steam");
        Set<Path> prunable = commonDir == null ? Set.of() : inspectGitWorktrees(repo, findings);
        inspectWorktrees(steam.resolve("worktrees"), cutoff, prunable, findings);
        if (commonDir != null) inspectWorktrees(commonDir.resolve("steam-worktrees"), cutoff, prunable, findings);
        inspectRuns(steam.resolve("runs"), cutoff, findings);
        for (var entry : cooldowns.listActive(now.getEpochSecond())) {
            add(findings, WARN, "cooldown", entry.agentId(),
                    entry.kind() + " cooldown resets in " + entry.remainingSeconds(now.getEpochSecond()) + "s",
                    "Wait for reset or choose another worker");
        }
        inspectQueue(repo, commonDir != null, cutoff, findings);
        if (github && !Thread.currentThread().isInterrupted()) inspectGithub(repo, findings);

        return new PatrolReport(now, findings, Map.of(
                "critical", count(findings, CRITICAL), "warn", count(findings, WARN),
                "info", count(findings, INFO), "githubRequested", github, "gitResolved", commonDir != null));
    }

    private Set<Path> inspectGitWorktrees(Path repo, List<PatrolFinding> findings) throws InterruptedException {
        Set<Path> prunable = new HashSet<>();
        try {
            Path path = null;
            for (String field : git(repo, "worktree", "list", "--porcelain", "-z").split("\0")) {
                if (field.startsWith("worktree ")) path = Path.of(field.substring(9)).normalize();
                else if (field.isEmpty()) path = null;
                else if (path != null && (field.equals("prunable") || field.startsWith("prunable "))) {
                    prunable.add(path);
                    add(findings, WARN, "worktree", path.toString(), "Git marks this worktree prunable",
                            "Confirm no worker needs it before cleaning up");
                }
            }
        } catch (IOException e) {
            add(findings, WARN, "worktree", repo.toString(), "Could not list registered Git worktrees",
                    "Check Git worktree metadata manually");
        }
        return prunable;
    }

    private void inspectWorktrees(Path root, Instant cutoff, Set<Path> prunable, List<PatrolFinding> findings) {
        scan(root, findings, "worktree", path -> {
            if (Files.isDirectory(path, NOFOLLOW_LINKS) && !prunable.contains(path) && stale(path, cutoff)) {
                add(findings, WARN, "worktree", path.toString(), "Worktree directory is old; may still be in use",
                        "Confirm worker status before cleaning up");
            }
        });
    }

    private void inspectRuns(Path root, Instant cutoff, List<PatrolFinding> findings) {
        scan(root, findings, "run", path -> {
            String name = path.getFileName().toString();
            boolean incomplete;
            if (Files.isDirectory(path, NOFOLLOW_LINKS)) {
                incomplete = !hasReport(path.resolve(".worker-report.md")) && !hasReport(path.resolve("report.md"));
            } else if (name.endsWith(".log") && Files.isRegularFile(path, NOFOLLOW_LINKS)) {
                Path report = root.resolve(name.substring(0, name.length() - 4) + ".last.md");
                incomplete = !hasReport(report);
            } else return;
            if (stale(path, cutoff)) {
                add(findings, incomplete ? WARN : INFO, "run", path.toString(),
                        incomplete ? "Stale run with no current completion report" : "Old run with a completion report",
                        incomplete ? "Check worker status and logs" : "Review retention if needed");
            } else if (incomplete) {
                add(findings, INFO, "run", path.toString(), "No completion report yet", "May still be running");
            }
        });
    }

    private void inspectQueue(Path repo, boolean git, Instant cutoff, List<PatrolFinding> findings) {
        List<MergeQueueItem> items;
        try {
            items = new MergeQueueStore(repo).snapshot();
        } catch (IOException e) {
            add(findings, WARN, "merge-queue", "merge-queue.json", "Could not read queue snapshot",
                    "Check the queue file manually");
            return;
        }
        MergeQueueItem head = MergeQueueStore.nextReady(items);
        for (MergeQueueItem item : items) {
            if (item.held()) {
                add(findings, WARN, "merge-queue", item.id(), "Held"
                                + (item.holdReason() == null ? "" : ": " + item.holdReason()),
                        "Review the hold before releasing");
                continue;
            }
            if (item == head && git) {
                try {
                    if (!reviewedHeadMatches(repo, item)) {
                        add(findings, CRITICAL, "merge-queue", item.id(),
                                "Queue head no longer matches its reviewed branch tip",
                                "Verify the branch and re-enqueue a reviewed head");
                        continue;
                    }
                } catch (IOException | InterruptedException e) {
                    if (e instanceof InterruptedException) Thread.currentThread().interrupt();
                    add(findings, WARN, "merge-queue", item.id(),
                            "Could not verify the queue head against its reviewed branch",
                            "Check the reviewed branch and retry patrol");
                    continue;
                }
            }
            add(findings, WARN, "merge-queue", item.id(),
                    item == head && item.enqueuedAtEpochSec() <= cutoff.getEpochSecond()
                            ? "Stale queue head waiting to run" : "Ready and waiting to run",
                    "Check whether the merge queue is being serviced");
        }
    }

    private boolean reviewedHeadMatches(Path repo, MergeQueueItem item) throws IOException, InterruptedException {
        String ref = "refs/heads/" + item.branch();
        return git(repo, "for-each-ref", "--format=%(objectname) %(refname)", ref).lines()
                .anyMatch(line -> line.equals(item.reviewedHeadSha() + " " + ref));
    }

    private void inspectGithub(Path repo, List<PatrolFinding> findings) throws InterruptedException {
        try {
            JsonNode prs = JSON.readTree(command.run(repo, GH_TIMEOUT, List.of("gh", "pr", "list", "--state", "open",
                    "--limit", String.valueOf(MAX_GITHUB_PRS + 1),
                    "--json", "number,title,headRefName,mergeable,isDraft,statusCheckRollup")));
            if (prs == null || !prs.isArray()) throw new IOException("Unexpected GitHub response");
            if (prs.size() > MAX_GITHUB_PRS) {
                add(findings, WARN, "github", "Open PR coverage",
                        "GitHub PR inspection was truncated at " + MAX_GITHUB_PRS
                                + " open PRs. Additional open PRs were not checked.",
                        "Use gh pr list --state open with a larger --limit to inspect remaining PRs");
            }
            for (int i = 0; i < Math.min(prs.size(), MAX_GITHUB_PRS); i++) {
                JsonNode pr = prs.get(i);
                String subject = "#" + pr.path("number").asText() + " " + pr.path("title").asText();
                if (pr.path("mergeable").asText().equals("CONFLICTING")) {
                    add(findings, pr.path("isDraft").asBoolean() ? WARN : CRITICAL, "github", subject,
                            "Merge conflicts", "Review conflicts with the PR author");
                }
                for (JsonNode check : pr.path("statusCheckRollup")) {
                    if (FAILED_CHECKS.contains(check.path("conclusion").asText())
                            || FAILED_CHECKS.contains(check.path("state").asText())) {
                        add(findings, WARN, "github", subject, "Failing checks", "Inspect GitHub check results");
                        break;
                    }
                }
            }
        } catch (IOException e) {
            // Raw gh stderr can contain URLs, user configuration or credentials; do not surface it.
            add(findings, WARN, "github", "gh", "Open PR check unavailable",
                    "Check gh installation, repository remote and authentication");
        }
    }

    private static boolean hasReport(Path path) throws IOException {
        return Files.isRegularFile(path, NOFOLLOW_LINKS) && Files.size(path) > 0;
    }

    private static boolean stale(Path path, Instant cutoff) throws IOException {
        return !Files.getLastModifiedTime(path, NOFOLLOW_LINKS).toInstant().isAfter(cutoff);
    }

    private static void scan(Path root, List<PatrolFinding> findings, String category, InspectPath inspect) {
        try (var entries = Files.newDirectoryStream(root)) {
            for (Path path : entries) {
                try {
                    inspect.accept(path);
                } catch (NoSuchFileException ignored) {
                    // A concurrent worker already removed the artifact.
                } catch (IOException e) {
                    add(findings, WARN, category, path.toString(), "Could not inspect artifact", "Check artifact access");
                }
            }
        } catch (NoSuchFileException ignored) {
            // No artifacts.
        } catch (IOException | java.nio.file.DirectoryIteratorException e) {
            add(findings, WARN, category, root.toString(), "Could not inspect directory", "Check artifact access");
        }
    }

    private static long count(List<PatrolFinding> findings, Severity severity) {
        return findings.stream().filter(f -> f.severity() == severity).count();
    }

    private static void add(List<PatrolFinding> findings, Severity severity, String category, String subject,
                            String message, String suggestedAction) {
        findings.add(new PatrolFinding(severity, category, subject, message, suggestedAction));
    }

    private String git(Path cwd, String... args) throws IOException, InterruptedException {
        List<String> argv = new ArrayList<>(List.of("git", "--no-optional-locks"));
        argv.addAll(List.of(args));
        return command.run(cwd, GIT_TIMEOUT, argv);
    }

    private Path gitPath(Path cwd, String type) throws IOException, InterruptedException {
        String result = git(cwd, "rev-parse", "--path-format=absolute", type);
        return Path.of(result.replaceFirst("\n$", "")).normalize();
    }

    /** Package-private so tests can exercise the bounded reader and its post-exit grace window. */
    static String runReadCommand(Path cwd, Duration timeout, List<String> argv)
            throws IOException, InterruptedException {
        ProcessBuilder builder = ChildEnvironment.scrub(new ProcessBuilder(argv)).directory(cwd.toFile())
                .redirectError(ProcessBuilder.Redirect.DISCARD);
        // Ignore hook-local repo overrides and tracing that could write to an inherited file destination.
        builder.environment().keySet().removeIf(k -> GIT_REPO_ENV.contains(k) || k.startsWith("GIT_TRACE"));
        builder.environment().put("GIT_TERMINAL_PROMPT", "0");
        builder.environment().put("GH_PROMPT_DISABLED", "1");
        Process process = builder.start();
        var output = new FutureTask<>(() -> {
            try (var stream = process.getInputStream()) {
                return stream.readNBytes(OUTPUT_LIMIT + 1);
            }
        });
        Thread.ofVirtual().start(output);
        long deadline = System.nanoTime() + timeout.toNanos();
        try {
            process.getOutputStream().close();
            if (!process.waitFor(timeout.toNanos(), TimeUnit.NANOSECONDS) || process.exitValue() != 0) {
                throw new IOException("Read-only command failed or timed out");
            }
            // The process already exited successfully, so the remaining budget may be zero. Give
            // the reader a grace floor: draining a buffered pipe must never turn a completed
            // command into a spurious timeout that downgrades a CRITICAL queue-head finding.
            long readerWait = Math.max(deadline - System.nanoTime(), TimeUnit.MILLISECONDS.toNanos(500));
            byte[] bytes = output.get(readerWait, TimeUnit.NANOSECONDS);
            if (bytes.length > OUTPUT_LIMIT) throw new IOException("Read-only command output too large");
            return new String(bytes, StandardCharsets.UTF_8);
        } catch (ExecutionException | TimeoutException e) {
            throw new IOException("Could not read command output", e);
        } finally {
            process.descendants().forEach(ProcessHandle::destroyForcibly);
            if (process.isAlive()) process.destroyForcibly();
            output.cancel(true);
        }
    }

    @FunctionalInterface
    interface ReadCommand {
        String run(Path cwd, Duration timeout, List<String> argv) throws IOException, InterruptedException;
    }

    @FunctionalInterface
    private interface InspectPath {
        void accept(Path path) throws IOException;
    }
}

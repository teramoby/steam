package io.speedle.steam.pr;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.speedle.steam.model.CoordinatorDecision.PrReviewFinding;
import io.speedle.steam.model.FindingDisposition;
import io.speedle.steam.model.FindingPriority;
import io.speedle.steam.model.PrFeedbackItem;
import io.speedle.steam.model.PrFeedbackItem.SourceType;
import io.speedle.steam.model.PullRequestFeedback;
import io.speedle.steam.model.PullRequestInfo;

import io.speedle.steam.util.ChildEnvironment;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.regex.Pattern;

public final class GhCliPrClient implements GitHubPrClient {
    @FunctionalInterface
    public interface CommandExecutor {
        CommandResult execute(Path repoRoot, List<String> command) throws IOException, InterruptedException;
    }

    public record CommandResult(int exitCode, String stdout, String stderr) {
        public CommandResult {
            stdout = stdout == null ? "" : stdout;
            stderr = stderr == null ? "" : stderr;
        }

        private String message() {
            return (stdout.strip() + "\n" + stderr.strip()).strip();
        }
    }

    private static final ObjectMapper JSON = new ObjectMapper()
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private static final String PR_FIELDS = "number,url,headRefName,baseRefName,headRefOid,state,statusCheckRollup";
    private static final String REPO = "repos/{owner}/{repo}/";
    private static final String CROSS_REVIEWER = "<!-- steam-cross-reviewer -->";
    private static final String COORDINATOR = "<!-- steam-coordinator -->";
    private static final String REVIEW_SUMMARY = "<!-- steam-review-summary -->";
    private static final Pattern PR_URL = Pattern.compile("https?://[^\\s]+/pull/\\d+/?");
    private static final Pattern FINDING_MARKER = Pattern.compile("<!--\\s*steam-finding:\\s*(.*?)\\s*-->", Pattern.DOTALL);
    private static final Pattern HEAD_MISMATCH = Pattern.compile(
            "head branch (?:was modified|has changed)|head (?:sha|commit|oid) (?:is )?(?:mismatch|does not match|did not match)"
                    + "|(?:expected )?head(?:sha|oid).*does not match", Pattern.CASE_INSENSITIVE);
    private static final Pattern SELF_REVIEW_ERROR = Pattern.compile(
            "(?:cannot|can not|can't)\\s+(?:approve|request changes on)\\s+your own pull request",
            Pattern.CASE_INSENSITIVE);
    private static final String COMMENT_FIELDS = "id body createdAt state line originalLine commit { oid } author { login __typename }";
    // gh paginates the first pageInfo it sees. Alias the nested one and page those replies separately.
    private static final String THREADS_QUERY = """
            query($owner: String!, $name: String!, $number: Int!, $endCursor: String) {
              repository(owner: $owner, name: $name) {
                pullRequest(number: $number) {
                  reviewThreads(first: 50, after: $endCursor) {
                    pageInfo { hasNextPage endCursor }
                    nodes {
                      id isResolved path line originalLine
                      comments(first: 50) {
                        commentPage: pageInfo { hasNextPage endCursor }
                        nodes { %s }
                      }
                    }
                  }
                }
              }
            }
            """.formatted(COMMENT_FIELDS);
    private static final String REPLIES_QUERY = """
            query($thread: ID!, $endCursor: String) {
              node(id: $thread) {
                ... on PullRequestReviewThread {
                  comments(first: 100, after: $endCursor) {
                    pageInfo { hasNextPage endCursor }
                    nodes { %s }
                  }
                }
              }
            }
            """.formatted(COMMENT_FIELDS);
    private static final String REPLY_MUTATION = """
            mutation($thread: ID!, $body: String!) {
              addPullRequestReviewThreadReply(input: {pullRequestReviewThreadId: $thread, body: $body}) {
                comment { id }
              }
            }
            """;

    private final CommandExecutor executor;

    public GhCliPrClient() {
        this(GhCliPrClient::runProcess);
    }

    public GhCliPrClient(CommandExecutor executor) {
        this.executor = Objects.requireNonNull(executor);
    }

    @Override
    public PrAvailability checkAvailability(Path repoRoot) {
        try {
            CommandResult version = executor.execute(repoRoot, List.of("gh", "--version"));
            if (version.exitCode() != 0) {
                return new PrAvailability(false, false, "Install the GitHub CLI (gh) and put it on PATH.");
            }
        } catch (IOException e) {
            return new PrAvailability(false, false, "Could not start gh. Install the GitHub CLI and put it on PATH.");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while checking the GitHub CLI version", e);
        }
        CommandResult auth = execute(repoRoot, List.of("gh", "auth", "status"));
        return auth.exitCode() == 0
                ? new PrAvailability(true, true, "GitHub CLI is authenticated.")
                : new PrAvailability(true, false, "GitHub CLI authentication failed. Run gh auth login. " + auth.message());
    }

    @Override
    public java.util.Optional<PullRequestInfo> findOpenPullRequest(Path repoRoot, String headBranch, String baseBranch) {
        requireNonBlank(headBranch, "headBranch");
        requireNonBlank(baseBranch, "baseBranch");
        CommandResult result = execute(repoRoot, List.of(
                "gh", "pr", "list", "--state", "open", "--head", headBranch, "--base", baseBranch,
                "--json", PR_FIELDS, "--limit", "1"));
        if (result.exitCode() != 0) {
            return java.util.Optional.empty();
        }
        JsonNode array = parseJson(result.stdout().isBlank() ? "[]" : result.stdout());
        if (!array.isArray() || array.isEmpty()) {
            return java.util.Optional.empty();
        }
        return java.util.Optional.of(toPullRequestInfo(array.get(0)));
    }

    @Override
    public PullRequestInfo createPullRequest(Path repoRoot, CreatePrRequest request) {
        String output = run(repoRoot, "create pull request", "gh", "pr", "create",
                "--head", request.headBranch(), "--base", request.baseBranch(),
                "--title", request.title(), "--body", request.body());
        String url = output.lines().map(String::strip).filter(line -> PR_URL.matcher(line).matches())
                .findFirst().orElseThrow(() -> new IllegalStateException("gh pr create did not return a pull request URL"));
        return viewPullRequest(repoRoot, url);
    }

    @Override
    public void commentOnIssue(Path repoRoot, Integer issueNumber, String body) {
        if (issueNumber == null || issueNumber <= 0 || isBlank(body)) {
            return;
        }
        run(repoRoot, "comment on issue", "gh", "issue", "comment", Integer.toString(issueNumber), "--body", body);
    }

    @Override
    public String getPullRequestDiff(Path repoRoot, int prNumber, int maxChars) {
        if (maxChars < 0) {
            throw new IllegalArgumentException("maxChars must be nonnegative");
        }
        String diff = run(repoRoot, "read pull request diff", "gh", "pr", "diff", Integer.toString(prNumber));
        if (diff.length() <= maxChars) {
            return diff;
        }
        int end = maxChars;
        if (end > 0 && Character.isSurrogatePair(diff.charAt(end - 1), diff.charAt(end))) {
            end--;
        }
        return diff.substring(0, end);
    }

    @Override
    public PullRequestFeedback getPullRequestFeedback(Path repoRoot, int prNumber) {
        PullRequestInfo pr = viewPullRequest(repoRoot, Integer.toString(prNumber));
        List<PrFeedbackItem> comments = new ArrayList<>();
        for (JsonNode review : restPages(repoRoot, "read pull request reviews", REPO + "pulls/" + prNumber + "/reviews")) {
            if (!"PENDING".equals(field(review, "state"))) {
                comments.add(restComment(review, SourceType.REVIEW_SUMMARY, "submitted_at"));
            }
        }
        for (JsonNode comment : restPages(repoRoot, "read pull request comments", REPO + "issues/" + prNumber + "/comments")) {
            comments.add(restComment(comment, SourceType.ISSUE_COMMENT, "created_at"));
        }
        addInlineComments(repoRoot, prNumber, comments);
        comments.sort(Comparator.comparing(PrFeedbackItem::createdAt, Comparator.nullsFirst(Comparator.naturalOrder()))
                .thenComparing(PrFeedbackItem::id));

        List<PrFeedbackItem> findings = new ArrayList<>();
        Map<String, FindingDisposition> dispositions = new HashMap<>();
        for (PrFeedbackItem comment : comments) {
            List<FindingDisposition> markers = FindingDisposition.parseMarkers(comment.body());
            for (FindingDisposition marker : markers) {
                String recordedBy = isBlank(marker.recordedBy()) ? comment.author() : marker.recordedBy();
                dispositions.put(marker.findingId(), new FindingDisposition(marker.findingId(), marker.status(),
                        marker.priority(), marker.reason(), marker.commitSha(), recordedBy, comment.id()));
            }
            List<PrFeedbackItem> structured = structuredFindings(comment);
            if (!structured.isEmpty()) {
                findings.addAll(structured);
            } else if (markers.isEmpty() && !comment.body().isBlank() && !isSteamReviewSummary(comment)) {
                findings.add(comment);
            }
        }
        // Include original comment bodies and disposition replies. The gate's own
        // final approval adds no findings, and may arrive as COMMENT for the PR owner.
        String fingerprint = PullRequestFeedback.computeFingerprint(pr, comments.stream()
                .filter(comment -> !isFinalApproval(comment)).toList(), dispositions);
        return new PullRequestFeedback(pr, findings, dispositions, fingerprint);
    }

    @Override
    public void submitReview(Path repoRoot, int prNumber, String commitSha, ReviewEvent event, String body,
                             List<PrReviewFinding> findings) {
        requireNonBlank(commitSha, "commitSha");
        String summary = body == null ? "" : body;
        String source = summary.contains(COORDINATOR) ? COORDINATOR : CROSS_REVIEWER;
        StringBuilder review = new StringBuilder(source).append('\n').append(REVIEW_SUMMARY)
                .append("\n\n").append(summary);
        for (PrReviewFinding finding : findings == null ? List.<PrReviewFinding>of() : findings) {
            requireNonBlank(finding.id(), "finding ID");
            review.append("\n\n- ");
            if (finding.priority() != null) {
                review.append('[').append(finding.priority()).append("] ");
            }
            if (!isBlank(finding.path())) {
                review.append('`').append(visibleText(finding.path()));
                if (finding.line() != null) {
                    review.append(':').append(finding.line());
                }
                review.append("` ");
            }
            review.append(visibleText(finding.message())).append("\n\n").append(formatFindingMarker(finding));
        }
        String endpoint = REPO + "pulls/" + prNumber + "/reviews";
        CommandResult result = execute(repoRoot, List.of("gh", "api", endpoint, "--method", "POST",
                "-f", "event=" + event.name(), "-f", "commit_id=" + commitSha, "-f", "body=" + review));
        if (result.exitCode() == 0) {
            return;
        }
        if (event != ReviewEvent.COMMENT && result.message().contains("422")
                && SELF_REVIEW_ERROR.matcher(result.message()).find()) {
            run(repoRoot, "submit pull request review", "gh", "api", endpoint, "--method", "POST",
                    "-f", "event=COMMENT", "-f", "commit_id=" + commitSha, "-f", "body=" + review);
            return;
        }
        throw commandFailure("submit pull request review", result);
    }

    @Override
    public void recordDisposition(Path repoRoot, int prNumber, String threadId, FindingDisposition disposition) {
        requireNonBlank(disposition.findingId(), "finding ID");
        Objects.requireNonNull(disposition.status(), "disposition status");
        String sha = isBlank(disposition.commitSha()) ? "" : " at `" + visibleText(disposition.commitSha()) + "`";
        String body = "Steam disposition for `" + visibleText(disposition.findingId()) + "`: **"
                + disposition.status() + "**" + sha + ".\n\n" + visibleText(disposition.reason())
                + "\n\n" + FindingDisposition.formatMarker(disposition);
        if (isBlank(threadId)) {
            run(repoRoot, "record disposition", "gh", "pr", "comment", Integer.toString(prNumber), "--body", body);
        } else {
            String output = run(repoRoot, "reply to review thread", "gh", "api", "graphql",
                    "-f", "query=" + REPLY_MUTATION, "-f", "thread=" + threadId, "-f", "body=" + body);
            JsonNode data = graphqlData(parseJson(output));
            requiredText(data.at("/addPullRequestReviewThreadReply/comment"), "id");
        }
    }

    @Override
    public PrMergeResult mergePullRequest(Path repoRoot, int prNumber, String expectedHeadSha) {
        requireNonBlank(expectedHeadSha, "expectedHeadSha");
        String number = Integer.toString(prNumber);
        CommandResult result = execute(repoRoot,
                List.of("gh", "pr", "merge", number, "--merge", "--match-head-commit", expectedHeadSha));
        if (result.exitCode() != 0) {
            String message = result.message();
            return new PrMergeResult(false, HEAD_MISMATCH.matcher(message).find(), null,
                    message.isBlank() ? "gh pr merge exited with status " + result.exitCode() : message);
        }
        // gh can return success after putting the PR in a merge queue.
        JsonNode metadata = parseJson(run(repoRoot, "verify pull request merge", "gh", "pr", "view", number,
                "--json", "state,headRefOid,mergeCommit"));
        boolean headMismatch = !expectedHeadSha.equalsIgnoreCase(requiredText(metadata, "headRefOid"));
        boolean merged = !headMismatch && "MERGED".equals(requiredText(metadata, "state"));
        String message = headMismatch ? "The PR head changed from " + expectedHeadSha + " to " + field(metadata, "headRefOid")
                : result.message();
        if (message.isBlank()) {
            message = merged ? "Pull request merged." : "Pull request merge is pending.";
        }
        return new PrMergeResult(merged, headMismatch, merged ? field(metadata.path("mergeCommit"), "oid") : null, message);
    }

    private PullRequestInfo viewPullRequest(Path repoRoot, String ref) {
        JsonNode metadata = parseJson(run(repoRoot, "read pull request metadata", "gh", "pr", "view", ref, "--json", PR_FIELDS));
        return toPullRequestInfo(metadata);
    }

    private static PullRequestInfo toPullRequestInfo(JsonNode metadata) {
        int number = metadata.path("number").asInt();
        if (number <= 0) {
            throw new IllegalStateException("GitHub response is missing the pull request number");
        }
        int passed = 0;
        int failed = 0;
        int pending = 0;
        for (JsonNode check : metadata.path("statusCheckRollup")) {
            String outcome = check.path("conclusion").asText("");
            if (outcome.isBlank()) {
                outcome = check.path("state").asText("");
            }
            switch (outcome) {
                case "SUCCESS", "NEUTRAL", "SKIPPED" -> passed++;
                case "", "PENDING", "EXPECTED" -> pending++;
                default -> failed++;
            }
        }
        boolean hasChecks = passed + failed + pending > 0;
        return new PullRequestInfo(number, requiredText(metadata, "url"), field(metadata, "headRefName"),
                field(metadata, "baseRefName"), requiredText(metadata, "headRefOid"), requiredText(metadata, "state"),
                hasChecks ? failed == 0 && pending == 0 : null,
                hasChecks ? "%d passed, %d failed, %d pending".formatted(passed, failed, pending) : "No checks reported");
    }

    private List<JsonNode> restPages(Path repoRoot, String operation, String endpoint) {
        List<JsonNode> entries = new ArrayList<>();
        String output = run(repoRoot, operation, "gh", "api", "--paginate", "--slurp", endpoint);
        for (JsonNode page : requireArray(parseJson(output))) {
            requireArray(page).forEach(entries::add);
        }
        return entries;
    }

    private void addInlineComments(Path repoRoot, int number, List<PrFeedbackItem> comments) {
        String output = run(repoRoot, "read inline review threads", "gh", "api", "graphql", "--paginate", "--slurp",
                "-f", "query=" + THREADS_QUERY, "-F", "owner={owner}", "-F", "name={repo}", "-F", "number=" + number);
        for (JsonNode page : requireArray(parseJson(output))) {
            JsonNode threads = graphqlData(page).at("/repository/pullRequest/reviewThreads/nodes");
            for (JsonNode thread : requireArray(threads)) {
                JsonNode connection = thread.path("comments");
                addThreadComments(thread, connection, comments);
                JsonNode commentPage = connection.path("commentPage");
                if (commentPage.path("hasNextPage").asBoolean()) {
                    String replies = run(repoRoot, "read inline review replies", "gh", "api", "graphql", "--paginate", "--slurp",
                            "-f", "query=" + REPLIES_QUERY, "-f", "thread=" + requiredText(thread, "id"),
                            "-f", "endCursor=" + requiredText(commentPage, "endCursor"));
                    for (JsonNode replyPage : requireArray(parseJson(replies))) {
                        addThreadComments(thread, graphqlData(replyPage).at("/node/comments"), comments);
                    }
                }
            }
        }
    }

    private static void addThreadComments(JsonNode thread, JsonNode connection, List<PrFeedbackItem> comments) {
        String threadId = requiredText(thread, "id");
        for (JsonNode comment : requireArray(connection.path("nodes"))) {
            if ("PENDING".equals(field(comment, "state"))) {
                continue;
            }
            JsonNode actor = comment.path("author");
            String author = field(actor, "login");
            String body = comment.path("body").asText("");
            Integer line = lineNumber(comment);
            comments.add(new PrFeedbackItem(requiredText(comment, "id"),
                    classify(SourceType.INLINE_THREAD, author, field(actor, "__typename"), body), author, body,
                    field(thread, "path"), line == null ? lineNumber(thread) : line, threadId,
                    thread.path("isResolved").asBoolean(), FindingPriority.parseFromText(body).orElse(null),
                    field(comment.path("commit"), "oid"), field(comment, "createdAt")));
        }
    }

    private static PrFeedbackItem restComment(JsonNode node, SourceType type, String timeField) {
        JsonNode actor = node.path("user");
        String author = field(actor, "login");
        String body = node.path("body").asText("");
        return new PrFeedbackItem(requiredText(node, "node_id"), classify(type, author, field(actor, "type"), body),
                author, body, null, null, null, false, FindingPriority.parseFromText(body).orElse(null),
                field(node, "commit_id"), field(node, timeField));
    }

    private static SourceType classify(SourceType type, String author, String actorType, String body) {
        if (body.contains(COORDINATOR)) {
            return SourceType.COORDINATOR;
        }
        if (body.contains(CROSS_REVIEWER)) {
            return SourceType.CROSS_REVIEWER;
        }
        String login = author == null ? "" : author.toLowerCase(Locale.ROOT);
        if (login.replace("[bot]", "").matches("codex|chatgpt-codex-connector")) {
            return SourceType.CODEX;
        }
        if ("Bot".equals(actorType) || login.endsWith("[bot]") || login.equals("copilot")
                || login.equals("github") || login.equals("github-reviewer")) {
            return SourceType.GITHUB_REVIEWER;
        }
        return type;
    }

    private static List<PrFeedbackItem> structuredFindings(PrFeedbackItem comment) {
        List<PrFeedbackItem> findings = new ArrayList<>();
        var matcher = FINDING_MARKER.matcher(comment.body());
        while (matcher.find()) {
            try {
                PrReviewFinding finding = JSON.readValue(matcher.group(1), PrReviewFinding.class);
                if (finding != null && !isBlank(finding.id()) && !isBlank(finding.message())) {
                    SourceType type = comment.sourceType() == SourceType.COORDINATOR
                            ? SourceType.COORDINATOR : SourceType.CROSS_REVIEWER;
                    FindingPriority priority = finding.priority() == null
                            ? FindingPriority.parseFromText(finding.message()).orElse(null) : finding.priority();
                    findings.add(new PrFeedbackItem(finding.id(), type, comment.author(), finding.message(),
                            finding.path() == null ? comment.path() : finding.path(),
                            finding.line() == null ? comment.line() : finding.line(),
                            comment.threadId(), comment.threadResolved(), priority, comment.commitSha(), comment.createdAt()));
                }
            } catch (JsonProcessingException ignored) {
                // A malformed marker alone leaves the original comment available for triage.
            }
        }
        return findings;
    }

    private static String formatFindingMarker(PrReviewFinding finding) {
        try {
            String json = JSON.writeValueAsString(finding).replace("<", "\\u003c").replace(">", "\\u003e");
            return "<!-- steam-finding: " + json + " -->";
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("Could not encode the Steam review finding", e);
        }
    }

    private static String visibleText(String text) {
        return text == null ? "" : text.replace("<!--", "&lt;!--");
    }

    private static boolean isFinalApproval(PrFeedbackItem comment) {
        return isSteamReviewSummary(comment) && comment.sourceType() == SourceType.COORDINATOR
                && comment.body().startsWith(COORDINATOR + "\n" + REVIEW_SUMMARY + "\n\n"
                        + COORDINATOR + "\n" + FINAL_APPROVAL_MARKER + "\n")
                && !FINDING_MARKER.matcher(comment.body()).find()
                && FindingDisposition.parseMarkers(comment.body()).isEmpty();
    }

    private static boolean isSteamReviewSummary(PrFeedbackItem comment) {
        return comment.threadId() == null && !isBlank(comment.commitSha())
                && (comment.body().startsWith(COORDINATOR + "\n" + REVIEW_SUMMARY + "\n")
                || comment.body().startsWith(CROSS_REVIEWER + "\n" + REVIEW_SUMMARY + "\n"));
    }

    private static Integer lineNumber(JsonNode node) {
        JsonNode line = node.path("line");
        if (!line.isIntegralNumber()) {
            line = node.path("originalLine");
        }
        return line.isIntegralNumber() ? line.intValue() : null;
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    private static void requireNonBlank(String value, String name) {
        if (isBlank(value)) {
            throw new IllegalArgumentException(name + " is required");
        }
    }

    private static String field(JsonNode object, String name) {
        return object.path(name).asText(null);
    }

    private static String requiredText(JsonNode object, String name) {
        String value = field(object, name);
        if (isBlank(value)) {
            throw new IllegalStateException("GitHub response is missing " + name);
        }
        return value;
    }

    private static JsonNode requireArray(JsonNode node) {
        if (!node.isArray()) {
            throw new IllegalStateException("Expected an array in GitHub feedback response");
        }
        return node;
    }

    private static JsonNode graphqlData(JsonNode response) {
        JsonNode errors = response.path("errors");
        if (!errors.isEmpty()) {
            throw new IllegalStateException("GitHub GraphQL request failed: " + errors);
        }
        return response.path("data");
    }

    private static JsonNode parseJson(String output) {
        try {
            return JSON.readTree(output);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Could not parse GitHub CLI JSON output", e);
        }
    }

    private String run(Path repoRoot, String operation, String... command) {
        CommandResult result = execute(repoRoot, List.of(command));
        if (result.exitCode() != 0) {
            throw commandFailure(operation, result);
        }
        return result.stdout();
    }

    private static IllegalStateException commandFailure(String operation, CommandResult result) {
        return new IllegalStateException("Could not " + operation + " (gh exit " + result.exitCode() + "): " + result.message());
    }

    private CommandResult execute(Path repoRoot, List<String> command) {
        try {
            return executor.execute(repoRoot, command);
        } catch (IOException e) {
            throw new IllegalStateException("Could not execute the GitHub CLI (gh)", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while running the GitHub CLI", e);
        }
    }

    private static CommandResult runProcess(Path repoRoot, List<String> command) throws IOException, InterruptedException {
        ProcessBuilder builder = new ProcessBuilder(command).directory(repoRoot.toFile());
        ChildEnvironment.scrub(builder);
        builder.environment().put("GH_PROMPT_DISABLED", "1");
        builder.environment().put("GIT_TERMINAL_PROMPT", "0");
        Process process = builder.start();
        try (var drains = Executors.newVirtualThreadPerTaskExecutor()) {
            try {
                var stdout = drains.submit(() -> process.getInputStream().readAllBytes());
                var stderr = drains.submit(() -> process.getErrorStream().readAllBytes());
                process.getOutputStream().close();
                int exitCode = process.waitFor();
                return new CommandResult(exitCode, new String(stdout.get(), StandardCharsets.UTF_8),
                        new String(stderr.get(), StandardCharsets.UTF_8));
            } catch (ExecutionException e) {
                throw new IOException("Could not read GitHub CLI output", e.getCause());
            } finally {
                if (process.isAlive()) {
                    process.destroyForcibly();
                }
            }
        }
    }
}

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
import io.speedle.steam.model.ReviewCompletion;
import io.speedle.steam.model.ReviewCompletion.Source;

import io.speedle.steam.util.ChildEnvironment;
import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Set;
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
    // Identity and markers published by .github/codex/reviewbot_github.js (publishReview).
    private static final String REVIEWBOT_LOGIN = "github-actions[bot]";
    private static final Pattern REVIEWBOT_MARKER = Pattern.compile("^<!-- steam-reviewbot:([0-9a-fA-F]{40}) -->\\n");
    private static final String REVIEWBOT_CLEAN = "<!-- reviewbot-verdict:no-actionable-findings -->";
    private static final String REVIEWBOT_ACTIONABLE = "<!-- reviewbot-verdict:actionable-findings -->";
    private static final Pattern REVIEWBOT_FINDING_HEADING = Pattern.compile("(?m)^#{2,6}\\s*\\[P[0-3]\\]");
    // The official Codex GitHub connector summary comment.
    private static final String CODEX_LOGIN = "chatgpt-codex-connector[bot]";
    private static final Pattern CODEX_STATE = Pattern.compile("<!--\\s*codex-review-state:v1\\s+(\\{.*?\\})\\s*-->", Pattern.DOTALL);
    private static final Pattern FULL_SHA = Pattern.compile("[0-9a-fA-F]{40}");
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
        return java.util.Optional.of(toPullRequestInfo(array.get(0),
                requiredChecks(repoRoot, field(array.get(0), "baseRefName"))));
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
        if (diff.length() > maxChars) {
            // A clipped diff must never be reviewed as if it were complete.
            throw new IllegalStateException("Pull request diff has " + diff.length() + " characters, which exceeds the "
                    + maxChars + " character limit. Refusing to return a truncated diff.");
        }
        return diff;
    }

    @Override
    public PullRequestFeedback getPullRequestFeedback(Path repoRoot, int prNumber) {
        PullRequestInfo pr = viewPullRequest(repoRoot, Integer.toString(prNumber));
        String viewer = authenticatedLogin(repoRoot);
        List<PrFeedbackItem> comments = new ArrayList<>();
        Set<String> receiptIds = new HashSet<>();
        List<ReviewCompletion> completions = new ArrayList<>();
        List<CodexReceipt> codexReceipts = new ArrayList<>();
        for (JsonNode review : restPages(repoRoot, "read pull request reviews", REPO + "pulls/" + prNumber + "/reviews")) {
            if ("PENDING".equals(field(review, "state"))) {
                continue;
            }
            PrFeedbackItem item = restComment(review, SourceType.REVIEW_SUMMARY, "submitted_at");
            comments.add(item);
            ReviewBotReceipt receipt = reviewBotReceipt(review);
            if (receipt != null) {
                if (receipt.clean()) {
                    receiptIds.add(item.id());
                }
                if (receipt.commit().equalsIgnoreCase(pr.headSha())) {
                    completions.add(new ReviewCompletion(Source.REVIEWBOT, receipt.commit(), REVIEWBOT_LOGIN,
                            item.id(), item.createdAt()));
                }
            }
        }
        for (JsonNode comment : restPages(repoRoot, "read pull request comments", REPO + "issues/" + prNumber + "/comments")) {
            PrFeedbackItem item = restComment(comment, SourceType.ISSUE_COMMENT, "created_at");
            comments.add(item);
            CodexReceipt receipt = codexReceipt(comment, item);
            if (receipt != null) {
                codexReceipts.add(receipt);
                if (!receipt.unresolved() && FindingPriority.parseFromText(item.body()).isEmpty()) {
                    receiptIds.add(item.id());
                }
            }
        }
        // Only the newest official Codex state counts, so a later running or failing state revokes earlier completion.
        codexReceipts.stream().max(Comparator.comparing((CodexReceipt r) -> r.item().createdAt(),
                        Comparator.nullsFirst(Comparator.naturalOrder())).thenComparing(r -> r.item().id()))
                .filter(r -> r.completedFor(pr.headSha()))
                .ifPresent(r -> completions.add(new ReviewCompletion(Source.CODEX, r.item().commitSha(), CODEX_LOGIN,
                        r.item().id(), r.item().createdAt())));
        addInlineComments(repoRoot, prNumber, comments);
        comments.sort(Comparator.comparing(PrFeedbackItem::createdAt, Comparator.nullsFirst(Comparator.naturalOrder()))
                .thenComparing(PrFeedbackItem::id));

        List<PrFeedbackItem> findings = new ArrayList<>();
        Map<String, FindingDisposition> dispositions = new HashMap<>();
        for (PrFeedbackItem comment : comments) {
            // Steam records dispositions through the authenticated account. A marker posted by anyone else is
            // ordinary feedback, so it can neither resolve a finding nor hide itself.
            boolean trusted = isAuthenticatedAuthor(comment, viewer);
            List<FindingDisposition> markers = trusted ? FindingDisposition.parseMarkers(comment.body()) : List.of();
            for (FindingDisposition marker : markers) {
                dispositions.put(marker.findingId(), new FindingDisposition(marker.findingId(), marker.status(),
                        marker.priority(), marker.reason(), marker.commitSha(), comment.author(), comment.id()));
            }
            List<PrFeedbackItem> structured = structuredFindings(comment);
            if (!structured.isEmpty()) {
                findings.addAll(structured);
            } else if (markers.isEmpty() && !comment.body().isBlank() && !receiptIds.contains(comment.id())
                    && !isSteamReviewSummary(comment, viewer)) {
                findings.add(comment);
            }
        }
        // Include original comment bodies and disposition replies. The gate's own
        // final approval adds no findings, and may arrive as COMMENT for the PR owner.
        List<ReviewCompletion> verified = List.copyOf(completions);
        String fingerprint = PullRequestFeedback.computeFingerprint(pr, comments.stream()
                .filter(comment -> !isFinalApproval(comment, viewer)).toList(), dispositions, verified);
        return new PullRequestFeedback(pr, findings, dispositions, fingerprint, verified);
    }

    private String authenticatedLogin(Path repoRoot) {
        CommandResult result = execute(repoRoot, List.of("gh", "api", "user"));
        if (result.exitCode() != 0) {
            return null;
        }
        try {
            String login = field(parseJson(result.stdout()), "login");
            return isBlank(login) ? null : login;
        } catch (IllegalStateException e) {
            return null;
        }
    }

    private static boolean isAuthenticatedAuthor(PrFeedbackItem comment, String viewer) {
        return !isBlank(viewer) && viewer.equalsIgnoreCase(comment.author());
    }

    private record ReviewBotReceipt(String commit, boolean clean) {}

    /** Recognizes a ReviewBot formal review exactly as the trusted publisher writes it, else null. */
    private static ReviewBotReceipt reviewBotReceipt(JsonNode review) {
        JsonNode actor = review.path("user");
        String body = review.path("body").asText("");
        var marker = REVIEWBOT_MARKER.matcher(body);
        if (!REVIEWBOT_LOGIN.equals(field(actor, "login")) || !"Bot".equals(field(actor, "type"))
                || !"COMMENTED".equals(field(review, "state")) || !marker.find()) {
            return null;
        }
        String commit = marker.group(1);
        if (!commit.equalsIgnoreCase(field(review, "commit_id"))
                || !body.contains("_Reviewed commit: `" + commit + "`_")) {
            return null;
        }
        int clean = occurrences(body, REVIEWBOT_CLEAN);
        int actionable = occurrences(body, REVIEWBOT_ACTIONABLE);
        if (clean + actionable != 1) {
            return null;
        }
        return new ReviewBotReceipt(commit, clean == 1 && !REVIEWBOT_FINDING_HEADING.matcher(body).find());
    }

    private static int occurrences(String text, String needle) {
        int count = 0;
        for (int at = text.indexOf(needle); at >= 0; at = text.indexOf(needle, at + needle.length())) {
            count++;
        }
        return count;
    }

    private record CodexReceipt(PrFeedbackItem item, JsonNode state) {
        boolean unresolved() {
            return state.path("code_review").path("has_unresolved_findings").asBoolean(false)
                    || state.path("security_review").path("has_unresolved_findings").asBoolean(false);
        }

        boolean completedFor(String head) {
            return !isBlank(head) && FULL_SHA.matcher(head).matches() && reviewDone(state.path("code_review"), head)
                    && (state.path("security_review").isMissingNode() || state.path("security_review").isNull()
                    || reviewDone(state.path("security_review"), head));
        }

        private static boolean reviewDone(JsonNode review, String head) {
            String sha = field(review, "commit_sha");
            return "completed".equals(field(review, "status")) && sha != null && FULL_SHA.matcher(sha).matches()
                    && sha.equalsIgnoreCase(head) && review.path("has_unresolved_findings").isBoolean()
                    && !review.path("has_unresolved_findings").asBoolean();
        }
    }

    /** Parses the connector's state record, accepted only from the official bot actor. */
    private static CodexReceipt codexReceipt(JsonNode comment, PrFeedbackItem item) {
        JsonNode actor = comment.path("user");
        if (!CODEX_LOGIN.equals(field(actor, "login")) || !"Bot".equals(field(actor, "type"))) {
            return null;
        }
        var matcher = CODEX_STATE.matcher(item.body());
        if (!matcher.find()) {
            return null;
        }
        String json = matcher.group(1);
        if (matcher.find()) {
            return null;
        }
        try {
            JsonNode state = JSON.readTree(json);
            if (!state.path("code_review").isObject()) {
                return null;
            }
            String sha = field(state.path("code_review"), "commit_sha");
            return new CodexReceipt(new PrFeedbackItem(item.id(), item.sourceType(), item.author(), item.body(), null, null,
                    null, false, item.priority(), sha, item.createdAt()), state);
        } catch (JsonProcessingException e) {
            return null;
        }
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
        return toPullRequestInfo(metadata, requiredChecks(repoRoot, field(metadata, "baseRefName")));
    }

    /**
     * Names of the status checks the base branch requires, from classic branch protection plus active rulesets.
     * Returns an empty set only when GitHub verifiably reports no requirement (including an unprotected branch),
     * and null when it could not be determined, so an API error is never read as "nothing required".
     */
    private Set<String> requiredChecks(Path repoRoot, String baseBranch) {
        if (isBlank(baseBranch)) {
            return null;
        }
        String branch = URLEncoder.encode(baseBranch, StandardCharsets.UTF_8).replace("+", "%20");
        Set<String> names = new HashSet<>();
        try {
            CommandResult branchResult = execute(repoRoot, List.of("gh", "api", REPO + "branches/" + branch));
            if (branchResult.exitCode() != 0) {
                return null;
            }
            JsonNode info = parseJson(branchResult.stdout());
            if (!info.path("protected").isBoolean()) {
                return null;
            }
            if (info.path("protected").asBoolean()) {
                JsonNode protection = info.path("protection");
                if (!protection.isObject()) {
                    return null;
                }
                JsonNode classic = protection.path("required_status_checks");
                classic.path("contexts").forEach(c -> names.add(c.asText("")));
                classic.path("checks").forEach(c -> names.add(c.path("context").asText("")));
            }
            CommandResult rulesResult = execute(repoRoot,
                    List.of("gh", "api", "--paginate", "--slurp", REPO + "rules/branches/" + branch));
            if (rulesResult.exitCode() != 0) {
                return null;
            }
            for (JsonNode page : requireArray(parseJson(rulesResult.stdout()))) {
                for (JsonNode rule : requireArray(page)) {
                    if ("required_status_checks".equals(field(rule, "type"))) {
                        rule.path("parameters").path("required_status_checks")
                                .forEach(c -> names.add(c.path("context").asText("")));
                    }
                }
            }
        } catch (IllegalStateException e) {
            return null;
        }
        names.removeIf(String::isBlank);
        return names;
    }

    private static String outcome(JsonNode check) {
        String outcome = check.path("conclusion").asText("");
        return outcome.isBlank() ? check.path("state").asText("") : outcome;
    }

    /** requiredChecks is null when the required set is unknown, which blocks the head. */
    private static PullRequestInfo toPullRequestInfo(JsonNode metadata, Set<String> requiredChecks) {
        int number = metadata.path("number").asInt();
        if (number <= 0) {
            throw new IllegalStateException("GitHub response is missing the pull request number");
        }
        int passed = 0;
        int failed = 0;
        int pending = 0;
        int skipped = 0;
        Set<String> reported = new HashSet<>();
        Set<String> succeeded = new HashSet<>();
        for (JsonNode check : metadata.path("statusCheckRollup")) {
            String name = check.path("name").asText(check.path("context").asText(""));
            reported.add(name);
            switch (outcome(check)) {
                case "SUCCESS" -> {
                    passed++;
                    succeeded.add(name);
                }
                // A skipped or neutral run is not evidence unless the check is verifiably not required.
                case "NEUTRAL", "SKIPPED" -> {
                    if (requiredChecks != null && !requiredChecks.contains(name)) {
                        skipped++;
                    } else {
                        failed++;
                    }
                }
                case "", "PENDING", "EXPECTED", "QUEUED", "IN_PROGRESS", "WAITING", "REQUESTED" -> pending++;
                default -> failed++;
            }
        }
        // Every required name must have reported success. A required check that has not reported yet is pending.
        List<String> missing = requiredChecks == null ? List.of() : requiredChecks.stream()
                .filter(name -> !reported.contains(name)).sorted().toList();
        pending += missing.size();
        boolean hasChecks = passed + failed + pending + skipped > 0;
        boolean ok = requiredChecks != null && failed == 0 && pending == 0 && passed > 0
                && succeeded.containsAll(requiredChecks);
        String summary = hasChecks ? "%d passed, %d failed, %d pending, %d skipped".formatted(passed, failed, pending, skipped)
                : "No checks reported";
        if (!missing.isEmpty()) {
            summary += " (required checks not reported: " + String.join(", ", missing) + ")";
        }
        if (requiredChecks == null) {
            summary += " (required checks could not be determined)";
        }
        return new PullRequestInfo(number, requiredText(metadata, "url"), field(metadata, "headRefName"),
                field(metadata, "baseRefName"), requiredText(metadata, "headRefOid"), requiredText(metadata, "state"),
                hasChecks || requiredChecks == null || !requiredChecks.isEmpty() ? ok : null, summary);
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
        // Authoritative actor type and exact login only. A human account named "codex" is not the connector.
        String login = author == null ? "" : author.toLowerCase(Locale.ROOT);
        if (!"Bot".equals(actorType)) {
            return type;
        }
        if (login.replace("[bot]", "").equals("chatgpt-codex-connector")) {
            return SourceType.CODEX;
        }
        return SourceType.GITHUB_REVIEWER;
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

    private static boolean isFinalApproval(PrFeedbackItem comment, String viewer) {
        return isSteamReviewSummary(comment, viewer) && comment.sourceType() == SourceType.COORDINATOR
                && comment.body().startsWith(COORDINATOR + "\n" + REVIEW_SUMMARY + "\n\n"
                        + COORDINATOR + "\n" + FINAL_APPROVAL_MARKER + "\n")
                && !FINDING_MARKER.matcher(comment.body()).find()
                && FindingDisposition.parseMarkers(comment.body()).isEmpty();
    }

    private static boolean isSteamReviewSummary(PrFeedbackItem comment, String viewer) {
        return isAuthenticatedAuthor(comment, viewer) && comment.threadId() == null && !isBlank(comment.commitSha())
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

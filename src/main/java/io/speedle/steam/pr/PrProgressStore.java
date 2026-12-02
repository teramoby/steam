package io.speedle.steam.pr;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

/**
 * Persists English PR review progress so a later run can resume round counts and PR linkage.
 * Files live under the Git common directory so they do not dirty the working tree used for
 * fast-forward sync after a merge.
 *
 * <p>Progress is keyed by the tracking issue plus the real PR number or head branch. Planner
 * task names alone are not unique across reconstructed runs.
 */
public final class PrProgressStore {
    public static final String STATUS_PENDING = "Pending";
    public static final String STATUS_ESCALATED = "Escalated";
    public static final String STATUS_COORDINATOR_REPAIR = "Coordinator repair";
    public static final String STATUS_MERGED = "Merged";

    private static final ObjectMapper JSON = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Progress(
            String taskId,
            Integer issueNumber,
            Integer prNumber,
            String prUrl,
            String headBranch,
            String headSha,
            int completedReviewFixRounds,
            String status,
            String detail,
            String updatedAt,
            String authorAgentId,
            String lastActionableFingerprint
    ) {
        public Progress {
            taskId = taskId == null ? "" : taskId;
            headBranch = headBranch == null ? "" : headBranch;
            status = status == null ? "" : status;
            detail = detail == null ? "" : detail;
            updatedAt = updatedAt == null ? "" : updatedAt;
            authorAgentId = authorAgentId == null ? "" : authorAgentId;
            lastActionableFingerprint = lastActionableFingerprint == null ? "" : lastActionableFingerprint;
        }

        /** Backward-compatible constructor used by older call sites and fixtures. */
        public Progress(
                String taskId,
                Integer issueNumber,
                Integer prNumber,
                String prUrl,
                String headBranch,
                String headSha,
                int completedReviewFixRounds,
                String status,
                String detail,
                String updatedAt
        ) {
            this(taskId, issueNumber, prNumber, prUrl, headBranch, headSha, completedReviewFixRounds,
                    status, detail, updatedAt, "", "");
        }
    }

    private final Path root;

    public PrProgressStore(Path workspace) {
        this.root = resolveRoot(workspace);
    }

    public Path root() {
        return root;
    }

    /**
     * Loads progress for a concrete issue + PR/branch identity. Task IDs alone are not used as the
     * primary key because independent planner names can collide across reconstructed runs.
     */
    public Optional<Progress> load(Integer issueNumber, Integer prNumber, String headBranch) {
        Path direct = fileFor(issueNumber, prNumber, headBranch);
        Optional<Progress> loaded = read(direct);
        if (loaded.isPresent()) {
            return loaded;
        }
        if (issueNumber == null && (prNumber == null) && (headBranch == null || headBranch.isBlank())) {
            return Optional.empty();
        }
        return listAll().stream()
                .filter(progress -> matchesIdentity(progress, issueNumber, prNumber, headBranch))
                .max(Comparator.comparing(Progress::updatedAt, Comparator.nullsLast(String::compareTo)));
    }

    /**
     * Finds resumable progress for a reconstructed run of the same issue-linked task.
     * Prefers an exact PR match, then the stored head branch, then the newest matching task id
     * under the same issue.
     */
    public Optional<Progress> findResumable(Integer issueNumber, String taskId, String headBranch) {
        if (issueNumber != null) {
            List<Progress> forIssue = listAll().stream()
                    .filter(progress -> Objects.equals(issueNumber, progress.issueNumber()))
                    .toList();
            Optional<Progress> byBranch = forIssue.stream()
                    .filter(progress -> headBranch != null && headBranch.equals(progress.headBranch()))
                    .max(Comparator.comparing(Progress::updatedAt, Comparator.nullsLast(String::compareTo)));
            if (byBranch.isPresent()) {
                return byBranch;
            }
            if (taskId != null && !taskId.isBlank()) {
                Optional<Progress> byTask = forIssue.stream()
                        .filter(progress -> taskId.equals(progress.taskId()))
                        .max(Comparator.comparing(Progress::updatedAt, Comparator.nullsLast(String::compareTo)));
                if (byTask.isPresent()) {
                    return byTask;
                }
            }
        }
        return load(issueNumber, null, headBranch);
    }

    /** @deprecated Prefer {@link #load(Integer, Integer, String)} keyed by issue and PR/branch. */
    @Deprecated
    public Optional<Progress> load(String taskId) {
        if (taskId == null || taskId.isBlank()) {
            return Optional.empty();
        }
        Optional<Progress> legacy = read(root.resolve(safe(taskId) + ".json"));
        if (legacy.isPresent()) {
            return legacy;
        }
        return listAll().stream()
                .filter(progress -> taskId.equals(progress.taskId()))
                .max(Comparator.comparing(Progress::updatedAt, Comparator.nullsLast(String::compareTo)));
    }

    public void save(Progress progress) {
        Objects.requireNonNull(progress, "progress");
        try {
            Files.createDirectories(root);
            Path target = fileFor(progress.issueNumber(), progress.prNumber(), progress.headBranch());
            Path tmp = Files.createTempFile(root, target.getFileName().toString() + ".", ".tmp");
            try {
                JSON.writeValue(tmp.toFile(), progress);
                try {
                    Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                } catch (AtomicMoveNotSupportedException ex) {
                    Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
                }
            } finally {
                Files.deleteIfExists(tmp);
            }
        } catch (IOException e) {
            throw new IllegalStateException("Could not persist PR progress for issue="
                    + progress.issueNumber() + " pr=" + progress.prNumber()
                    + " branch=" + progress.headBranch(), e);
        }
    }

    Path fileFor(Integer issueNumber, Integer prNumber, String headBranch) {
        if (issueNumber != null && prNumber != null) {
            return root.resolve("issue-" + issueNumber + "-pr-" + prNumber + ".json");
        }
        if (issueNumber != null && headBranch != null && !headBranch.isBlank()) {
            return root.resolve("issue-" + issueNumber + "-branch-" + safe(headBranch) + ".json");
        }
        if (headBranch != null && !headBranch.isBlank()) {
            return root.resolve("branch-" + safe(headBranch) + ".json");
        }
        return root.resolve("task-unknown.json");
    }

    private static boolean matchesIdentity(Progress progress, Integer issueNumber, Integer prNumber, String headBranch) {
        if (issueNumber != null && !Objects.equals(issueNumber, progress.issueNumber())) {
            return false;
        }
        if (prNumber != null && !Objects.equals(prNumber, progress.prNumber())) {
            return false;
        }
        if (headBranch != null && !headBranch.isBlank() && !headBranch.equals(progress.headBranch())) {
            return false;
        }
        return issueNumber != null || prNumber != null || (headBranch != null && !headBranch.isBlank());
    }

    private Optional<Progress> read(Path file) {
        if (!Files.isRegularFile(file)) {
            return Optional.empty();
        }
        try {
            return Optional.of(JSON.readValue(file.toFile(), Progress.class));
        } catch (IOException e) {
            return Optional.empty();
        }
    }

    private List<Progress> listAll() {
        if (!Files.isDirectory(root)) {
            return List.of();
        }
        List<Progress> out = new ArrayList<>();
        try (Stream<Path> stream = Files.list(root)) {
            stream.filter(path -> path.getFileName().toString().endsWith(".json"))
                    .forEach(path -> read(path).ifPresent(out::add));
        } catch (IOException ignored) {
            // Best-effort listing for resume.
        }
        return out;
    }

    private static String safe(String raw) {
        String value = raw == null || raw.isBlank() ? "task" : raw.replaceAll("[^A-Za-z0-9._-]", "-");
        return value.length() > 96 ? value.substring(0, 96) : value;
    }

    private static Path resolveRoot(Path workspace) {
        Path base = workspace == null ? Path.of(".") : workspace.toAbsolutePath().normalize();
        try {
            Process process = new ProcessBuilder("git", "rev-parse", "--git-common-dir")
                    .directory(base.toFile())
                    .redirectErrorStream(true)
                    .start();
            String out = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8).strip();
            if (process.waitFor(10, TimeUnit.SECONDS) && process.exitValue() == 0 && !out.isBlank()) {
                Path common = Path.of(out);
                if (!common.isAbsolute()) {
                    common = base.resolve(common);
                }
                return common.toAbsolutePath().normalize().resolve("steam-pr-progress");
            }
        } catch (Exception ignored) {
            // Fall back to a non-repo location below.
        }
        return base.resolve(".steam").resolve("pr-progress");
    }
}

package io.speedle.steam.pr;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

/**
 * Persists English PR review progress so a later run can resume round counts and PR linkage.
 * Files live under the Git common directory so they do not dirty the working tree used for
 * fast-forward sync after a merge.
 */
public final class PrProgressStore {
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
            String updatedAt
    ) {}

    private final Path root;

    public PrProgressStore(Path workspace) {
        this.root = resolveRoot(workspace);
    }

    public Optional<Progress> load(String taskId) {
        Path file = fileFor(taskId);
        if (!Files.isRegularFile(file)) {
            return Optional.empty();
        }
        try {
            return Optional.of(JSON.readValue(file.toFile(), Progress.class));
        } catch (IOException e) {
            return Optional.empty();
        }
    }

    public void save(Progress progress) {
        try {
            Files.createDirectories(root);
            JSON.writeValue(fileFor(progress.taskId()).toFile(), progress);
        } catch (IOException e) {
            throw new IllegalStateException("Could not persist PR progress for " + progress.taskId(), e);
        }
    }

    private Path fileFor(String taskId) {
        String safe = taskId == null || taskId.isBlank() ? "task" : taskId.replaceAll("[^A-Za-z0-9._-]", "-");
        return root.resolve(safe + ".json");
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

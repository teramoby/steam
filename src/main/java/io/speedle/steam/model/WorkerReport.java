package io.speedle.steam.model;

import io.speedle.steam.agent.TerminalText;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Structured worker exit report parsed from a {@code .last.md} file or final stdout.
 *
 * <p>Workers should emit a first-line status header ({@code READY:}, {@code QUESTION:},
 * {@code BLOCKED:}, or {@code FAILED:}). Legacy workers without a header remain compatible:
 * exit 0 maps to {@link Status#READY}, non-zero maps to {@link Status#FAILED}.
 */
public record WorkerReport(
        Status status,
        String headline,
        String body,
        boolean explicitHeader
) {
    public enum Status {
        READY,
        QUESTION,
        BLOCKED,
        FAILED
    }

    public static final int MAX_REPORT_BYTES = 64 * 1024;
    /** Max chars of {@link #body()} embedded into Coordinator recovery/clarification prompts. */
    public static final int MAX_PROMPT_BODY_CHARS = 8_000;

    private static final Pattern STATUS_PREFIX = Pattern.compile(
            "^(READY|QUESTION|BLOCKED|FAILED)\\s*:\\s*(.*)$",
            Pattern.CASE_INSENSITIVE | Pattern.DOTALL
    );

    public WorkerReport {
        status = status == null ? Status.FAILED : status;
        headline = TerminalText.sanitize(headline == null ? "" : headline);
        body = TerminalText.sanitize(body == null ? "" : body);
    }

    /**
     * Bounds report body text for Coordinator prompts so huge build logs cannot overflow context.
     */
    public static String boundForPrompt(String text) {
        if (text == null || text.isBlank()) {
            return "";
        }
        if (text.length() <= MAX_PROMPT_BODY_CHARS) {
            return text;
        }
        return text.substring(0, MAX_PROMPT_BODY_CHARS)
                + "\n...[truncated, " + text.length() + " chars total]";
    }

    /** Bounded {@link #body()} for Coordinator recovery / clarification prompts. */
    public String boundedBody() {
        return boundForPrompt(body);
    }

    /**
     * Prefers a non-empty bounded {@code reportFile} read; falls back to {@code stdout}.
     * Missing or unreadable files never throw.
     */
    public static WorkerReport parse(Path reportFile, String stdout, int exitCode) {
        String fileText = readBounded(reportFile);
        if (fileText != null && !fileText.isBlank()) {
            return parse(fileText, exitCode);
        }
        return parse(stdout == null ? "" : stdout, exitCode);
    }

    public static WorkerReport parse(String text, int exitCode) {
        String raw = text == null ? "" : text;
        String trimmed = raw.trim();
        StatusLine matched = findStatusLine(trimmed);
        if (matched != null) {
            Status status = matched.status;
            // Non-zero exit must never pass as READY even if the worker printed READY:
            if (exitCode != 0 && status == Status.READY) {
                status = Status.FAILED;
            }
            String headline = matched.rest == null ? "" : matched.rest.trim();
            return new WorkerReport(status, headline, trimmed, true);
        }
        String firstLine = firstNonBlankLine(trimmed);
        if (exitCode == 0) {
            return new WorkerReport(Status.READY, firstLine, trimmed, false);
        }
        return new WorkerReport(Status.FAILED, firstLine, trimmed, false);
    }

    /** Same segment rules as worktree branch naming: safe for path components. */
    public static String sanitizeTaskId(String taskId) {
        if (taskId == null || taskId.isBlank()) {
            return "task";
        }
        String clean = taskId.trim().replaceAll("[^A-Za-z0-9._-]", "-").replaceAll("-{2,}", "-");
        return clean.length() > 48 ? clean.substring(0, 48) : clean;
    }

    /**
     * Resolves the worker report under the Steam state dir of the <em>main</em> workspace
     * ({@code <workspace>/.steam/runs/<runId>/<taskId>.last.md}), never under a task worktree
     * {@code execDir}, so the report cannot be committed or merged with worker changes.
     */
    public static Path reportPath(Path workspace, String runId, String taskId) {
        return reportPath(workspace, runId, taskId, null);
    }

    /**
     * Like {@link #reportPath(Path, String, String)} with an optional per-attempt nonce so failover
     * retries cannot read a prior attempt's report ({@code <taskId>.<nonce>.last.md}).
     */
    public static Path reportPath(Path workspace, String runId, String taskId, String attemptNonce) {
        Path base = workspace == null ? Path.of(".") : workspace;
        String safeRun = sanitizeTaskId(runId == null || runId.isBlank() ? "run" : runId);
        String name = sanitizeTaskId(taskId);
        if (attemptNonce != null && !attemptNonce.isBlank()) {
            name = name + "." + sanitizeTaskId(attemptNonce);
        }
        return base.resolve(".steam").resolve("runs").resolve(safeRun)
                .resolve(name + ".last.md");
    }

    private static String readBounded(Path reportFile) {
        if (reportFile == null || !Files.isRegularFile(reportFile)) {
            return null;
        }
        try (InputStream in = Files.newInputStream(reportFile)) {
            byte[] buf = in.readNBytes(MAX_REPORT_BYTES);
            if (buf.length == 0) {
                return "";
            }
            return new String(buf, StandardCharsets.UTF_8);
        } catch (IOException ignored) {
            return null;
        }
    }

    /**
     * Inspects only the first non-blank line, and if that is not a status header, the final
     * non-blank line. Interior log lines containing {@code READY:}/{@code FAILED:} etc. are ignored.
     */
    private static StatusLine findStatusLine(String trimmed) {
        if (trimmed.isEmpty()) {
            return null;
        }
        String first = firstNonBlankLine(trimmed);
        StatusLine fromFirst = parseStatusLine(first);
        if (fromFirst != null) {
            return fromFirst;
        }
        String last = lastNonBlankLine(trimmed);
        if (last.isEmpty() || last.equals(first)) {
            return null;
        }
        return parseStatusLine(last);
    }

    private static StatusLine parseStatusLine(String line) {
        if (line == null || line.isBlank()) {
            return null;
        }
        Matcher m = STATUS_PREFIX.matcher(line.strip());
        if (!m.matches()) {
            return null;
        }
        Status status = Status.valueOf(m.group(1).toUpperCase(Locale.ROOT));
        return new StatusLine(status, m.group(2));
    }

    private static String firstNonBlankLine(String text) {
        if (text == null || text.isBlank()) {
            return "";
        }
        for (String line : text.split("\\R")) {
            if (line != null && !line.isBlank()) {
                return line.strip();
            }
        }
        return "";
    }

    private static String lastNonBlankLine(String text) {
        if (text == null || text.isBlank()) {
            return "";
        }
        String last = "";
        for (String line : text.split("\\R")) {
            if (line != null && !line.isBlank()) {
                last = line.strip();
            }
        }
        return last;
    }

    private record StatusLine(Status status, String rest) {}
}

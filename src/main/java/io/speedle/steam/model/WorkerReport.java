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
            String headline = matched.rest == null ? "" : matched.rest.trim();
            return new WorkerReport(matched.status, headline, trimmed, true);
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

    public static Path reportPath(Path execDir, String runId, String taskId) {
        Path base = execDir == null ? Path.of(".") : execDir;
        String safeRun = sanitizeTaskId(runId == null || runId.isBlank() ? "run" : runId);
        return base.resolve(".steam").resolve("runs").resolve(safeRun)
                .resolve(sanitizeTaskId(taskId) + ".last.md");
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

    private static StatusLine findStatusLine(String trimmed) {
        if (trimmed.isEmpty()) {
            return null;
        }
        String first = firstNonBlankLine(trimmed);
        StatusLine fromFirst = parseStatusLine(first);
        if (fromFirst != null) {
            return fromFirst;
        }
        String lastStatus = null;
        for (String line : trimmed.split("\\R")) {
            if (line == null || line.isBlank()) {
                continue;
            }
            if (parseStatusLine(line.strip()) != null) {
                lastStatus = line.strip();
            }
        }
        return lastStatus == null ? null : parseStatusLine(lastStatus);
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

    private record StatusLine(Status status, String rest) {}
}

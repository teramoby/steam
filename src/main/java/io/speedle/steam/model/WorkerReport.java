package io.speedle.steam.model;

import io.speedle.steam.agent.TerminalText;
import java.io.IOException;
import java.nio.channels.Channels;
import java.nio.channels.SeekableByteChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Structured worker exit report parsed from final stdout or, for backward compatibility, a
 * {@code .last.md} report file.
 *
 * <p>CODE workers report on stdout: the final {@code STEAM_STATUS: <STATUS>: ...} marker is
 * authoritative (last marker wins). Without a marker a bare {@code READY:} / {@code QUESTION:} /
 * {@code BLOCKED:} / {@code FAILED:} header is trusted solely as the first non-blank line. Legacy
 * exit-0 stdout without a trusted header maps to {@link Status#READY}, non-zero maps to
 * {@link Status#FAILED}. The confined report-file reader is retained for callers that still
 * supply a report path; its first or last non-blank line may carry the status header.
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
    /** Max chars of {@link #headline()} inserted into Coordinator prompts. */
    public static final int MAX_HEADLINE_CHARS = 1_024;

    private static final Pattern STATUS_PREFIX = Pattern.compile(
            "^(READY|QUESTION|BLOCKED|FAILED)\\s*:\\s*(.*)$",
            Pattern.CASE_INSENSITIVE | Pattern.DOTALL
    );

    /** Explicit stdout marker for status headers that are not the first non-blank line. */
    private static final Pattern PROTOCOL_STATUS_PREFIX = Pattern.compile(
            "^STEAM_STATUS\\s*:\\s*(READY|QUESTION|BLOCKED|FAILED)\\s*:\\s*(.*)$",
            Pattern.CASE_INSENSITIVE | Pattern.DOTALL
    );
    /**
     * Recognized marker token at the start of a stripped stdout line. Longer identifiers such as
     * {@code STEAM_STATUS_CODE} or {@code STEAM_STATUSES} do not match.
     */
    private static final Pattern PROTOCOL_MARKER_TOKEN = Pattern.compile(
            "^STEAM_STATUS(?![A-Za-z0-9_])",
            Pattern.CASE_INSENSITIVE
    );
    /** Max chars of a malformed marker line echoed into the FAILED diagnostic headline. */
    private static final int MAX_MALFORMED_MARKER_EXCERPT_CHARS = 160;
    private static final Pattern LINE_BREAK = Pattern.compile("\\R");

    public WorkerReport {
        status = status == null ? Status.FAILED : status;
        headline = boundHeadline(TerminalText.sanitize(headline == null ? "" : headline));
        body = TerminalText.sanitize(body == null ? "" : body);
    }

    /** Truncates oversized headlines so a single-line status cannot bloat Coordinator prompts. */
    private static String boundHeadline(String text) {
        if (text == null || text.isEmpty()) {
            return "";
        }
        if (text.length() <= MAX_HEADLINE_CHARS) {
            return text;
        }
        if (MAX_HEADLINE_CHARS <= 3) {
            return text.substring(0, MAX_HEADLINE_CHARS);
        }
        return text.substring(0, MAX_HEADLINE_CHARS - 3) + "...";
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
        WorkerReport fromFile = readReportFile(reportFile, exitCode);
        if (fromFile != null) return fromFile;
        return parseStdoutFallback(stdout == null ? "" : stdout, exitCode);
    }

    /**
     * Parses the explicit worker report file, where trusted status headers may be the first or
     * final non-blank line. This is the authoritative channel, so a trailing
     * {@code FAILED:} / {@code QUESTION:} line in a hand-written report is deterministic.
     */
    public static WorkerReport parseReportFile(String content, int exitCode) {
        String trimmed = content == null ? "" : content.trim();
        return parseWith(trimmed, exitCode, findStatusLine(trimmed));
    }

    /**
     * Parses stdout from a worker that did not write a report file. Bare status headers are only
     * trusted as the first non-blank line; later lines must use the explicit
     * {@code STEAM_STATUS: <STATUS>: ...} marker. This avoids misclassifying legacy output that
     * merely happens to end with lines such as {@code FAILED: 2 tests (fixed in a1b2c3d)}.
     */
    public static WorkerReport parseStdoutFallback(String stdout, int exitCode) {
        String trimmed = stdout == null ? "" : stdout.trim();
        return parseWith(trimmed, exitCode, findStdoutStatusLine(trimmed));
    }

    /**
     * Backward-compatible alias for {@link #parseReportFile(String, int)}: direct text is treated
     * as report content rather than raw CLI stdout.
     */
    public static WorkerReport parse(String text, int exitCode) {
        return parseReportFile(text, exitCode);
    }

    private static WorkerReport parseWith(String trimmed, int exitCode, StatusLine matched) {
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

    private static WorkerReport readReportFile(Path reportFile, int exitCode) {
        if (reportFile == null) {
            return null;
        }
        WorkerReport unsafe = rejectUnsafeReportPath(reportFile);
        if (unsafe != null) {
            return unsafe;
        }
        if (!Files.isRegularFile(reportFile, LinkOption.NOFOLLOW_LINKS)) {
            return null;
        }
        try (SeekableByteChannel channel = Files.newByteChannel(
                reportFile, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
            var in = Channels.newInputStream(channel);
            long size = channel.size();
            if (size <= MAX_REPORT_BYTES) {
                String text = new String(in.readNBytes(MAX_REPORT_BYTES), StandardCharsets.UTF_8);
                return text.isBlank() ? null : parseReportFile(text, exitCode);
            }
            int half = MAX_REPORT_BYTES / 2;
            // Include up to three bytes of lookbehind at the tail cut (enough for a UTF-8 line break).
            String head = new String(in.readNBytes(half - 3), StandardCharsets.UTF_8);
            channel.position(size - half - 3);
            String tail = new String(in.readNBytes(half + 3), StandardCharsets.UTF_8);
            String body = (head + "\n...[report truncated]\n" + tail).trim();
            StatusLine header = parseStatusLine(firstNonBlankLine(head));
            if (header == null) {
                // Do not mistake the suffix of a line cut in the middle for a status header.
                Matcher firstBreak = LINE_BREAK.matcher(tail);
                if (firstBreak.find()) {
                    header = parseStatusLine(lastNonBlankLine(tail.substring(firstBreak.end())));
                }
            }
            if (header == null) {
                return new WorkerReport(Status.FAILED,
                        "Report file exceeded 64 KiB with no explicit status header", body, false);
            }
            return parseWith(body, exitCode, header);
        } catch (IOException ignored) {
            return null;
        }
    }

    /**
     * Fail closed when the report path is a symlink or sits under a symlinked {@code .steam}/
     * {@code runs}/{@code <runId>} ancestor. Never follows the link target (which could leak host
     * secrets into Coordinator prompts) and never falls through to a silent {@code READY}.
     *
     * @return a {@link Status#FAILED} report when unsafe, or {@code null} when the path is safe to
     *     open (or simply missing)
     */
    private static WorkerReport rejectUnsafeReportPath(Path reportFile) {
        Path absolute = reportFile.toAbsolutePath().normalize();
        try {
            if (Files.isSymbolicLink(absolute)) {
                return unsafeSymlinkReport();
            }
            Path runDir = absolute.getParent();
            if (runDir == null) {
                return unsafeSymlinkReport();
            }
            // Walk .steam/runs/<runId> ancestors only — not all the way to filesystem root
            // (macOS /tmp → /private/tmp would otherwise reject every temp-dir test).
            Path cursor = runDir;
            for (int depth = 0; cursor != null && depth < 3; depth++) {
                if (Files.isSymbolicLink(cursor)) {
                    return unsafeSymlinkReport();
                }
                String name = cursor.getFileName() == null ? "" : cursor.getFileName().toString();
                cursor = cursor.getParent();
                if (".steam".equals(name)) {
                    break;
                }
            }
            if (!Files.exists(absolute, LinkOption.NOFOLLOW_LINKS)) {
                return null;
            }
            if (!Files.isRegularFile(absolute, LinkOption.NOFOLLOW_LINKS)) {
                return unsafeSymlinkReport();
            }
            Path realFile = absolute.toRealPath(LinkOption.NOFOLLOW_LINKS);
            Path realRunDir = runDir.toRealPath(LinkOption.NOFOLLOW_LINKS);
            if (!realFile.startsWith(realRunDir)) {
                return unsafeSymlinkReport();
            }
            return null;
        } catch (IOException | SecurityException ex) {
            return unsafeSymlinkReport();
        }
    }

    private static WorkerReport unsafeSymlinkReport() {
        return new WorkerReport(
                Status.FAILED,
                "Unsafe symlink report path",
                "",
                false
        );
    }

    /**
     * Report-file rules: inspect only the first non-blank line, and if that is not a status
     * header, the final non-blank line. Interior log lines containing {@code READY:} /
     * {@code FAILED:} etc. are ignored.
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

    /**
     * Stdout rules: the mandatory {@code STEAM_STATUS: <STATUS>: ...} protocol marker is
     * authoritative wherever it appears, and when multiple markers appear the last one wins so
     * trailing cleanup logs cannot mask an explicit question/block and an early bare header cannot
     * override the final marker. Without any marker, a bare header is only trusted as the first
     * non-blank line (legacy workers); incidental plain {@code FAILED:}/{@code QUESTION:} prose
     * later in stdout is ignored. A line starting with the {@code STEAM_STATUS} token whose
     * grammar or status is invalid (for example the literal {@code <STATUS>} template or a missing
     * second colon) counts as an explicit marker resolving to {@link Status#FAILED} with a
     * bounded diagnostic, subject to the same last-marker-wins ordering.
     */
    private static StatusLine findStdoutStatusLine(String trimmed) {
        if (trimmed.isEmpty()) {
            return null;
        }
        StatusLine lastProtocol = null;
        for (String line : trimmed.split("\\R")) {
            if (line == null || line.isBlank()) {
                continue;
            }
            String stripped = line.strip();
            StatusLine protocol = parseProtocolStatusLine(stripped);
            if (protocol == null && PROTOCOL_MARKER_TOKEN.matcher(stripped).find()) {
                // A recognized marker with invalid grammar or status must not silently fall back
                // to legacy exit-code READY; it is an explicit (malformed) final report.
                protocol = malformedMarker(stripped);
            }
            if (protocol != null) {
                lastProtocol = protocol;
            }
        }
        if (lastProtocol != null) {
            return lastProtocol;
        }
        return parseStatusLine(firstNonBlankLine(trimmed));
    }

    private static StatusLine malformedMarker(String line) {
        String excerpt = line.length() <= MAX_MALFORMED_MARKER_EXCERPT_CHARS
                ? line
                : line.substring(0, MAX_MALFORMED_MARKER_EXCERPT_CHARS - 3) + "...";
        return new StatusLine(Status.FAILED,
                "Malformed STEAM_STATUS marker (expected "
                        + "STEAM_STATUS: READY|QUESTION|BLOCKED|FAILED: <summary>): " + excerpt);
    }

    private static StatusLine parseStatusLine(String line) {
        return parseStatusLine(line, false);
    }

    private static StatusLine parseProtocolStatusLine(String line) {
        return parseStatusLine(line, true);
    }

    private static StatusLine parseStatusLine(String line, boolean requireProtocolMarker) {
        if (line == null || line.isBlank()) {
            return null;
        }
        String stripped = line.strip();
        Matcher protocol = PROTOCOL_STATUS_PREFIX.matcher(stripped);
        if (protocol.matches()) {
            Status status = Status.valueOf(protocol.group(1).toUpperCase(Locale.ROOT));
            return new StatusLine(status, protocol.group(2));
        }
        if (requireProtocolMarker) {
            return null;
        }
        Matcher bare = STATUS_PREFIX.matcher(stripped);
        if (!bare.matches()) {
            return null;
        }
        Status status = Status.valueOf(bare.group(1).toUpperCase(Locale.ROOT));
        return new StatusLine(status, bare.group(2));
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

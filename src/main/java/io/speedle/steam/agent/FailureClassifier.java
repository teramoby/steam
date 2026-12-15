package io.speedle.steam.agent;

import io.speedle.steam.model.FailureKind;
import java.time.Clock;
import java.time.DateTimeException;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Classifies CLI subprocess outcomes into actionable failover / circuit-breaker categories,
 * including parsing provider-reported quota reset windows (e.g. "Resets in 1h36m25s").
 */
public final class FailureClassifier {
    private static final Pattern RESET_HMS_PATTERN = Pattern.compile(
            "(?i)(?:resets?\\s+in|retry\\s+(?:after|in)|try\\s+again\\s+in)\\s*"
                    + "(?:(\\d+)\\s*h(?:ours?)?)?\\s*"
                    + "(?:(\\d+)\\s*m(?:in(?:ute)?s?)?)?\\s*"
                    + "(?:(\\d+)\\s*s(?:ec(?:ond)?s?)?)?"
    );
    /** Bounds applied to every CLI-supplied reset hint, relative or absolute. */
    private static final long MIN_RESET_SECONDS = 15L;
    private static final long MAX_RESET_SECONDS = 4L * 3600L;
    private static final Pattern RESET_AT_PATTERN = Pattern.compile(
            "(?i)\\b(?:resets?|retry)\\s+(?:at|on)\\s+"
                    + "(\\d{4}-\\d{2}-\\d{2})[T\\s]+(\\d{2}:\\d{2}(?::\\d{2})?)\\s*(Z|[+-]\\d{2}:?\\d{2})(?![A-Za-z0-9:])"
    );
    private static final Pattern RESET_ONLY_PATTERN = Pattern.compile(
            "(?i)\\s*(?:resets?|retry)\\s+(?:at|on)\\s+"
                    + "\\d{4}-\\d{2}-\\d{2}[T\\s]+\\d{2}:\\d{2}(?::\\d{2})?\\s*(?:Z|[+-]\\d{2}:?\\d{2})\\s*[.;]?\\s*"
    );
    private static final Pattern STATUS_429_PATTERN = Pattern.compile(
            "(?i)(?:\\b(?:http(?:/[0-9.]+)?|status|error[_\\s]*code|code)\\s*[:=]?\\s*429\\b"
                    + "|\\b429\\s+too\\s+many\\s+requests\\b|resource_exhausted"
                    + "|\\brequest\\s+rejected\\s*\\(429\\))"
    );
    private static final Pattern QUOTA_PATTERN = Pattern.compile(
            "(?i)(?:individual\\s+quota\\s+reached"
                    + "|exceeded\\s+the\\s+(?:(?:daily|weekly|monthly)\\s+)?usage\\s+quota|quota\\s+exceeded|quota\\s+exhausted"
                    + "|insufficient[\\s_]+(?:balance|credits?|quota)|out\\s+of\\s+credits"
                    + "|payment\\s+required|\\bstatus\\s*[:=]?\\s*402\\b|usage[\\s_]+limit[\\s_]+reached"
                    + "|credit\\s+balance\\s+is\\s+too\\s+low)"
    );
    private static final Pattern AUTH_PATTERN = Pattern.compile(
            "(?i)(?:\\b401\\s+unauthorized\\b|\\b403\\s+forbidden\\b|not\\s+logged\\s+in"
                    + "|login\\s+required|please\\s+run\\s+.*login|authentication\\s+(?:failed|required)"
                    + "|invalid[\\s_]+api[\\s_]+key|missing[\\s_]+api[\\s_]+key|session\\s+expired"
                    + "|unable\\s+to\\s+authenticate|cursor_api_key)"
    );
    private static final Pattern MODEL_PATTERN = Pattern.compile(
            "(?i)(?:model[\\s_]+not[\\s_]+found|invalidmodelerror|invalid\\s+model"
                    + "|unknown\\s+model|model\\s+.*\\s+is\\s+not\\s+available|unsupported\\s+model)"
    );
    private static final String EFFORT_TOKEN = "(?:--?|\\b)(?:reasoning[\\s_.-]*)?effort(?:\\s+level)?\\b";
    private static final Pattern EFFORT_PATTERN = Pattern.compile(
            "(?i)(?:unsupported\\s+['\"]?" + EFFORT_TOKEN
                    + "|" + EFFORT_TOKEN + "['\"]?[^\\r\\n]{0,80}(?:not\\s+supported|unsupported|does\\s+not\\s+support|is\\s+invalid)"
                    + "|model[^\\r\\n]{0,80}does\\s+not\\s+support[^\\r\\n]{0,80}" + EFFORT_TOKEN
                    + "|invalid\\s+(?:value[^\\r\\n]{0,60}for\\s+['\"]?" + EFFORT_TOKEN + "|['\"]?" + EFFORT_TOKEN + "))"
    );

    private FailureClassifier() {}

    public record Classification(FailureKind kind, long cooldownSeconds, String reason) {}

    public static Classification classify(int exitCode, String stdout, String stderr, boolean timedOut) {
        return classify(exitCode, stdout, stderr, timedOut, Clock.systemUTC());
    }

    public static Classification classify(
            int exitCode, String stdout, String stderr, boolean timedOut, Clock clock) {
        if (timedOut || exitCode == 124) {
            return new Classification(FailureKind.TIMEOUT, 0L, "subprocess timed out");
        }
        if (exitCode == 126 || exitCode == 127) {
            return new Classification(FailureKind.UNAVAILABLE,
                    FailureKind.UNAVAILABLE.defaultCooldownSeconds(),
                    "executable unavailable (exit " + exitCode + ")");
        }

        String out = stdout == null ? "" : stdout;
        String err = stderr == null ? "" : stderr;
        String combined = (out + "\n" + err).trim();

        // Even if a CLI exits 0, treat empty output + explicit error banner or top-level API error as failure
        boolean suspiciousZeroExit = exitCode == 0
                && (out.isBlank() || out.trim().startsWith("AGY_ERROR:") || out.trim().startsWith("Error:"));

        if (exitCode != 0 || suspiciousZeroExit) {
            long parsedReset = parseStreamsResetSeconds(out, err, combined, clock);

            if (QUOTA_PATTERN.matcher(combined).find()) {
                long ttl = parsedReset > 0 ? parsedReset : FailureKind.QUOTA_EXHAUSTED.defaultCooldownSeconds();
                return new Classification(FailureKind.QUOTA_EXHAUSTED, ttl, summarize(combined, "quota exhausted"));
            }
            if (STATUS_429_PATTERN.matcher(combined).find()
                    || combined.toLowerCase(Locale.ROOT).contains("rate limit")
                    || combined.toLowerCase(Locale.ROOT).contains("too many requests")) {
                FailureKind kind = parsedReset >= 600 ? FailureKind.QUOTA_EXHAUSTED : FailureKind.RATE_LIMITED;
                long ttl = parsedReset > 0 ? parsedReset : kind.defaultCooldownSeconds();
                return new Classification(kind, ttl, summarize(combined, "rate limited (429)"));
            }
            if (AUTH_PATTERN.matcher(combined).find()) {
                return new Classification(FailureKind.AUTH_REQUIRED,
                        FailureKind.AUTH_REQUIRED.defaultCooldownSeconds(),
                        summarize(combined, "authentication required"));
            }
            if (MODEL_PATTERN.matcher(combined).find() || EFFORT_PATTERN.matcher(combined).find()) {
                return new Classification(FailureKind.MODEL_UNAVAILABLE,
                        FailureKind.MODEL_UNAVAILABLE.defaultCooldownSeconds(),
                        summarize(combined, "model unavailable"));
            }
            if (exitCode != 0) {
                return new Classification(FailureKind.EXECUTION_ERROR, 0L,
                        summarize(combined, "process exited with code " + exitCode));
            }
            // Exit 0 with an explicit error banner is still a failure. Blank stdout is not:
            // some CLIs succeed while only writing files.
            String trimmedOut = out.trim();
            if (trimmedOut.startsWith("AGY_ERROR:") || trimmedOut.startsWith("Error:")) {
                return new Classification(FailureKind.EXECUTION_ERROR, 0L,
                        summarize(combined, "process reported an error despite exit 0"));
            }
        }

        return new Classification(FailureKind.NONE, 0L, "");
    }

    private static boolean isDiagnosticLine(String line) {
        String lower = line.toLowerCase(Locale.ROOT);
        return QUOTA_PATTERN.matcher(line).find()
                || STATUS_429_PATTERN.matcher(line).find()
                || lower.contains("rate limit")
                || lower.contains("too many requests");
    }

    private static boolean hasProviderDiagnostic(String text) {
        for (String line : text.split("\\R")) {
            if (isDiagnosticLine(line)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Streams are parsed independently so a diagnostic line at the end of one stream is never
     * joined with a reset-only line at the start of the other. A usable stderr hint wins; stdout
     * is consulted only when stderr yields nothing. Without a stderr diagnostic, absolute hints
     * come from either stream's own provenance and relative hints from the combined text.
     */
    private static long parseStreamsResetSeconds(String out, String err, String combined, Clock clock) {
        if (hasProviderDiagnostic(err)) {
            long fromErr = parseClassifiedResetSeconds(err, clock);
            return fromErr > 0L ? fromErr : parseClassifiedResetSeconds(out, clock);
        }
        Clock c = clock == null ? Clock.systemUTC() : clock;
        long abs = parseDiagnosticAbsoluteResetSeconds(err, c);
        if (abs <= 0L) {
            abs = parseDiagnosticAbsoluteResetSeconds(out, c);
        }
        return abs > 0L ? abs : parseRelativeResetSeconds(combined);
    }

    private static long parseDiagnosticAbsoluteResetSeconds(String text, Clock clock) {
        if (text == null || text.isBlank()) {
            return 0L;
        }
        String[] lines = text.split("\\R");
        for (int i = 0; i < lines.length; i++) {
            if (!isDiagnosticLine(lines[i])) {
                continue;
            }
            long abs = parseAbsoluteResetSeconds(lines[i], clock);
            if (abs > 0L) {
                return abs;
            }
            if (i + 1 < lines.length && RESET_ONLY_PATTERN.matcher(lines[i + 1]).matches()) {
                abs = parseAbsoluteResetSeconds(lines[i + 1], clock);
                if (abs > 0L) {
                    return abs;
                }
            }
        }
        return 0L;
    }

    /**
     * Classification-path parsing: an absolute hint counts only on a provider quota/429
     * diagnostic line or on the reset-only line immediately following it. Otherwise the
     * legacy relative hint applies.
     */
    private static long parseClassifiedResetSeconds(String text, Clock clock) {
        if (text == null || text.isBlank()) {
            return 0L;
        }
        long abs = parseDiagnosticAbsoluteResetSeconds(text, clock == null ? Clock.systemUTC() : clock);
        return abs > 0L ? abs : parseRelativeResetSeconds(text);
    }

    public static long parseResetSeconds(String text) {
        return parseResetSeconds(text, Clock.systemUTC());
    }

    /**
     * Parses a reset window relative to {@code clock}. A valid explicit absolute timestamp with a
     * required UTC offset ("reset at 2040-01-15 12:00:00 +0800") takes precedence over a relative
     * hint ("Resets in 1h36m25s"). Both forms are clamped to the same bounds: at least 15 seconds
     * and at most four hours. Returns 0 when nothing usable is found; malformed offsets and
     * elapsed timestamps are ignored, so a malformed absolute can fall back to a valid relative hint.
     */
    public static long parseResetSeconds(String text, Clock clock) {
        if (text == null || text.isBlank()) {
            return 0L;
        }
        long absolute = parseAbsoluteResetSeconds(text, clock == null ? Clock.systemUTC() : clock);
        if (absolute > 0L) {
            return absolute;
        }
        return parseRelativeResetSeconds(text);
    }

    private static long parseAbsoluteResetSeconds(String text, Clock clock) {
        Matcher m = RESET_AT_PATTERN.matcher(text);
        while (m.find()) {
            try {
                LocalDate date = LocalDate.parse(m.group(1));
                String time = m.group(2);
                LocalTime localTime = LocalTime.parse(time.length() == 5 ? time + ":00" : time);
                LocalDateTime local = LocalDateTime.of(date, localTime);
                ZoneId zone = ZoneOffset.of(m.group(3).toUpperCase(Locale.ROOT));
                Instant target = local.atZone(zone).toInstant();
                long seconds = Duration.between(clock.instant(), target).getSeconds();
                if (seconds > 0L) {
                    return Math.clamp(seconds, MIN_RESET_SECONDS, MAX_RESET_SECONDS);
                }
            } catch (DateTimeException | ArithmeticException ignored) {
                // invalid timestamp: try the next candidate, else fall back to the default cooldown
            }
        }
        return 0L;
    }

    private static long parseRelativeResetSeconds(String text) {
        Matcher m = RESET_HMS_PATTERN.matcher(text);
        while (m.find()) {
            String h = m.group(1);
            String min = m.group(2);
            String sec = m.group(3);
            if (h == null && min == null && sec == null) {
                continue;
            }
            long total = 0L;
            total = addCappedSeconds(total, h, 3600L);
            total = addCappedSeconds(total, min, 60L);
            total = addCappedSeconds(total, sec, 1L);
            if (total > 0L) {
                return Math.clamp(total, MIN_RESET_SECONDS, MAX_RESET_SECONDS);
            }
        }
        return 0L;
    }

    private static long addCappedSeconds(long currentTotal, String digits, long unitSeconds) {
        if (digits == null || currentTotal >= MAX_RESET_SECONDS) {
            return Math.min(currentTotal, MAX_RESET_SECONDS);
        }
        long maxUnits = (MAX_RESET_SECONDS - currentTotal) / unitSeconds;
        long maxBeforeLast = maxUnits / 10L;
        long maxLastDigit = maxUnits % 10L;
        long value = 0L;
        for (int i = 0; i < digits.length(); i++) {
            int digit = digits.charAt(i) - '0';
            if (value > maxBeforeLast || (value == maxBeforeLast && digit > maxLastDigit)) {
                return MAX_RESET_SECONDS;
            }
            value = value * 10L + digit;
        }
        return currentTotal + value * unitSeconds;
    }

    private static String summarize(String text, String fallback) {
        if (text == null || text.isBlank()) {
            return fallback;
        }
        for (String line : text.split("\\R")) {
            String trimmed = line.trim();
            if (trimmed.isEmpty() || trimmed.startsWith("[sandbox]") || trimmed.startsWith("[tool]")) {
                continue;
            }
            return trimmed.length() > 160 ? trimmed.substring(0, 157) + "..." : trimmed;
        }
        return fallback;
    }
}

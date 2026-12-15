package io.speedle.steam.agent;

import static org.assertj.core.api.Assertions.assertThat;

import io.speedle.steam.model.FailureKind;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import org.junit.jupiter.api.Test;

class FailureClassifierTest {

    @Test
    void parsesAgyQuotaExhaustionAndExactResetWindow() {
        String stderr = """
                error: Individual quota reached. Please upgrade your subscription to increase your limits. Resets in 1h36m25s.
                AGY_ERROR: {"short_error":"RESOURCE_EXHAUSTED (code 429): Individual quota reached.","error_code":429}
                """;
        var cls = FailureClassifier.classify(3, "", stderr, false);
        assertThat(cls.kind()).isEqualTo(FailureKind.QUOTA_EXHAUSTED);
        assertThat(cls.cooldownSeconds()).isEqualTo(3600L + 36L * 60L + 25L);
    }

    @Test
    void parsesCodexRelativeResetOnStdoutWith429OnStderr() {
        var cls = FailureClassifier.classify(1, "Resets in 1h36m25s", "HTTP 429 Too Many Requests", false);
        assertThat(cls.kind()).isEqualTo(FailureKind.QUOTA_EXHAUSTED);
        assertThat(cls.cooldownSeconds()).isEqualTo(5785L);
    }

    @Test
    void classifiesRateLimit429WithShortRetryAfter() {
        var cls = FailureClassifier.classify(1, "", "HTTP 429 Too Many Requests. Retry after 45s", false);
        assertThat(cls.kind()).isEqualTo(FailureKind.RATE_LIMITED);
        assertThat(cls.cooldownSeconds()).isEqualTo(45L);
    }

    @Test
    void saturatesExtremeAndOverflowingRelativeResetWindows() {
        var oversized = FailureClassifier.classify(
                1, "", "HTTP 429 retry in 99999999999999999999999999999s", false);
        assertThat(oversized.kind()).isEqualTo(FailureKind.QUOTA_EXHAUSTED);
        assertThat(oversized.cooldownSeconds()).isEqualTo(14400L);

        var wrappedHours = FailureClassifier.classify(
                1, "", "HTTP 429 retry in 5124095576030432h", false);
        assertThat(wrappedHours.kind()).isEqualTo(FailureKind.QUOTA_EXHAUSTED);
        assertThat(wrappedHours.cooldownSeconds()).isEqualTo(14400L);

        for (String hint : List.of(
                "retry in 99999999999999999999999999999h",
                "retry in 99999999999999999999999999999m",
                "retry in 99999999999999999999999999999s",
                "retry in 2562047788015216h",
                "retry in 5124095576030432h",
                "retry in 307445734561825861m",
                "retry in 1m 9223372036854775807s",
                "retry in 2562047788015215h 30m 10s")) {
            assertThat(FailureClassifier.parseResetSeconds(hint)).as(hint).isEqualTo(14400L);
        }
    }

    @Test
    void preservesLeadingZeroNormalAndZeroRelativeResetSemantics() {
        assertThat(FailureClassifier.parseResetSeconds("retry in 00000000000000000000000000000045s"))
                .isEqualTo(45L);
        assertThat(FailureClassifier.parseResetSeconds("retry in 00000000000000000000000000000005s"))
                .isEqualTo(15L);
        assertThat(FailureClassifier.parseResetSeconds(
                "Resets in 000000000000000000000001h000000000000000000000036m000000000000000000000025s"))
                .isEqualTo(5785L);
        assertThat(FailureClassifier.parseResetSeconds("retry in 00000000000000000000000000000004h"))
                .isEqualTo(14400L);

        var leadingZeroNormal = FailureClassifier.classify(
                1, "", "HTTP 429 Too Many Requests. Retry after 000000000000000000000000045s", false);
        assertThat(leadingZeroNormal.kind()).isEqualTo(FailureKind.RATE_LIMITED);
        assertThat(leadingZeroNormal.cooldownSeconds()).isEqualTo(45L);

        for (String zeroHint : List.of(
                "retry in 0s",
                "retry in 0h0m0s",
                "retry in 000000000000000000000000000000s",
                "retry in 000000000000000000000000000000h000000000000000000000000000000m000000000000000000000000000000s")) {
            assertThat(FailureClassifier.parseResetSeconds(zeroHint)).as(zeroHint).isZero();
        }

        assertThat(FailureClassifier.parseResetSeconds(
                "retry in 000000000000000000000000000000s, retry in 45s")).isEqualTo(45L);

        var zeroCls = FailureClassifier.classify(
                1, "", "HTTP 429 retry in 000000000000000000000000000000s", false);
        assertThat(zeroCls.kind()).isEqualTo(FailureKind.RATE_LIMITED);
        assertThat(zeroCls.cooldownSeconds()).isEqualTo(FailureKind.RATE_LIMITED.defaultCooldownSeconds());
    }

    private static final Clock CLOCK = Clock.fixed(Instant.parse("2040-01-15T03:00:00Z"), ZoneOffset.UTC);

    @Test
    void parsesCompleteSyntheticProviderErrorWithAbsoluteReset() {
        String err = "API Error: Request rejected (429) \u00b7 You have exceeded the monthly usage quota. "
                + "It will reset at 2040-01-15 12:00:00 +0800 TEST.";
        var cls = FailureClassifier.classify(1, "", err, false, CLOCK);
        assertThat(cls.kind()).isEqualTo(FailureKind.QUOTA_EXHAUSTED);
        assertThat(cls.cooldownSeconds()).isEqualTo(3600L);
        assertThat(FailureClassifier.parseResetSeconds("retry at 2040-01-15T12:00+08:00", CLOCK))
                .isEqualTo(3600L);
        assertThat(FailureClassifier.parseResetSeconds("reset at 2040-01-15 12:00:00 Z", CLOCK))
                .isEqualTo(4L * 3600L);
    }

    @Test
    void clampsAbsoluteResetToFifteenSecondsAndFourHours() {
        assertThat(FailureClassifier.parseResetSeconds("reset at 2040-01-16 03:00:00 +0000", CLOCK))
                .isEqualTo(14400L);
        assertThat(FailureClassifier.parseResetSeconds("reset at 2040-03-15 03:00:00 +0000", CLOCK))
                .isEqualTo(14400L);
        assertThat(FailureClassifier.parseResetSeconds("reset at 2040-01-15 03:00:05 +0000", CLOCK))
                .isEqualTo(15L);
    }

    @Test
    void validAbsoluteWindowBeatsIncidentalRelativeHint() {
        assertThat(FailureClassifier.parseResetSeconds(
                "retry in 5s. Quota resets at 2040-01-15 04:00:00 +0000", CLOCK)).isEqualTo(3600L);
        assertThat(FailureClassifier.parseResetSeconds(
                "retry in 5s. Quota resets at 2040-01-16 03:00:00 +0000", CLOCK)).isEqualTo(14400L);
    }

    @Test
    void malformedAbsoluteFallsBackToRelative() {
        assertThat(FailureClassifier.parseResetSeconds(
                "retry in 90s. reset at 2040-01-15 12:00:00 +2500", CLOCK)).isEqualTo(90L);
        assertThat(FailureClassifier.parseResetSeconds(
                "retry in 90s. reset at 2039-01-15 12:00:00 +0000", CLOCK)).isEqualTo(90L);
    }

    @Test
    void unrelatedStdoutRenewalDoesNotBeatRelativeProviderDiagnostic() {
        String out = "[tool] certificate renews at 2040-01-15 04:00:00 +0000\n"
                + "cert will reset at 2040-01-15 04:30:00 +0000\n";
        String err = "Error: Request rejected (429). Rate limit hit. Retry in 90s.";
        var cls = FailureClassifier.classify(1, out, err, false, CLOCK);
        assertThat(cls.kind()).isEqualTo(FailureKind.RATE_LIMITED);
        assertThat(cls.cooldownSeconds()).isEqualTo(90L);
        var combinedOnly = FailureClassifier.classify(
                1, out + "Error: Request rejected (429). Retry in 90s.\n", "", false, CLOCK);
        assertThat(combinedOnly.cooldownSeconds()).isEqualTo(90L);
    }

    @Test
    void adjacentResetLineAfterQuotaDiagnosticIsHonoured() {
        String err = "Error: You have exceeded the usage quota.\nResets at 2040-01-15 04:00:00 +0000\n";
        var cls = FailureClassifier.classify(1, "", err, false, CLOCK);
        assertThat(cls.kind()).isEqualTo(FailureKind.QUOTA_EXHAUSTED);
        assertThat(cls.cooldownSeconds()).isEqualTo(3600L);
        var stdoutProvider = FailureClassifier.classify(1, err, "", false, CLOCK);
        assertThat(stdoutProvider.cooldownSeconds()).isEqualTo(3600L);
        String noise = "Error: quota exceeded. Retry in 5s.\nunrelated\nreset at 2040-01-15 04:00:00 +0000\n";
        assertThat(FailureClassifier.classify(1, "", noise, false, CLOCK).cooldownSeconds()).isEqualTo(15L);
    }

    @Test
    void stdoutHintIsUsedWhenStderrHasOnlyShortMarker() {
        String err = "API Error: Request rejected (429)";
        var relative = FailureClassifier.classify(
                1, "Rate limit hit. Retry in 90s.\n", err, false, CLOCK);
        assertThat(relative.kind()).isEqualTo(FailureKind.RATE_LIMITED);
        assertThat(relative.cooldownSeconds()).isEqualTo(90L);
        var absolute = FailureClassifier.classify(
                1, "Error: usage quota exceeded.\nResets at 2040-01-15 04:00:00 +0000\n", err, false, CLOCK);
        assertThat(absolute.cooldownSeconds()).isEqualTo(3600L);
    }

    @Test
    void usableStderrHintBeatsStdout() {
        String out = "Error: usage quota exceeded. Resets at 2040-01-15 05:00:00 +0000\nretry in 5s\n";
        var rel = FailureClassifier.classify(
                1, out, "Error: Request rejected (429). Retry in 90s.", false, CLOCK);
        assertThat(rel.cooldownSeconds()).isEqualTo(90L);
        var abs = FailureClassifier.classify(
                1, out, "Error: usage quota exceeded. Resets at 2040-01-15 04:00:00 +0000", false, CLOCK);
        assertThat(abs.cooldownSeconds()).isEqualTo(3600L);
    }

    @Test
    void streamsAreNeverJoinedToCreateAbsoluteProvenance() {
        long dflt = FailureKind.QUOTA_EXHAUSTED.defaultCooldownSeconds();
        // stdout diagnostic + stderr reset-only continuation
        var a = FailureClassifier.classify(
                1, "Error: usage quota exceeded.", "Resets at 2040-01-15 04:00:00 +0000\n", false, CLOCK);
        assertThat(a.kind()).isEqualTo(FailureKind.QUOTA_EXHAUSTED);
        assertThat(a.cooldownSeconds()).isEqualTo(dflt);
        // stderr diagnostic + stdout reset-only continuation
        var b = FailureClassifier.classify(
                1, "Resets at 2040-01-15 04:00:00 +0000\n", "Error: usage quota exceeded.", false, CLOCK);
        assertThat(b.cooldownSeconds()).isEqualTo(dflt);
    }

    @Test
    void briefFutureAbsoluteRateLimitsBareParenthesized429() {
        var cls = FailureClassifier.classify(
                1, "", "API Error: Request rejected (429). It will reset at 2040-01-15 03:01:00 +0000", false, CLOCK);
        assertThat(cls.kind()).isEqualTo(FailureKind.RATE_LIMITED);
        assertThat(cls.cooldownSeconds()).isEqualTo(60L);
    }

    @Test
    void rejectsMissingMalformedPastAndInvalidAbsoluteTimestamps() {
        for (String when : List.of("2040-01-15 12:00:00", "2040-01-15 12:00:00 +08", "2040-01-15 12:00:00 +08:0",
                "2040-01-15 12:00:00 +08000", "2040-01-15 12:00:00 +2500", "2040-01-15 12:00:00 Zulu",
                "2039-01-15 12:00:00 +0800", "2040-13-45 12:00:00 +0800", "2040-01-15 25:99:00 +0800")) {
            assertThat(FailureClassifier.parseResetSeconds("reset at " + when, CLOCK)).as(when).isZero();
            var cls = FailureClassifier.classify(
                    1, "", "Request rejected (429). Monthly usage quota exceeded. reset at " + when + ".", false, CLOCK);
            assertThat(cls.kind()).as(when).isEqualTo(FailureKind.QUOTA_EXHAUSTED);
            assertThat(cls.cooldownSeconds()).as(when)
                    .isEqualTo(FailureKind.QUOTA_EXHAUSTED.defaultCooldownSeconds());
        }
    }

    @Test
    void classifiesTerseParenthesizedRejection429ButNotProse() {
        var terse = FailureClassifier.classify(1, "", "API Error: Request rejected (429)", false, CLOCK);
        assertThat(terse.kind()).isEqualTo(FailureKind.RATE_LIMITED);
        var prose = FailureClassifier.classify(1, "", "Build step (429) of 500 failed; usage was normal", false, CLOCK);
        assertThat(prose.kind()).isEqualTo(FailureKind.EXECUTION_ERROR);
    }

    @Test
    void unrelatedTextWithNumber429AndAuthStaysAuthRequired() {
        Clock clock = Clock.fixed(Instant.parse("2040-01-15T03:00:00Z"), ZoneOffset.UTC);
        var cls = FailureClassifier.classify(
                1, "", "401 Unauthorized: build 429 failed, session expired. reset at 2040-01-15 12:00:00 +0800",
                false, clock);
        assertThat(cls.kind()).isEqualTo(FailureKind.AUTH_REQUIRED);
    }

    @Test
    void classifiesAuthenticationAndModelErrors() {
        var auth = FailureClassifier.classify(1, "", "Error: not logged in. Please run kiro-cli login", false);
        assertThat(auth.kind()).isEqualTo(FailureKind.AUTH_REQUIRED);

        var badModel = FailureClassifier.classify(
                1, "", "Error: The model 'deepseek-v3' is not available. InvalidModelError", false);
        assertThat(badModel.kind()).isEqualTo(FailureKind.MODEL_UNAVAILABLE);
    }

    @Test
    void classifiesCursorAuthenticationRequiredAsAuthFailure() {
        var cursor = FailureClassifier.classify(
                1,
                "",
                "Error: Authentication required. Please run 'cursor agent login' first.",
                false);
        assertThat(cursor.kind()).isEqualTo(FailureKind.AUTH_REQUIRED);

        var requiredOnly = FailureClassifier.classify(1, "", "Authentication required before continue", false);
        assertThat(requiredOnly.kind()).isEqualTo(FailureKind.AUTH_REQUIRED);

        var apiKey = FailureClassifier.classify(1, "", "cursor_api_key is not set", false);
        assertThat(apiKey.kind()).isEqualTo(FailureKind.AUTH_REQUIRED);
    }

    @Test
    void classifiesTimeoutAndNormalSuccess() {
        var timeout = FailureClassifier.classify(124, "", "", true);
        assertThat(timeout.kind()).isEqualTo(FailureKind.TIMEOUT);

        var ok = FailureClassifier.classify(0, "All tests passed.", "[tool] Completed", false);
        assertThat(ok.kind()).isEqualTo(FailureKind.NONE);
    }

    @Test
    void treatsZeroExitErrorBannerAsFailureButAllowsSilentSuccess() {
        var banner = FailureClassifier.classify(0, "Error: something went wrong", "", false);
        assertThat(banner.kind()).isEqualTo(FailureKind.EXECUTION_ERROR);

        var agy = FailureClassifier.classify(0, "AGY_ERROR: {\"error_code\":500}", "", false);
        assertThat(agy.kind()).isEqualTo(FailureKind.EXECUTION_ERROR);

        var silent = FailureClassifier.classify(0, "", "", false);
        assertThat(silent.kind()).isEqualTo(FailureKind.NONE);
    }

    @Test
    void classifiesUnsupportedReasoningEffortAndAllowsSuccessfulProse() {
        for (String stderr : List.of(
                "Model tiny does not support effort",
                "Unsupported effort: high",
                "effort 'high' is not supported for this model",
                "Unsupported value: 'reasoning.effort' does not support 'high' with this model",
                "invalid value 'ultra' for '--effort'",
                "model tiny does not support reasoning effort high",
                "reasoning_effort is invalid")) {
            var unsupported = FailureClassifier.classify(1, "", stderr, false);
            assertThat(unsupported.kind())
                    .as(stderr)
                    .isEqualTo(FailureKind.MODEL_UNAVAILABLE);
        }

        var prose = FailureClassifier.classify(
                0,
                "Note: model tiny does not support reasoning effort high in older builds.",
                "",
                false);
        assertThat(prose.kind()).isEqualTo(FailureKind.NONE);

        var genericFailure = FailureClassifier.classify(
                1,
                "",
                "Build failed despite best effort to compile module",
                false);
        assertThat(genericFailure.kind()).isEqualTo(FailureKind.EXECUTION_ERROR);
    }
}

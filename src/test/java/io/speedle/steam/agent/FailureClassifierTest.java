package io.speedle.steam.agent;

import static org.assertj.core.api.Assertions.assertThat;

import io.speedle.steam.model.FailureKind;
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
    void classifiesRateLimit429WithShortRetryAfter() {
        var cls = FailureClassifier.classify(1, "", "HTTP 429 Too Many Requests. Retry after 45s", false);
        assertThat(cls.kind()).isEqualTo(FailureKind.RATE_LIMITED);
        assertThat(cls.cooldownSeconds()).isEqualTo(45L);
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

package io.speedle.steam.orchestrator;

import static org.assertj.core.api.Assertions.assertThat;

import io.speedle.steam.model.WorkerReport;
import org.junit.jupiter.api.Test;

class StuckLoopDetectorTest {
    @Test
    void offersGuidanceOnSecondIdenticalSignatureThenEscalates() {
        StuckLoopDetector detector = new StuckLoopDetector();

        assertThat(detector.evaluate("Missing null check on line 12"))
                .isEqualTo(StuckLoopDetector.Action.CONTINUE);
        assertThat(detector.evaluate("missing  NULL   check on line 99"))
                .isEqualTo(StuckLoopDetector.Action.OFFER_GUIDANCE);

        detector.markGuidanceIssued();
        assertThat(detector.evaluate("Missing null check on line 3"))
                .isEqualTo(StuckLoopDetector.Action.ESCALATE);
    }

    @Test
    void resetsWhenFeedbackChanges() {
        StuckLoopDetector detector = new StuckLoopDetector();
        assertThat(detector.evaluate("Fix NPE in parse"))
                .isEqualTo(StuckLoopDetector.Action.CONTINUE);
        assertThat(detector.evaluate("Fix NPE in parse"))
                .isEqualTo(StuckLoopDetector.Action.OFFER_GUIDANCE);
        detector.markGuidanceIssued();

        assertThat(detector.evaluate("Add missing import"))
                .isEqualTo(StuckLoopDetector.Action.CONTINUE);
        assertThat(detector.guidanceIssued()).isFalse();
        assertThat(detector.consecutiveCount()).isEqualTo(1);
        assertThat(detector.evaluate("Add missing import"))
                .isEqualTo(StuckLoopDetector.Action.OFFER_GUIDANCE);
    }

    @Test
    void normalizesWhitespaceCaseNumbersAndShas() {
        String a = StuckLoopDetector.normalize("Error at abcdef1234567 count=12");
        String b = StuckLoopDetector.normalize("ERROR   AT   ABCDEF9999999 COUNT=44");
        assertThat(a).isEqualTo(b);
        assertThat(a).contains("<id>").contains("<n>");
    }

    @Test
    void normalizesFullUuidAsSingleTokenBeforeGenericHex() {
        String withUuid = StuckLoopDetector.normalize(
                "failed job 550e8400-e29b-41d4-a716-446655440000 again");
        assertThat(withUuid).isEqualTo("failed job <id> again");
        assertThat(withUuid).doesNotContain("e29b").doesNotContain("a716");

        String a = StuckLoopDetector.normalize("trace 550e8400-e29b-41d4-a716-446655440000");
        String b = StuckLoopDetector.normalize("TRACE 11111111-2222-3333-4444-555555555555");
        assertThat(a).isEqualTo(b);
    }

    @Test
    void blankFeedbackDoesNotAdvanceLoop() {
        StuckLoopDetector detector = new StuckLoopDetector();
        assertThat(detector.evaluate("   ")).isEqualTo(StuckLoopDetector.Action.CONTINUE);
        assertThat(detector.evaluate(null)).isEqualTo(StuckLoopDetector.Action.CONTINUE);
        assertThat(detector.consecutiveCount()).isZero();
    }

    @Test
    void evaluateUsesBoundedBodySignatureForHugeReports() {
        String body = "z".repeat(WorkerReport.MAX_PROMPT_BODY_CHARS + 900);
        String bounded = "BLOCKED: oom\n" + WorkerReport.boundForPrompt(body);
        StuckLoopDetector detector = new StuckLoopDetector();
        assertThat(detector.evaluate(bounded)).isEqualTo(StuckLoopDetector.Action.CONTINUE);
        assertThat(detector.evaluate(bounded)).isEqualTo(StuckLoopDetector.Action.OFFER_GUIDANCE);
        detector.markGuidanceIssued();
        assertThat(detector.evaluate(bounded)).isEqualTo(StuckLoopDetector.Action.ESCALATE);
        assertThat(detector.lastSignature().length())
                .isLessThanOrEqualTo(WorkerReport.MAX_PROMPT_BODY_CHARS + 120);
    }
}

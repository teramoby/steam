package io.speedle.steam.orchestrator;

import static org.assertj.core.api.Assertions.assertThat;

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
    void blankFeedbackDoesNotAdvanceLoop() {
        StuckLoopDetector detector = new StuckLoopDetector();
        assertThat(detector.evaluate("   ")).isEqualTo(StuckLoopDetector.Action.CONTINUE);
        assertThat(detector.evaluate(null)).isEqualTo(StuckLoopDetector.Action.CONTINUE);
        assertThat(detector.consecutiveCount()).isZero();
    }
}

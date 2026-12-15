package io.speedle.steam.orchestrator;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import org.junit.jupiter.api.Test;

class InteractiveBudgetTest {
    private static final Duration ONE_YEAR = Duration.ofSeconds(365L * 24 * 3600);

    @Test
    void defaultIsTwiceStepTimeout() {
        assertThat(OrchestratorEngine.interactiveBudget(Duration.ofSeconds(30), null))
                .isEqualTo(Duration.ofSeconds(60));
        assertThat(OrchestratorEngine.interactiveBudget(Duration.ofSeconds(30), "  "))
                .isEqualTo(Duration.ofSeconds(60));
    }

    @Test
    void nullStepTimeoutWithoutOverrideMeansNoBudget() {
        assertThat(OrchestratorEngine.interactiveBudget(null, null)).isNull();
    }

    @Test
    void validOverrideWins() {
        assertThat(OrchestratorEngine.interactiveBudget(Duration.ofSeconds(30), " 45 "))
                .isEqualTo(Duration.ofSeconds(45));
        assertThat(OrchestratorEngine.interactiveBudget(null, "45")).isEqualTo(Duration.ofSeconds(45));
    }

    @Test
    void invalidOrNonPositiveOverrideFallsBackToDefault() {
        for (String raw : new String[] {"abc", "0", "-5", "1.5", "99999999999999999999"}) {
            assertThat(OrchestratorEngine.interactiveBudget(Duration.ofSeconds(30), raw))
                    .as(raw).isEqualTo(Duration.ofSeconds(60));
        }
    }

    @Test
    void excessiveOverrideIsClampedToOneYear() {
        assertThat(OrchestratorEngine.interactiveBudget(Duration.ofSeconds(30), Long.toString(Long.MAX_VALUE)))
                .isEqualTo(ONE_YEAR);
    }

    @Test
    void hugeStepTimeoutSaturatesWithoutArithmeticException() {
        assertThat(OrchestratorEngine.interactiveBudget(Duration.ofSeconds(Long.MAX_VALUE), null))
                .isEqualTo(ONE_YEAR);
        assertThat(OrchestratorEngine.interactiveBudget(Duration.ofSeconds(Long.MAX_VALUE / 2 + 1), ""))
                .isEqualTo(ONE_YEAR);
        assertThat(OrchestratorEngine.interactiveBudget(ONE_YEAR, null)).isEqualTo(ONE_YEAR);
    }
}

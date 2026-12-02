package io.speedle.steam.model;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

class ReviewVerdictTest {
    @Test
    void acceptsExplicitApproveAndRevise() {
        ReviewVerdict a = ReviewVerdict.parseStrict("{\"decision\":\"approve\",\"summary\":\"ok\",\"issues\":[]}");
        assertThat(a.isApproved()).isTrue();
        ReviewVerdict r = ReviewVerdict.parseStrict("{\"decision\":\"REVISE\",\"summary\":\"bad\",\"issues\":[\"fix x\"]}");
        assertThat(r.isApproved()).isFalse();
        assertThat(r.issues()).containsExactly("fix x");
    }

    @Test
    void rejectsInvalidReplies() {
        String[] bad = {
            null, "", "not approved",
            "Example: {\"decision\":\"APPROVE\",\"summary\":\"ok\"}",
            "```json\n{\"decision\":\"APPROVE\"}\n```",
            "{\"decision\":\"APPROVE\"} trailing",
            "{\"decision\":\"APPROVE\"}{\"decision\":\"REVISE\",\"summary\":\"x\"}",
            "{\"decision\":\"REVISE\",\"decision\":\"APPROVE\"}",
            "{\"decision\":\"REVISE\",\"\\u0064ecision\":\"APPROVE\"}",
            "{\"decision\":\"APPROVE\",\"issues\":[\"real bug\"]}",
            "{\"decision\":\"APPROVE\",\"issues\":\"bug\"}",
            "{\"decision\":\"APPROVE\",\"summary\":5}",
            "{\"decision\":\"APPROVE\",\"issues\":[1]}",
            "{\"decision\":true}", "{\"decision\":\"MAYBE\"}", "{\"summary\":\"ok\"}",
            "{\"decision\":\"REVISE\"}", "[]"
        };
        for (String b : bad) {
            assertThatThrownBy(() -> ReviewVerdict.parseStrict(b)).as(String.valueOf(b))
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }
}

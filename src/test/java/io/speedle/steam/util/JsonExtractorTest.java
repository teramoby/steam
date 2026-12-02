package io.speedle.steam.util;

import static org.assertj.core.api.Assertions.assertThat;

import io.speedle.steam.model.ReviewVerdict;
import io.speedle.steam.model.TaskPlan;
import java.util.Set;
import org.junit.jupiter.api.Test;

class JsonExtractorTest {

    @Test
    void extractsFencedAndProseWrappedObjectsSafely() {
        String output = """
                I inspected the repository diff and verified all edge cases (including braces like {x: 1} in comments).

                ```json
                {
                  "decision": "APPROVE",
                  "summary": "实现完整且通过边界校验",
                  "issues": []
                }
                ```
                Done!
                """;
        var verdict = JsonExtractor.extractObject(output, ReviewVerdict.class, Set.of("decision", "summary"));
        assertThat(verdict).isPresent();
        assertThat(verdict.get().isApproved()).isTrue();
        assertThat(verdict.get().summary()).contains("实现完整");
    }

    @Test
    void extractsInlinePlanJsonWithoutFences() {
        String raw = "Here is the execution plan: {\"mode\":\"EXECUTE\",\"summary\":\"Add cache\",\"tasks\":[{\"id\":\"t1\",\"title\":\"Build LRU\",\"description\":\"Implement LRU\",\"acceptance\":\"Tests pass\"}]} Hope that helps.";
        var plan = JsonExtractor.extractObject(raw, TaskPlan.class, Set.of("mode", "tasks"));
        assertThat(plan).isPresent();
        assertThat(plan.get().mode()).isEqualTo(TaskPlan.PlanMode.EXECUTE);
        assertThat(plan.get().tasks()).hasSize(1);
        assertThat(plan.get().tasks().getFirst().id()).isEqualTo("t1");
    }
}

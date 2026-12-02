package io.speedle.steam.agent;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.speedle.steam.model.CoordinatorTurn.Action;
import java.io.IOException;
import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class IntakeTerminalSafetyTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final URI ENDPOINT = URI.create("https://example.test/c");

    @Test
    void extractorRendersControlsVisiblyEvenWhenEscapesAreSplit() {
        String json = "{\"reply\":\"a\\u001b[0m b\\u202e c \\u4e2d\\u6587 \\ud83d\\ude00 \\u0007\\n\\t\"}";
        String expected = "a\\u{1B}[0m b\\u{202E} c 中文 😀 \\u{7}\n\t";
        for (int size : new int[] {1, 2, 3, 5, json.length()}) {
            ReplyStreamExtractor extractor = new ReplyStreamExtractor();
            StringBuilder out = new StringBuilder();
            for (int i = 0; i < json.length(); i += size) {
                out.append(extractor.accept(json.substring(i, Math.min(json.length(), i + size))));
            }
            assertThat(out.toString()).as("fragment size %d", size).isEqualTo(expected);
        }
    }

    @Test
    void bufferedReplyIsDisplaySafeAndBenignTextIsUnchanged() {
        String content = "{\"action\":\"CHAT\",\"reply\":\"x\\u001b[2Jy \\u2067z\",\"planGoal\":null}";
        var turn = new IntakeAgent(client(List.of(plain(content)))).converse("hi");
        assertThat(turn.reply()).isEqualTo("x\\u{1B}[2Jy \\u{2067}z");

        String benign = "{\"action\":\"PLAN\",\"reply\":\"好的 😀\",\"planGoal\":\"修复 #24\\n第二行\\t缩进\"}";
        var plan = new IntakeAgent(client(List.of(plain(benign)))).converse("go");
        assertThat(plan.shouldPlan()).isTrue();
        assertThat(plan.reply()).isEqualTo("好的 😀");
        assertThat(plan.planGoal()).isEqualTo("修复 #24\n第二行\t缩进");
    }

    @Test
    void unsafePlanGoalIsRejectedBuffered() {
        for (String goal : new String[] {"Do it\\u001b[31m", "Do \\u202e it", "Do \\u2066it", "a\\rb", "a\\u0085b"}) {
            String bad = "{\"action\":\"PLAN\",\"reply\":\"ok\",\"planGoal\":\"" + goal + "\"}";
            var turn = new IntakeAgent(client(List.of(plain(bad), plain(bad)))).converse("go");
            assertThat(turn.succeeded()).isFalse();
            assertThat(turn.shouldPlan()).isFalse();
            assertThat(turn.planGoal()).isNull();
        }
    }

    @Test
    void benignCorrectionAfterUnsafeGoalIsAcceptedAndStreamMatchesFinalReply() {
        String bad = "{\"action\":\"PLAN\",\"reply\":\"Go \\u202e now\",\"planGoal\":\"Do \\u001b it\"}";
        String good = "{\"action\":\"PLAN\",\"reply\":\"Go \\u202e now\",\"planGoal\":\"Do it\"}";
        List<String> deltas = new ArrayList<>();

        var turn = new IntakeAgent(client(List.of(sse(bad, 3), sse(good, 4)))).converse("go", List.of(), deltas::add);

        assertThat(turn.action()).isEqualTo(Action.PLAN);
        assertThat(turn.planGoal()).isEqualTo("Do it");
        assertThat(turn.reply()).isEqualTo("Go \\u{202E} now");
        assertThat(String.join("", deltas)).isEqualTo(turn.reply());
    }

    @Test
    void unsafeGoalIsRejectedWhenStreamingAndStillUnsafeAfterCorrection() {
        String bad = "{\"action\":\"PLAN\",\"reply\":\"Go\",\"planGoal\":\"Do \\u202e it\"}";
        List<String> deltas = new ArrayList<>();

        var turn = new IntakeAgent(client(List.of(sse(bad, 2), sse(bad, 5)))).converse("go", List.of(), deltas::add);

        assertThat(turn.shouldPlan()).isFalse();
        assertThat(turn.planGoal()).isNull();
        assertThat(String.join("", deltas)).isEqualTo("Go");
    }

    private static DeepSeekClient client(List<String> bodies) {
        AtomicInteger calls = new AtomicInteger();
        return new DeepSeekClient("test-key", ENDPOINT, "m", request ->
                new DeepSeekClient.Response(200, bodies.get(Math.min(calls.getAndIncrement(), bodies.size() - 1))));
    }

    private static String plain(String content) {
        try {
            return JSON.writeValueAsString(Map.of("choices", List.of(Map.of("finish_reason", "stop",
                    "message", Map.of("role", "assistant", "content", content)))));
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String sse(String content, int size) {
        try {
            StringBuilder body = new StringBuilder();
            for (int i = 0; i < content.length(); i += size) {
                String piece = content.substring(i, Math.min(content.length(), i + size));
                body.append("data: ").append(JSON.writeValueAsString(
                        Map.of("choices", List.of(Map.of("delta", Map.of("content", piece)))))).append("\n\n");
            }
            return body.append("data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"stop\"}]}\n\n")
                    .append("data: [DONE]\n\n").toString();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }
}

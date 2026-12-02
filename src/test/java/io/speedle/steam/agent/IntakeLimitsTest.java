package io.speedle.steam.agent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.speedle.steam.agent.DeepSeekClient.Message;
import io.speedle.steam.agent.DeepSeekClient.Response;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpRequest;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Flow;
import org.junit.jupiter.api.Test;

class IntakeLimitsTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final URI ENDPOINT = URI.create("https://example.test/chat/completions");
    private static final String CHAT = "{\"action\":\"CHAT\",\"reply\":\"ok\",\"planGoal\":null}";

    private static DeepSeekClient sse(String body) {
        return new DeepSeekClient("test-key", ENDPOINT, "test-model", request -> new Response(200, body));
    }

    private static int chars(List<Message> messages) {
        return messages.stream().skip(1).mapToInt(m -> m.content().length()).sum();
    }

    @Test
    void rejectsAnEventBuiltFromManyShortDataLines() {
        String line = "data: " + "a".repeat(1000) + "\n";
        String body = line.repeat(1100);
        assertThatThrownBy(() -> sse(body).streamJson(List.of(), fragment -> {}))
                .isInstanceOf(IOException.class).hasMessageContaining("too large");
    }

    @Test
    void rejectsEndlessHeartbeatsAndEventsWithoutContent() {
        String heartbeats = ":\n".repeat(2_300_000);
        assertThatThrownBy(() -> sse(heartbeats).streamJson(List.of(), fragment -> {}))
                .isInstanceOf(IOException.class).hasMessageContaining("oversized");
        String empty = "data: {\"choices\":[{\"delta\":{}}]}\n\n".repeat(150_000);
        assertThatThrownBy(() -> sse(empty).streamJson(List.of(), fragment -> {}))
                .isInstanceOf(IOException.class).hasMessageContaining("oversized");
    }

    @Test
    void acceptsShortRepliesWithKeepalives() throws Exception {
        String body = ": keepalive\n\n"
                + "data: {\"choices\":[{\"delta\":{\"role\":\"assistant\"}}]}\n\n"
                + ": keepalive\n\n"
                + "data: {\"choices\":[{\"delta\":{\"content\":\"hi\"}}]}\n\n"
                + "data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"stop\"}]}\n\n"
                + "data: [DONE]\n\n";
        List<String> deltas = new ArrayList<>();
        assertThat(sse(body).streamJson(List.of(), deltas::add)).isEqualTo("hi");
        assertThat(deltas).containsExactly("hi");
    }

    @Test
    void emptyOrNonObjectCompletionsAreRecoverableErrors() {
        for (String body : new String[] {null, "", "  ", "null", "[]", "42", "\"text\""}) {
            DeepSeekClient client = new DeepSeekClient("test-key", ENDPOINT, "m", request -> new Response(200, body));
            assertThatThrownBy(() -> client.completeJson(List.of())).isInstanceOf(IOException.class);
        }
        IntakeAgent agent = new IntakeAgent(
                new DeepSeekClient("test-key", ENDPOINT, "m", request -> new Response(200, "null")));
        var turn = agent.converse("hello");
        assertThat(turn.succeeded()).isFalse();
    }

    @Test
    void boundedKeepsSystemNewestTurnsAndLatestQuestion() {
        List<Message> messages = new ArrayList<>();
        messages.add(new Message("system", "system and docs " + "d".repeat(50_000)));
        for (int i = 0; i < 20; i++) {
            messages.add(new Message("user", "q" + i + "x".repeat(3000)));
            messages.add(new Message("assistant", "a" + i + "y".repeat(3000)));
        }
        messages.add(new Message("user", "latest"));

        List<Message> result = IntakeAgent.bounded(messages);

        assertThat(result.getFirst()).isEqualTo(messages.getFirst());
        assertThat(result.getLast()).isEqualTo(new Message("user", "latest"));
        assertThat(chars(result) - "latest".length()).isLessThanOrEqualTo(IntakeAgent.MAX_HISTORY_CHARS);
        assertThat(result.stream().filter(m -> m.role().equals("system"))).hasSize(1);
        assertThat(result.get(1).role()).isEqualTo("user");
        assertThat(result.get(result.size() - 2).content()).startsWith("a19");
        assertThat(result.size()).isLessThan(messages.size());
    }

    @Test
    void boundedLeavesSmallConversationsUntouched() {
        List<Message> messages = List.of(new Message("system", "s"), new Message("user", "q"),
                new Message("assistant", "a"), new Message("user", "q2"));
        assertThat(IntakeAgent.bounded(messages)).isEqualTo(messages);
    }

    @Test
    void boundedKeepsAnOversizedLatestMessageUnchanged() {
        String question = "a".repeat(IntakeAgent.MAX_HISTORY_CHARS * 2) + "\uD83D\uDE00"
                + " Do not execute anything; only answer.";
        Message latest = new Message("user", question);
        List<Message> result = IntakeAgent.bounded(List.of(new Message("system", "s"),
                new Message("user", "old"), new Message("assistant", "older"), latest));

        assertThat(result.getLast()).isEqualTo(latest);
        assertThat(result).hasSize(4);
    }

    @Test
    void boundedDropsWholePairsWhenHistoryIsTooLarge() {
        String big = "b".repeat(IntakeAgent.MAX_HISTORY_CHARS);
        List<Message> result = IntakeAgent.bounded(List.of(new Message("system", "s"),
                new Message("user", "q1"), new Message("assistant", "a1"),
                new Message("user", big), new Message("assistant", "a2"),
                new Message("user", "latest")));

        assertThat(result).containsExactly(new Message("system", "s"), new Message("user", "latest"));
    }

    @Test
    void finalNoExecuteConditionReachesTheProviderUnchangedForLongMessages() throws Exception {
        List<HttpRequest> requests = new ArrayList<>();
        IntakeAgent agent = new IntakeAgent(new DeepSeekClient("test-key", ENDPOINT, "m", request -> {
            requests.add(request);
            return new Response(200, JSON.writeValueAsString(JSON.createObjectNode()
                    .set("choices", JSON.createArrayNode().add(JSON.createObjectNode()
                            .put("finish_reason", "stop")
                            .set("message", JSON.createObjectNode().put("content", CHAT))))));
        }), "local docs");
        String message = "Implement issue 22. " + "detail ".repeat(8000)
                + "FINAL CONDITION: do NOT execute or start any work; only discuss.";
        assertThat(message.length()).isGreaterThan(IntakeAgent.MAX_HISTORY_CHARS);

        assertThat(agent.converse("earlier question " + "z".repeat(5000)).succeeded()).isTrue();
        assertThat(agent.converse(message).succeeded()).isTrue();

        JsonNode messages = body(requests.getLast()).path("messages");
        assertThat(messages.get(messages.size() - 1).path("content").asText()).isEqualTo(message);
        assertThat(messages.get(0).path("content").asText()).contains("local docs");
    }

    @Test
    void requestsStayWithinTheHistoryBudgetAcrossManyTurns() throws Exception {
        List<HttpRequest> requests = new ArrayList<>();
        IntakeAgent agent = new IntakeAgent(new DeepSeekClient("test-key", ENDPOINT, "m", request -> {
            requests.add(request);
            return new Response(200, JSON.writeValueAsString(JSON.createObjectNode()
                    .set("choices", JSON.createArrayNode().add(JSON.createObjectNode()
                            .put("finish_reason", "stop")
                            .set("message", JSON.createObjectNode().put("content", CHAT))))));
        }), "local docs");

        for (int i = 0; i < 12; i++) {
            assertThat(agent.converse("question " + i + " " + "z".repeat(5000)).succeeded()).isTrue();
        }

        JsonNode messages = body(requests.getLast()).path("messages");
        int total = 0;
        for (int i = 1; i < messages.size() - 1; i++) {
            total += messages.get(i).path("content").asText().length();
        }
        assertThat(total).isLessThanOrEqualTo(IntakeAgent.MAX_HISTORY_CHARS);
        assertThat(messages.size() % 2).isEqualTo(0);
        assertThat(messages.get(0).path("content").asText()).contains("local docs");
        assertThat(messages.get(messages.size() - 1).path("content").asText()).startsWith("question 11 ");
        assertThat(messages.size()).isLessThan(24);
    }

    private static JsonNode body(HttpRequest request) throws IOException {
        var publisher = request.bodyPublisher().orElseThrow();
        StringBuilder text = new StringBuilder();
        publisher.subscribe(new Flow.Subscriber<ByteBuffer>() {
            @Override
            public void onSubscribe(Flow.Subscription subscription) {
                subscription.request(Long.MAX_VALUE);
            }

            @Override
            public void onNext(ByteBuffer item) {
                text.append(StandardCharsets.UTF_8.decode(item));
            }

            @Override
            public void onError(Throwable throwable) {}

            @Override
            public void onComplete() {}
        });
        return JSON.readTree(text.toString());
    }
}

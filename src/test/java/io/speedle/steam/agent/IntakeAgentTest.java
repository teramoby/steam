package io.speedle.steam.agent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.speedle.steam.model.CoordinatorTurn.Action;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse.BodySubscribers;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

class IntakeAgentTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final URI ENDPOINT = URI.create("https://example.test/chat/completions");
    private static final String CHAT = """
            {"action":"CHAT","reply":"A retry limit would help.","planGoal":null}
            """;
    private static final String PLAN = """
            {"action":"PLAN","reply":"Ready to plan.","planGoal":"Fix issue #42 by adding a retry limit."}
            """;

    @Test
    void sendsChatHistoryAndReturnsAPlanWithTheIssueContext() throws Exception {
        List<HttpRequest> requests = new ArrayList<>();
        IntakeAgent agent = new IntakeAgent(client(request -> {
            requests.add(request);
            return completion("stop", requests.size() == 1 ? CHAT : PLAN);
        }));

        var chat = agent.converse("How should we fix issue #42?");
        assertThat(chat.succeeded()).isTrue();
        assertThat(chat.action()).isEqualTo(Action.CHAT);
        assertThat(chat.reply()).isEqualTo("A retry limit would help.");
        assertThat(chat.shouldPlan()).isFalse();

        var plan = agent.converse("Go ahead with that fix.");
        assertThat(plan.shouldPlan()).isTrue();
        assertThat(plan.agentId()).isEqualTo("deepseek");
        assertThat(plan.planGoal()).isEqualTo("Fix issue #42 by adding a retry limit.");

        HttpRequest first = requests.getFirst();
        assertThat(first.uri()).isEqualTo(ENDPOINT);
        assertThat(first.method()).isEqualTo("POST");
        assertThat(first.headers().firstValue("Authorization")).contains("Bearer test-key");
        assertThat(first.headers().firstValue("Content-Type")).contains("application/json");

        JsonNode firstBody = body(first);
        assertThat(firstBody.path("model").asText()).isEqualTo("test-model");
        assertThat(firstBody.at("/response_format/type").asText()).isEqualTo("json_object");
        assertThat(firstBody.at("/thinking/type").asText()).isEqualTo("disabled");
        JsonNode firstMessages = firstBody.path("messages");
        assertThat(firstMessages).hasSize(2);
        assertThat(firstMessages.at("/0/role").asText()).isEqualTo("system");
        assertThat(firstMessages.get(1)).isEqualTo(message("user", "How should we fix issue #42?"));

        JsonNode followUp = body(requests.getLast()).path("messages");
        assertThat(followUp).containsExactly(firstMessages.get(0), firstMessages.get(1),
                message("assistant", CHAT.strip()), message("user", "Go ahead with that fix."));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "not JSON",
            "{\"action\":\"PLAN\",\"reply\":\"Ready\",\"planGoal\":null}",
            "{\"action\":\"PLAN\",\"reply\":\"Ready\",\"planGoal\":42}",
            "{\"action\":\"RUN\",\"reply\":\"Ready\",\"planGoal\":\"Fix issue #42\"}",
            "{\"action\":\"CHAT\",\"action\":\"PLAN\",\"reply\":\"Ready\",\"planGoal\":\"Fix issue #42\"}",
            "{\"action\":\"PLAN\",\"reply\":\"Ready\",\"planGoal\":\"Fix issue #42\"} {}"
    })
    void rejectsInvalidIntentResponses(String content) {
        IntakeAgent agent = new IntakeAgent(client(request -> completion("stop", content)));

        var turn = agent.converse("Fix issue #42.");

        assertThat(turn.succeeded()).isFalse();
        assertThat(turn.shouldPlan()).isFalse();
        assertThat(turn.reply()).contains("invalid intake response");
    }

    private static final String REPORTED_INPUT = "如果一个worker 反复多次调用出错，降低优先级，优先调用其他worker， "
            + "现在我们优先用 kiro-cli 和 cursor-agent";

    @ParameterizedTest
    @ValueSource(strings = {
            "{\"action\":\"CHAT\",\"reply\":\"可以先讨论方案。\"}",
            "{\"action\":\"CHAT\",\"reply\":\"可以先讨论方案。\",\"planGoal\":null}",
            "{\"action\":\"CHAT\",\"reply\":\"可以先讨论方案。\",\"planGoal\":\"  \"}",
            "  {\"action\":\" chat \",\"reply\":\"可以先讨论方案。\",\"planGoal\":null}\n",
            "```json\n{\"action\":\"CHAT\",\"reply\":\"可以先讨论方案。\"}\n```",
            "```\n{\"action\":\"Chat\",\"reply\":\"可以先讨论方案。\",\"planGoal\":\"\"}\n```\n"
    })
    void acceptsUnambiguousChatPayloadsWithoutACorrection(String content) throws Exception {
        List<HttpRequest> requests = new ArrayList<>();
        IntakeAgent agent = new IntakeAgent(client(request -> {
            requests.add(request);
            return completion("stop", content);
        }));

        var turn = agent.converse(REPORTED_INPUT);

        assertThat(turn.succeeded()).isTrue();
        assertThat(turn.action()).isEqualTo(Action.CHAT);
        assertThat(turn.shouldPlan()).isFalse();
        assertThat(turn.reply()).isEqualTo("可以先讨论方案。");
        assertThat(requests).hasSize(1);

        agent.converse("继续");
        assertThat(body(requests.getLast()).path("messages").get(2)).isEqualTo(message("assistant",
                "{\"action\":\"CHAT\",\"reply\":\"可以先讨论方案。\",\"planGoal\":null}"));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "好的，我来规划。",
            "Sure: {\"action\":\"PLAN\",\"reply\":\"ok\",\"planGoal\":\"do it\"}",
            "```json\n{\"action\":\"CHAT\",\"reply\":\"a\"}\n```\n```json\n{\"action\":\"PLAN\",\"reply\":\"b\","
                    + "\"planGoal\":\"c\"}\n```",
            "{\"action\":\"CHAT\",\"reply\":\"ok\",\"planGoal\":\"do the work\"}",
            "{\"action\":\"PLAN\",\"reply\":\"ok\"}",
            "{\"action\":\"PLAN\",\"reply\":\"ok\",\"planGoal\":\"  \"}"
    })
    void neverTurnsMalformedOrAmbiguousOutputIntoAPlanAndOffersRunInChinese(String content) throws Exception {
        List<HttpRequest> requests = new ArrayList<>();
        IntakeAgent agent = new IntakeAgent(client(request -> {
            requests.add(request);
            return completion("stop", content);
        }));

        var turn = agent.converse(REPORTED_INPUT);

        assertThat(turn.succeeded()).isFalse();
        assertThat(turn.shouldPlan()).isFalse();
        assertThat(requests).hasSize(2);
        assertThat(turn.reply()).isEqualTo(
                "没能读懂 DeepSeek 返回的任务指令。可以重新发送；要直接进入规划，请用 /run <目标>。")
                .doesNotContain("test-key", "choices", "invalid intake response");
    }

    @Test
    void fallbackUsesEnglishAndOffersRunForEnglishInput() {
        IntakeAgent agent = new IntakeAgent(client(request -> completion("stop", "oops")));

        var turn = agent.converse("Lower the priority of failing workers.");

        assertThat(turn.succeeded()).isFalse();
        assertThat(turn.reply()).contains("invalid intake response").contains("/run <goal>");
    }

    @Test
    void sendsOneCorrectionRequestAndCommitsOnlyTheCanonicalReply() throws Exception {
        List<HttpRequest> requests = new ArrayList<>();
        IntakeAgent agent = new IntakeAgent(client(request -> {
            requests.add(request);
            return switch (requests.size()) {
                case 1 -> completion("stop", "{\"answer\":\"先讨论方案\"}");
                case 2 -> completion("stop", "{\"action\":\"CHAT\",\"reply\":\"先讨论方案。\",\"planGoal\":null}");
                default -> completion("stop", CHAT);
            };
        }));

        var turn = agent.converse(REPORTED_INPUT);

        assertThat(turn.succeeded()).isTrue();
        assertThat(turn.shouldPlan()).isFalse();
        assertThat(requests).hasSize(2);
        JsonNode first = body(requests.getFirst()).path("messages");
        JsonNode correction = body(requests.get(1)).path("messages");
        assertThat(correction).hasSize(2);
        assertThat(correction.get(1)).isEqualTo(message("user", REPORTED_INPUT));
        String reminded = correction.at("/0/content").asText();
        assertThat(correction.at("/0/role").asText()).isEqualTo("system");
        assertThat(reminded).startsWith(first.at("/0/content").asText() + "\n\n")
                .contains("SCHEMA REMINDER").doesNotContain("先讨论方案", "{\"answer\"");

        assertThat(agent.converse("继续").succeeded()).isTrue();
        JsonNode next = body(requests.getLast()).path("messages");
        assertThat(next).hasSize(4);
        assertThat(next.get(1)).isEqualTo(message("user", REPORTED_INPUT));
        assertThat(next.get(2)).isEqualTo(message("assistant",
                "{\"action\":\"CHAT\",\"reply\":\"先讨论方案。\",\"planGoal\":null}"));
        assertThat(next.get(3)).isEqualTo(message("user", "继续"));
    }

    @Test
    void correctionKeepsPriorHistoryAndPutsTheReminderAfterTheDocumentation() throws Exception {
        List<HttpRequest> requests = new ArrayList<>();
        IntakeAgent agent = new IntakeAgent(client(request -> {
            requests.add(request);
            return switch (requests.size()) {
                case 1 -> completion("stop", CHAT);
                case 2 -> completion("stop", "not json at all");
                default -> completion("stop", CHAT);
            };
        }), "Steam creates isolated worktrees.");

        assertThat(agent.converse("What is steam?").succeeded()).isTrue();
        assertThat(agent.converse(REPORTED_INPUT).succeeded()).isTrue();

        assertThat(requests).hasSize(3);
        JsonNode attempt = body(requests.get(1)).path("messages");
        JsonNode correction = body(requests.get(2)).path("messages");
        assertThat(correction).hasSize(4);
        assertThat(correction.get(1)).isEqualTo(attempt.get(1));
        assertThat(correction.get(2)).isEqualTo(attempt.get(2));
        assertThat(correction.get(3)).isEqualTo(message("user", REPORTED_INPUT));
        assertThat(correction.at("/0/content").asText())
                .startsWith(attempt.at("/0/content").asText() + "\n\nSCHEMA REMINDER")
                .endsWith("clear request to start work.")
                .doesNotContain("not json at all");
        assertThat(correction.at("/0/content").asText().split("Steam creates isolated worktrees", -1))
                .hasSize(2);
    }

    @Test
    void failedCorrectionLeavesHistoryUntouched() throws Exception {
        List<HttpRequest> requests = new ArrayList<>();
        IntakeAgent agent = new IntakeAgent(client(request -> {
            requests.add(request);
            return requests.size() <= 2 ? completion("stop", "nope") : completion("stop", CHAT);
        }));

        assertThat(agent.converse(REPORTED_INPUT).succeeded()).isFalse();
        assertThat(agent.converse("再试一次").succeeded()).isTrue();

        JsonNode messages = body(requests.getLast()).path("messages");
        assertThat(messages).hasSize(2);
        assertThat(messages.get(1)).isEqualTo(message("user", "再试一次"));
    }

    @Test
    void doesNotCorrectAfterTransportFailures() {
        List<HttpRequest> requests = new ArrayList<>();
        for (int status : new int[] {401, 403, 429, 500}) {
            requests.clear();
            IntakeAgent agent = new IntakeAgent(client(request -> {
                requests.add(request);
                return new DeepSeekClient.Response(status, "secret upstream details test-key");
            }));

            var turn = agent.converse(REPORTED_INPUT);

            assertThat(turn.succeeded()).isFalse();
            assertThat(turn.reply()).contains("HTTP " + status).doesNotContain("secret", "test-key");
            assertThat(requests).hasSize(1);
        }
    }

    @Test
    void doesNotCorrectAfterInterruption() {
        List<HttpRequest> requests = new ArrayList<>();
        IntakeAgent agent = new IntakeAgent(client(request -> {
            requests.add(request);
            throw new InterruptedException();
        }));

        try {
            var turn = agent.converse(REPORTED_INPUT);
            assertThat(turn.succeeded()).isFalse();
            assertThat(requests).hasSize(1);
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void doesNotCorrectEmptyOrTruncatedCompletions() {
        for (String reason : new String[] {"length", "stop"}) {
            List<HttpRequest> requests = new ArrayList<>();
            IntakeAgent agent = new IntakeAgent(client(request -> {
                requests.add(request);
                return completion(reason, "length".equals(reason) ? PLAN : "");
            }));

            var turn = agent.converse(REPORTED_INPUT);

            assertThat(turn.succeeded()).isFalse();
            assertThat(turn.shouldPlan()).isFalse();
            assertThat(requests).hasSize(1);
        }
    }

    @Test
    void keepsAnExplicitPlanRequestAsAPlan() throws Exception {
        IntakeAgent agent = new IntakeAgent(client(request -> completion("stop",
                "```json\n{\"action\":\"plan\",\"reply\":\"好的\",\"planGoal\":\" 实现 worker 降权 \"}\n```")));

        var turn = agent.converse("按刚才的方案开始实现");

        assertThat(turn.shouldPlan()).isTrue();
        assertThat(turn.planGoal()).isEqualTo("实现 worker 降权");
    }

    @Test
    void keepsHistoryConsistentAcrossFailuresAndRetries() throws Exception {
        List<HttpRequest> requests = new ArrayList<>();
        IntakeAgent agent = new IntakeAgent(client(request -> {
            requests.add(request);
            return switch (requests.size()) {
                case 1 -> completion("stop", CHAT);
                case 2 -> new DeepSeekClient.Response(429, "upstream error details");
                case 3 -> completion("length", PLAN);
                case 4 -> completion("stop", "   ");
                default -> completion("stop", PLAN);
            };
        }));

        assertThat(agent.converse("How should we fix issue #42?").succeeded()).isTrue();
        var rateLimited = agent.converse("Go ahead with that fix.");
        assertThat(rateLimited.succeeded()).isFalse();
        assertThat(rateLimited.reply()).contains("HTTP 429").doesNotContain("upstream error details");
        assertThat(agent.converse("Try to start again.").shouldPlan()).isFalse();
        assertThat(agent.converse("Please proceed.").shouldPlan()).isFalse();
        assertThat(agent.converse("Go ahead with that fix.").shouldPlan()).isTrue();

        JsonNode messages = body(requests.getLast()).path("messages");
        assertThat(messages).hasSize(4);
        assertThat(messages.get(2)).isEqualTo(message("assistant", CHAT.strip()));
        assertThat(messages.get(3)).isEqualTo(message("user", "Go ahead with that fix."));
    }

    @Test
    void rejectsBlankInputBeforeCallingDeepSeek() {
        IntakeAgent agent = new IntakeAgent(client(request -> {
            throw new AssertionError("Unexpected request");
        }));

        assertThatIllegalArgumentException().isThrownBy(() -> agent.converse("  \n"));
    }

    @Test
    void appendsLocalDocumentationToTheSystemPrompt() throws Exception {
        List<HttpRequest> requests = new ArrayList<>();
        DeepSeekClient client = client(request -> {
            requests.add(request);
            return completion("stop", CHAT);
        });
        String documentation = "Steam creates isolated worktrees.\nThe planner receives the task goal.";

        new IntakeAgent(client).converse("How does steam work?");
        new IntakeAgent(client, " \n" + documentation + "\n ").converse("How does steam work?");

        String basePrompt = body(requests.getFirst()).at("/messages/0/content").asText();
        assertThat(body(requests.getLast()).path("messages")).containsExactly(
                message("system", basePrompt
                        + "\n\nLOCAL DOCUMENTATION CONTEXT (use this to answer questions about the project accurately):\n"
                        + documentation),
                message("user", "How does steam work?"));
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {" \n\t "})
    void keepsTheBaseSystemPromptWithoutDocumentation(String ragContext) throws Exception {
        List<HttpRequest> requests = new ArrayList<>();
        DeepSeekClient client = client(request -> {
            requests.add(request);
            return completion("stop", CHAT);
        });

        new IntakeAgent(client).converse("How does steam work?");
        new IntakeAgent(client, ragContext).converse("How does steam work?");

        JsonNode baseSystemMessage = body(requests.getFirst()).at("/messages/0");
        assertThat(baseSystemMessage.path("content").asText()).doesNotContain("LOCAL DOCUMENTATION CONTEXT");
        assertThat(body(requests.getLast()).at("/messages/0")).isEqualTo(baseSystemMessage);
    }

    @Test
    void clearsLiveTurnsAndSeededHistoryWhileKeepingLocalDocumentation() throws Exception {
        List<HttpRequest> requests = new ArrayList<>();
        IntakeAgent agent = new IntakeAgent(client(request -> {
            requests.add(request);
            return completion("stop", CHAT);
        }), "Steam creates isolated worktrees.");

        assertThat(agent.converse("What did we discuss?", List.of("Previously discussed issue #42.")).succeeded())
                .isTrue();
        assertThat(agent.converse("What would help?").succeeded()).isTrue();
        agent.clearHistory();
        assertThat(agent.converse("How does steam work?").succeeded()).isTrue();

        JsonNode previousMessages = body(requests.get(1)).path("messages");
        assertThat(previousMessages).hasSize(6);
        String resetPrompt = previousMessages.at("/0/content").asText();
        assertThat(previousMessages.at("/1/role").asText()).isEqualTo("user");
        assertThat(previousMessages.at("/1/content").asText()).contains("Previously discussed issue #42.");

        JsonNode resetMessages = body(requests.getLast()).path("messages");
        assertThat(resetMessages).hasSize(2);
        assertThat(resetMessages.get(1)).isEqualTo(message("user", "How does steam work?"));
        assertThat(resetMessages.at("/0/content").asText()).isEqualTo(resetPrompt).endsWith("Steam creates isolated worktrees.");
        assertThat(resetMessages.toString()).doesNotContain("Previously discussed issue #42.");
    }

    @Test
    void seedsOnlyTheEightMostRecentNonBlankEntriesOnTheFirstTurn() throws Exception {
        List<HttpRequest> requests = new ArrayList<>();
        IntakeAgent agent = new IntakeAgent(client(request -> {
            requests.add(request);
            return completion("stop", CHAT);
        }));
        List<String> persistedHistory = List.of("Outdated topic", "  Earlier question  ", "Earlier answer", " ",
                "Follow-up question", "Follow-up answer", "Issue #42", "Options for issue #42", "Retry limit",
                "Retry limit details", "\n\t");

        assertThat(agent.converse("Where did we leave off?", persistedHistory).succeeded()).isTrue();
        assertThat(agent.converse("What would help?", List.of("New seed to ignore")).succeeded()).isTrue();

        JsonNode firstMessages = body(requests.getFirst()).path("messages");
        assertThat(firstMessages).hasSize(4);
        assertThat(firstMessages.at("/0/content").asText()).doesNotContain("SESSION ACTIVITY");
        assertThat(firstMessages.at("/1/role").asText()).isEqualTo("user");
        assertThat(firstMessages.at("/1/content").asText()).doesNotContain("Outdated topic").endsWith("""
                - Earlier question
                - Earlier answer
                - Follow-up question
                - Follow-up answer
                - Issue #42
                - Options for issue #42
                - Retry limit
                - Retry limit details
                """.stripTrailing());
        assertThat(firstMessages.get(3)).isEqualTo(message("user", "Where did we leave off?"));
        JsonNode lastMessages = body(requests.getLast()).path("messages");
        assertThat(lastMessages).hasSize(8);
        assertThat(lastMessages.at("/5/content").asText()).endsWith("- New seed to ignore");
        assertThat(lastMessages.get(4)).isEqualTo(message("assistant", CHAT.strip()));
        assertThat(lastMessages.get(7)).isEqualTo(message("user", "What would help?"));
    }

    @Test
    void rollsBackSeededHistoryAfterRequestAndJsonFailures() throws Exception {
        List<HttpRequest> requests = new ArrayList<>();
        IntakeAgent agent = new IntakeAgent(client(request -> {
            requests.add(request);
            return switch (requests.size()) {
                case 1 -> new DeepSeekClient.Response(429, "upstream error details");
                case 2, 3 -> completion("stop", "invalid JSON");
                default -> completion("stop", CHAT);
            };
        }));

        var rateLimited = agent.converse("First attempt", List.of("First seed"));
        assertThat(rateLimited.succeeded()).isFalse();
        assertThat(rateLimited.reply()).contains("HTTP 429");
        var invalidResponse = agent.converse("Second attempt", List.of("Second seed"));
        assertThat(invalidResponse.succeeded()).isFalse();
        assertThat(invalidResponse.reply()).contains("invalid intake response");
        assertThat(agent.converse("Retry with no seed", null).succeeded()).isTrue();

        assertThat(body(requests.getFirst()).at("/messages/1/content").asText()).endsWith("- First seed");
        JsonNode secondMessages = body(requests.get(1)).path("messages");
        assertThat(secondMessages).hasSize(4);
        assertThat(secondMessages.at("/1/content").asText()).endsWith("- Second seed").doesNotContain("First seed");
        assertThat(requests).hasSize(4);
        JsonNode retryMessages = body(requests.getLast()).path("messages");
        assertThat(retryMessages).hasSize(2);
        assertThat(retryMessages.get(1)).isEqualTo(message("user", "Retry with no seed"));
        assertThat(retryMessages.at("/0/content").asText()).doesNotContain("SESSION ACTIVITY");
    }

    @Test
    void stringOverloadStillAcceptsNullWithoutAmbiguity() {
        assertThat(new IntakeAgent(client(request -> completion("stop", CHAT)), null)).isNotNull();
    }

    @Test
    void defersDocumentationContextUntilTheFirstTurnAndBuildsItOnce() throws Exception {
        List<HttpRequest> requests = new ArrayList<>();
        java.util.concurrent.CountDownLatch entered = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.atomic.AtomicInteger calls = new java.util.concurrent.atomic.AtomicInteger();
        IntakeAgent agent = IntakeAgent.withLazyContext(client(request -> {
            requests.add(request);
            return completion("stop", CHAT);
        }), () -> {
            calls.incrementAndGet();
            entered.countDown();
            try {
                release.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return "DOC-CONTEXT";
        });

        // Construction and clearHistory neither build the context nor send anything.
        agent.clearHistory();
        assertThat(calls).hasValue(0);
        assertThat(requests).isEmpty();

        var turn = java.util.concurrent.CompletableFuture.supplyAsync(() -> agent.converse("What is steam?"));
        assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(requests).isEmpty();
        assertThat(turn).isNotDone();
        release.countDown();
        assertThat(turn.get(5, TimeUnit.SECONDS).succeeded()).isTrue();

        assertThat(body(requests.getFirst()).at("/messages/0/content").asText())
                .contains("LOCAL DOCUMENTATION CONTEXT").endsWith("DOC-CONTEXT");

        agent.clearHistory();
        agent.converse("Again");
        assertThat(calls).hasValue(1);
        assertThat(body(requests.getLast()).at("/messages/0/content").asText()).endsWith("DOC-CONTEXT");
        assertThat(body(requests.getLast()).path("messages")).hasSize(2);
    }

    private static DeepSeekClient client(DeepSeekClient.Transport transport) {
        return new DeepSeekClient("test-key", ENDPOINT, "test-model", transport);
    }

    private static DeepSeekClient.Response completion(String finishReason, String content) throws IOException {
        return new DeepSeekClient.Response(200, JSON.writeValueAsString(Map.of("choices", List.of(Map.of(
                "finish_reason", finishReason, "message", message("assistant", content))))));
    }

    private static JsonNode message(String role, String content) {
        return JSON.createObjectNode().put("role", role).put("content", content);
    }

    private static JsonNode body(HttpRequest request) throws Exception {
        var subscriber = BodySubscribers.ofString(StandardCharsets.UTF_8);
        request.bodyPublisher().orElseThrow().subscribe(new Flow.Subscriber<ByteBuffer>() {
            @Override
            public void onSubscribe(Flow.Subscription subscription) {
                subscriber.onSubscribe(subscription);
            }

            @Override
            public void onNext(ByteBuffer item) {
                subscriber.onNext(List.of(item));
            }

            @Override
            public void onError(Throwable error) {
                subscriber.onError(error);
            }

            @Override
            public void onComplete() {
                subscriber.onComplete();
            }
        });
        return JSON.readTree(subscriber.getBody().toCompletableFuture().get(5, TimeUnit.SECONDS));
    }
}

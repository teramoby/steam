package io.speedle.steam.agent;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.speedle.steam.model.CoordinatorTurn.Action;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class IntakeStreamingTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private HttpServer server;

    @AfterEach
    void stopServer() {
        if (server != null) {
            server.stop(0);
        }
    }

    @Test
    void extractsOnlyTheDecodedReplyAcrossArbitraryFragments() {
        String json = "{\"action\":\"PLAN\",\"reasoning\":{\"reply\":\"nested\"},\"planGoal\":\"SECRET goal\","
                + "\"reply\":\"Line\\n\\\"quoted\\\" \\u4e2d\\u6587 \u4e2d \\ud83d\\ude00 \uD83D\uDE00 \\\\ end\"}";
        String expected = "Line\n\"quoted\" 中文 中 😀 😀 \\ end";
        for (int size : new int[] {1, 2, 3, 7, json.length()}) {
            ReplyStreamExtractor extractor = new ReplyStreamExtractor();
            StringBuilder out = new StringBuilder();
            for (int i = 0; i < json.length(); i += size) {
                out.append(extractor.accept(json.substring(i, Math.min(json.length(), i + size))));
            }
            assertThat(out.toString()).as("fragment size %d", size).isEqualTo(expected);
            assertThat(extractor.finished()).isTrue();
        }
    }

    @Test
    void extractorStopsOnMalformedOrNonStringReplies() {
        assertThat(new ReplyStreamExtractor().accept("not json {\"reply\":\"x\"}")).isEmpty();
        assertThat(new ReplyStreamExtractor().accept("{\"reply\":7,\"action\":\"CHAT\"}")).isEmpty();
        assertThat(new ReplyStreamExtractor().accept("{\"reply\":\"ab\\qcd\"}")).isEqualTo("ab");
        assertThat(new ReplyStreamExtractor().accept("{\"reply\":\"a\nb\"}")).isEqualTo("a");
        assertThat(new ReplyStreamExtractor().accept("{\"reply\":\"x\",\"reply\":\"y\"}")).isEqualTo("x");
        assertThat(new ReplyStreamExtractor().accept("```json\n{\"reply\":\"fenced\"}\n```")).isEqualTo("fenced");
    }

    @Test
    void deliversTheReplyBeforeTheFinalEnvelopeArrives() throws Exception {
        CountDownLatch replyObserved = new CountDownLatch(1);
        AtomicInteger observedBeforeEnvelope = new AtomicInteger();
        start(exchange -> {
            startEventStream(exchange);
            OutputStream out = exchange.getResponseBody();
            writeChunk(out, "{\"action\":\"PLAN\",\"reply\":\"Starting ");
            writeChunk(out, "the work now");
            observedBeforeEnvelope.set(await(replyObserved) ? 1 : 0);
            writeChunk(out, "\",\"planGoal\":\"Do #22\"}");
            writeFinish(out);
            out.write("data: [DONE]\n\n".getBytes(StandardCharsets.UTF_8));
            exchange.close();
        });
        List<String> deltas = new CopyOnWriteArrayList<>();
        var turn = new IntakeAgent(realClient(Duration.ofSeconds(10))).converse("go", List.of(), delta -> {
            deltas.add(delta);
            if (String.join("", deltas).contains("work now")) {
                replyObserved.countDown();
            }
        });

        assertThat(observedBeforeEnvelope.get()).as("reply visible before the envelope was sent").isEqualTo(1);
        assertThat(String.join("", deltas)).isEqualTo("Starting the work now");
        assertThat(turn.succeeded()).isTrue();
        assertThat(turn.action()).isEqualTo(Action.PLAN);
        assertThat(turn.planGoal()).isEqualTo("Do #22");
        assertThat(String.join("", deltas)).doesNotContain("PLAN", "planGoal", "{");
    }

    @Test
    void abruptCloseNeverPlansAndKeepsTheSessionRetryable() throws Exception {
        AtomicInteger requests = new AtomicInteger();
        start(exchange -> {
            startEventStream(exchange);
            OutputStream out = exchange.getResponseBody();
            if (requests.incrementAndGet() == 1) {
                writeChunk(out, "{\"action\":\"PLAN\",\"reply\":\"Partial reply\",\"planGoal\":\"Do it\"}");
                exchange.close();
            } else {
                writeChunk(out, "{\"action\":\"CHAT\",\"reply\":\"Recovered\",\"planGoal\":null}");
                writeFinish(out);
                exchange.close();
            }
        });
        IntakeAgent agent = new IntakeAgent(realClient(Duration.ofSeconds(10)));
        List<String> deltas = new ArrayList<>();

        var failed = agent.converse("go", List.of(), deltas::add);
        assertThat(failed.succeeded()).isFalse();
        assertThat(failed.shouldPlan()).isFalse();
        assertThat(String.join("", deltas)).isEqualTo("Partial reply");

        var retried = agent.converse("go again", List.of(), delta -> { });
        assertThat(retried.succeeded()).isTrue();
        assertThat(retried.reply()).isEqualTo("Recovered");
    }

    @Test
    void stalledStreamsFailWithinTheIdleBound() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        start(exchange -> {
            startEventStream(exchange);
            writeChunk(exchange.getResponseBody(), "{\"action\":\"CHAT\",\"reply\":\"Half");
            await(release);
            exchange.close();
        });
        List<String> deltas = new ArrayList<>();
        long started = System.nanoTime();
        try {
            var turn = new IntakeAgent(realClient(Duration.ofMillis(300))).converse("go", List.of(), deltas::add);
            assertThat(turn.succeeded()).isFalse();
            assertThat(turn.reply()).contains("stalled");
        } finally {
            release.countDown();
        }
        assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(5));
        assertThat(String.join("", deltas)).isEqualTo("Half");
    }

    @Test
    void acceptsPlainJsonResponsesAsOneDelta() throws Exception {
        start(exchange -> {
            byte[] body = JSON.writeValueAsBytes(Map.of("choices", List.of(Map.of("finish_reason", "stop",
                    "message", Map.of("role", "assistant", "content",
                            "{\"action\":\"CHAT\",\"reply\":\"Plain 中文\",\"planGoal\":null}")))));
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        List<String> deltas = new ArrayList<>();

        var turn = new IntakeAgent(realClient(Duration.ofSeconds(10))).converse("hi", List.of(), deltas::add);

        assertThat(turn.succeeded()).isTrue();
        assertThat(deltas).containsExactly("Plain 中文");
    }

    @Test
    void doesNotRepeatShownTextWhenTheSchemaCorrectionReplies() throws Exception {
        List<String> bodies = List.of(
                sse("{\"action\":\"MAYBE\",\"reply\":\"Hello wor\",\"planGoal\":null}"),
                sse("{\"action\":\"CHAT\",\"reply\":\"Hello world!\",\"planGoal\":null}"));
        AtomicInteger requests = new AtomicInteger();
        DeepSeekClient client = new DeepSeekClient("test-key", URI.create("https://example.test/c"), "m",
                request -> new DeepSeekClient.Response(200, bodies.get(requests.getAndIncrement())));
        List<String> deltas = new ArrayList<>();

        var turn = new IntakeAgent(client).converse("hi", List.of(), deltas::add);

        assertThat(requests.get()).isEqualTo(2);
        assertThat(turn.succeeded()).isTrue();
        assertThat(String.join("", deltas)).isEqualTo("Hello world!");
    }

    @Test
    void divergentCorrectionsStopStreamingButReturnTheValidatedReply() throws Exception {
        List<String> bodies = List.of(
                sse("{\"action\":\"MAYBE\",\"reply\":\"First draft\"}"),
                sse("{\"action\":\"CHAT\",\"reply\":\"Different answer\",\"planGoal\":null}"));
        AtomicInteger requests = new AtomicInteger();
        DeepSeekClient client = new DeepSeekClient("test-key", URI.create("https://example.test/c"), "m",
                request -> new DeepSeekClient.Response(200, bodies.get(requests.getAndIncrement())));
        List<String> deltas = new ArrayList<>();

        var turn = new IntakeAgent(client).converse("hi", List.of(), deltas::add);

        assertThat(turn.reply()).isEqualTo("Different answer");
        assertThat(String.join("", deltas)).isEqualTo("First draft");
    }

    @Test
    void aFailingListenerDoesNotAffectTheDecision() throws Exception {
        String body = sse("{\"action\":\"PLAN\",\"reply\":\"Go\",\"planGoal\":\"Do it\"}");
        DeepSeekClient client = new DeepSeekClient("test-key", URI.create("https://example.test/c"), "m",
                request -> new DeepSeekClient.Response(200, body));

        var turn = new IntakeAgent(client).converse("hi", List.of(), delta -> {
            throw new IllegalStateException("boom");
        });

        assertThat(turn.shouldPlan()).isTrue();
    }

    private DeepSeekClient realClient(Duration idle) {
        URI endpoint = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/chat/completions");
        return new DeepSeekClient("test-key", endpoint, "test-model", null, null, idle, Duration.ofSeconds(30));
    }

    private void start(Handler handler) throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/chat/completions", exchange -> {
            try {
                exchange.getRequestBody().readAllBytes();
                handler.handle(exchange);
            } catch (Exception e) {
                exchange.close();
            }
        });
        server.setExecutor(java.util.concurrent.Executors.newCachedThreadPool(runnable -> {
            Thread thread = new Thread(runnable);
            thread.setDaemon(true);
            return thread;
        }));
        server.start();
    }

    private static void startEventStream(HttpExchange exchange) throws IOException {
        exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
        exchange.sendResponseHeaders(200, 0);
    }

    private static void writeChunk(OutputStream out, String content) throws IOException {
        String chunk = JSON.writeValueAsString(Map.of("choices", List.of(Map.of("delta", Map.of("content", content)))));
        out.write(("data: " + chunk + "\n\n").getBytes(StandardCharsets.UTF_8));
        out.flush();
    }

    private static void writeFinish(OutputStream out) throws IOException {
        String chunk = "{\"choices\":[{\"delta\":{},\"finish_reason\":\"stop\"}]}";
        out.write(("data: " + chunk + "\n\ndata: [DONE]\n\n").getBytes(StandardCharsets.UTF_8));
        out.flush();
    }

    private static String sse(String content) throws IOException {
        String chunk = JSON.writeValueAsString(Map.of("choices", List.of(Map.of("delta", Map.of("content", content)))));
        return "data: " + chunk + "\n\ndata: {\"choices\":[{\"delta\":{},\"finish_reason\":\"stop\"}]}\n\n"
                + "data: [DONE]\n\n";
    }

    private static boolean await(CountDownLatch latch) {
        try {
            return latch.await(5, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    @FunctionalInterface
    private interface Handler {
        void handle(HttpExchange exchange) throws Exception;
    }
}

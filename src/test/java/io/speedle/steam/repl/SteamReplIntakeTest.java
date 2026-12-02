package io.speedle.steam.repl;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import io.speedle.steam.agent.DeepSeekClient;
import io.speedle.steam.agent.IntakeAgent;
import io.speedle.steam.model.TeamConfig;
import io.speedle.steam.orchestrator.OrchestratorEngine;
import io.speedle.steam.util.ConsoleUi;
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.io.StringReader;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Drives the REPL against a loopback DeepSeek stream and a recording run step. */
class SteamReplIntakeTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String CHAT = "{\"action\":\"CHAT\",\"reply\":\"Hello world\",\"planGoal\":null}";
    private static final String PLAN =
            "{\"action\":\"PLAN\",\"reply\":\"On it\",\"planGoal\":\"Add retries to the client\"}";

    @TempDir
    Path tmp;

    private HttpServer server;
    private final List<String> contents = new ArrayList<>();
    private final List<String> requestBodies = new ArrayList<>();
    private volatile CountDownLatch gate;
    private final AtomicBoolean gateOpenedByOutput = new AtomicBoolean();
    private PrintStream originalOut;
    private final StringBuilder shown = new StringBuilder();
    private final List<String> runGoals = new ArrayList<>();

    @BeforeEach
    void setUp() throws Exception {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        int[] served = {0};
        server.createContext("/chat/completions", exchange -> {
            byte[] raw = exchange.getRequestBody().readAllBytes();
            synchronized (requestBodies) {
                requestBodies.add(new String(raw, StandardCharsets.UTF_8));
            }
            String content = contents.get(served[0]++);
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            try (OutputStream body = exchange.getResponseBody()) {
                int split = content.indexOf("lo world");
                if (gate != null && split > 0) {
                    event(body, content.substring(0, split), null);
                    gateOpenedByOutput.set(gate.await(5, TimeUnit.SECONDS));
                    event(body, content.substring(split), null);
                } else {
                    event(body, content, null);
                }
                event(body, "", "stop");
                body.write("data: [DONE]\n\n".getBytes(StandardCharsets.UTF_8));
                body.flush();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        server.start();
        originalOut = System.out;
        System.setOut(new PrintStream(new OutputStream() {
            @Override
            public void write(int b) {
                write(new byte[] {(byte) b}, 0, 1);
            }

            @Override
            public void write(byte[] bytes, int off, int len) {
                synchronized (shown) {
                    shown.append(new String(bytes, off, len, StandardCharsets.UTF_8));
                    if (shown.indexOf("Hel") >= 0 && gate != null) {
                        gate.countDown();
                    }
                }
            }
        }, true, StandardCharsets.UTF_8));
    }

    @AfterEach
    void tearDown() {
        System.setOut(originalOut);
        server.stop(0);
    }

    private static void event(OutputStream body, String text, String finish) throws IOException {
        Map<String, Object> delta = text.isEmpty() ? Map.of() : Map.of("content", text);
        Map<String, Object> choice = new LinkedHashMap<>();
        choice.put("delta", delta);
        choice.put("finish_reason", finish);
        String json = JSON.writeValueAsString(Map.of("choices", List.of(choice)));
        body.write(("data: " + json + "\n\n").getBytes(StandardCharsets.UTF_8));
        body.flush();
    }

    private SteamRepl repl(boolean withIntake) {
        IntakeAgent intake = withIntake
                ? new IntakeAgent(new DeepSeekClient("test-key",
                        URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/chat/completions"),
                        "deepseek-flash"))
                : null;
        ConsoleUi ui = new ConsoleUi(new PrintStream(new ByteArrayOutputStream()), false, false, false);
        return new SteamRepl(tmp, null, null, null, ui, Set.of(), null, true, Duration.ofSeconds(5),
                TeamConfig.autoDefaults(), intake, (goal, history, opts) -> {
                    runGoals.add(goal);
                    System.out.println("RAN " + goal);
                    return new OrchestratorEngine.RunOutcome("EXECUTE", "claude", "finished", List.of(), true);
                });
    }

    private String drive(SteamRepl repl, List<String> history, String input) {
        repl.runLines(new BufferedReader(new StringReader(input)), history);
        synchronized (shown) {
            return shown.toString();
        }
    }

    @Test
    void chatTurnShowsReceiptThenStreamsReplyAndIsRecorded() {
        contents.add(CHAT);
        gate = new CountDownLatch(1);
        List<String> history = new ArrayList<>();

        String out = drive(repl(true), history, "hi\n");

        assertThat(gateOpenedByOutput.get()).as("first fragment reached the user mid-stream").isTrue();
        assertThat(out.indexOf("Received")).isGreaterThanOrEqualTo(0).isLessThan(out.indexOf("Hello"));
        assertThat(out.split("Hello world", -1)).as("reply printed exactly once").hasSize(2);
        assertThat(out).doesNotContain("\"action\"");
        assertThat(history).hasSize(1);
        assertThat(history.get(0)).contains("User: hi").contains("Hello world");
        assertThat(runGoals).isEmpty();
    }

    @Test
    void planHandoffWaitsForConfirmationAndCancelRunsNothing() {
        contents.add(PLAN);
        List<String> history = new ArrayList<>();

        String out = drive(repl(true), history, "please add retries\nn\n");

        assertThat(runGoals).isEmpty();
        int received = out.indexOf("Received");
        int handoff = out.indexOf("Add retries to the client");
        int prompt = out.indexOf("Run this plan?");
        int cancelled = out.indexOf("Cancelled");
        assertThat(received).isGreaterThanOrEqualTo(0);
        assertThat(handoff).isGreaterThan(received);
        assertThat(prompt).isGreaterThan(handoff);
        assertThat(cancelled).isGreaterThan(prompt);
        assertThat(history).isEmpty();
    }

    @Test
    void planRunsEngineExactlyOnceAfterApproval() {
        contents.add(PLAN);
        List<String> history = new ArrayList<>();

        String out = drive(repl(true), history, "please add retries\nyes\n");

        assertThat(runGoals).containsExactly("Add retries to the client");
        assertThat(out.indexOf("Run this plan?")).isLessThan(out.indexOf("RAN "));
        assertThat(history).hasSize(1);
    }

    @Test
    void commonAffirmativeConfirmationsRunOnce() {
        List<String> affirmatives = List.of("好的", "是的", "ok", "confirm", "OK", "Confirm");
        for (int i = 0; i < affirmatives.size(); i++) {
            contents.add(PLAN);
        }
        for (String yes : affirmatives) {
            runGoals.clear();
            synchronized (shown) {
                shown.setLength(0);
            }
            synchronized (requestBodies) {
                requestBodies.clear();
            }
            String out = drive(repl(true), new ArrayList<>(), "please add retries\n" + yes + "\n");
            assertThat(runGoals).as(yes).containsExactly("Add retries to the client");
            assertThat(out).as(yes).contains("RAN Add retries to the client");
            synchronized (requestBodies) {
                // Intake once for PLAN; plain confirmation must not call DeepSeek again.
                assertThat(requestBodies).as(yes).hasSize(1);
            }
        }
    }

    @Test
    void sentencesNegationsAndFreeTextDoNotConfirm() {
        for (String reply : List.of("ok please", "好的，开始", "not ok", "maybe later")) {
            runGoals.clear();
            synchronized (shown) {
                shown.setLength(0);
            }
            String out = drive(repl(false), new ArrayList<>(), "/run ship it\n" + reply + "\nn\n");
            assertThat(runGoals).as(reply).isEmpty();
            assertThat(out).as(reply).contains("Reply y to confirm").contains("Cancelled");
        }
    }

    @Test
    void helpDescribesReceiptIntakeConfirmationAndNoKeyRouting() {
        String out = drive(repl(false), new ArrayList<>(), "/help\n");
        assertThat(out).contains("已收到 / Received")
                .contains("CHAT")
                .contains("PLAN")
                .contains("明确确认")
                .contains("/run")
                .contains("无密钥")
                .contains("原逻辑");
    }

    @Test
    void endOfInputAtConfirmationCancels() {
        contents.add(PLAN);

        String out = drive(repl(true), new ArrayList<>(), "please add retries\n");

        assertThat(runGoals).isEmpty();
        assertThat(out).contains("no workers started");
    }

    @Test
    void explicitRunBypassesIntakeButStillConfirms() {
        String out = drive(repl(false), new ArrayList<>(), "/run ship it\nwhat?\ny\n");

        assertThat(runGoals).containsExactly("ship it");
        assertThat(out.indexOf("Goal")).isLessThan(out.indexOf("Run this plan?"));
        assertThat(out).contains("Reply y to confirm");
        assertThat(out).doesNotContain("Received");
    }

    @Test
    void explicitRunCancelStartsNoWorkers() {
        String out = drive(repl(false), new ArrayList<>(), "/run ship it\nn\n");

        assertThat(runGoals).isEmpty();
        assertThat(out).contains("Cancelled");
    }

    @Test
    void explicitRunWithPlainYesOrNoBypassesDeepSeek() {
        String yesOut = drive(repl(true), new ArrayList<>(), "/run ship it\nyes\n");
        assertThat(runGoals).containsExactly("ship it");
        assertThat(yesOut).doesNotContain("Received");
        synchronized (requestBodies) {
            assertThat(requestBodies).isEmpty();
        }

        runGoals.clear();
        synchronized (shown) {
            shown.setLength(0);
        }
        String noOut = drive(repl(true), new ArrayList<>(), "/run ship it\nn\n");
        assertThat(runGoals).isEmpty();
        assertThat(noOut).contains("Cancelled");
        synchronized (requestBodies) {
            assertThat(requestBodies).isEmpty();
        }
    }

    @Test
    void confirmationFollowUpSendsPendingGoalAndQuestionToDeepSeek() {
        String pending = "migrate storage to SQLite";
        String question = "will this preserve data?";
        contents.add("{\"action\":\"CHAT\",\"reply\":\"Yes, existing rows stay.\",\"planGoal\":null}");
        List<String> history = new ArrayList<>();

        String out = drive(repl(true), history, "/run " + pending + "\n" + question + "\nn\n");

        assertThat(runGoals).isEmpty();
        assertThat(out).contains("Yes, existing rows stay.").contains("Cancelled");
        assertThat(history).hasSize(1);
        assertThat(history.get(0)).contains(question).contains("Yes, existing rows stay.");
        synchronized (requestBodies) {
            assertThat(requestBodies).hasSize(1);
            String body = requestBodies.get(0);
            assertThat(body).contains(pending).contains(question);
        }
    }

    @Test
    void confirmationFollowUpRevisionUsesLatestPendingGoalOnce() {
        String original = "migrate storage to SQLite";
        String revised = "migrate storage to SQLite without dropping tables";
        contents.add("{\"action\":\"PLAN\",\"reply\":\"Updated goal.\",\"planGoal\":\"" + revised + "\"}");
        List<String> history = new ArrayList<>();

        String out = drive(repl(true), history,
                "/run " + original + "\nplease keep existing tables\nyes\n");

        assertThat(runGoals).containsExactly(revised);
        assertThat(out.indexOf(revised)).isLessThan(out.indexOf("RAN "));
        synchronized (requestBodies) {
            assertThat(requestBodies).hasSize(1);
            assertThat(requestBodies.get(0)).contains(original).contains("please keep existing tables");
        }
    }

    @Test
    void failedIntakeTurnIsNotRecorded() {
        contents.add("not json");
        contents.add("still not json");
        List<String> history = new ArrayList<>();

        String out = drive(repl(true), history, "hello\n");

        assertThat(out).contains("Received");
        assertThat(history).isEmpty();
        assertThat(runGoals).isEmpty();
    }
}

package io.speedle.steam.orchestrator;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.speedle.steam.orchestrator.TaskInboxBroker.Operation;
import io.speedle.steam.orchestrator.TaskInboxBroker.Request;
import io.speedle.steam.orchestrator.TaskInboxStore.MirrorStaleException;
import io.speedle.steam.orchestrator.TaskInboxStore.OperatorCredential;
import java.io.IOException;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;

/** Defense regressions for the inbox broker, exercised over a real loopback connection. */
class TaskInboxBrokerTest {
    // Synthetic, test-only operator credentials; never real secrets.
    private static final OperatorCredential OP = OperatorCredential.of("t".repeat(40));
    private static final OperatorCredential WRONG = OperatorCredential.of("u".repeat(40));
    private static final String RUN = "run-1";
    private static final String TASK = "task-a";

    private final List<Request> handled = new CopyOnWriteArrayList<>();

    private TaskInboxBroker broker(TaskInboxBroker.Handler handler) throws IOException {
        return new TaskInboxBroker(RUN, OP, request -> {
            handled.add(request);
            return handler.handle(request);
        });
    }

    @Test
    void servesPublicStatusWithoutCredentialAndAuthorizedAppendAsIndependentCalls() throws IOException {
        try (TaskInboxBroker broker = broker(request -> request.operation().name().getBytes(UTF_8))) {
            byte[] status = TaskInboxBroker.request(broker.port(), RUN, null,
                    new Request(Operation.STATUS, TASK, 0, null));
            byte[] append = TaskInboxBroker.request(broker.port(), RUN, OP,
                    new Request(Operation.APPEND, TASK, 0, "rebase onto main"));

            assertThat(new String(status, UTF_8)).isEqualTo("STATUS");
            assertThat(new String(append, UTF_8)).isEqualTo("APPEND");
            assertThat(handled).containsExactly(
                    new Request(Operation.STATUS, TASK, 0, null),
                    new Request(Operation.APPEND, TASK, 0, "rebase onto main"));
        }
    }

    @Test
    void rejectsWrongOperatorTokenBeforeHandler() throws IOException {
        try (TaskInboxBroker broker = broker(request -> new byte[0])) {
            assertThatThrownBy(() -> TaskInboxBroker.request(broker.port(), RUN, WRONG,
                    new Request(Operation.APPEND, TASK, 0, "do something")))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("Operator authorization failed")
                    .hasMessageNotContaining(OP.value())
                    .hasMessageNotContaining(WRONG.value());
            assertThatThrownBy(() -> TaskInboxBroker.request(broker.port(), RUN, WRONG,
                    new Request(Operation.WITHDRAW, TASK, 1, null)))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("Operator authorization failed");

            assertThat(handled).isEmpty();
        }
    }

    @Test
    void returnsHandlerPayloadVerbatimForAuthorizedMutation() throws IOException {
        byte[] payload = "{\"sequence\":3,\"withdrawn\":true}\n\u00e9\u4e2d".getBytes(UTF_8);
        try (TaskInboxBroker broker = broker(request -> payload.clone())) {
            byte[] reply = TaskInboxBroker.request(broker.port(), RUN, OP,
                    new Request(Operation.WITHDRAW, TASK, 3, null));

            assertThat(reply).isEqualTo(payload);
            assertThat(handled).containsExactly(new Request(Operation.WITHDRAW, TASK, 3, null));
        }
    }

    @Test
    void rejectsExactRunMismatchBeforeHandler() throws IOException {
        try (TaskInboxBroker broker = broker(request -> new byte[0])) {
            for (String otherRun : List.of("run-10", "RUN-1", "run-")) {
                assertThatThrownBy(() -> TaskInboxBroker.request(broker.port(), otherRun, null,
                        new Request(Operation.STATUS, TASK, 0, null)))
                        .isInstanceOf(IllegalArgumentException.class)
                        .hasMessageContaining("different run");
                assertThatThrownBy(() -> TaskInboxBroker.request(broker.port(), otherRun, OP,
                        new Request(Operation.APPEND, TASK, 0, "cross-run directive")))
                        .isInstanceOf(IllegalArgumentException.class)
                        .hasMessageContaining("rejected the request as invalid");
            }

            assertThat(handled).isEmpty();
        }
    }

    @Test
    void relaysMirrorStaleExceptionWithItsSequence() throws IOException {
        try (TaskInboxBroker broker = broker(request -> {
            throw new MirrorStaleException(7, "Directive 7 recorded; mirror refresh failed.", null);
        })) {
            assertThatThrownBy(() -> TaskInboxBroker.request(broker.port(), RUN, OP,
                    new Request(Operation.APPEND, TASK, 0, "ship it")))
                    .isInstanceOfSatisfying(MirrorStaleException.class,
                            e -> assertThat(e.sequence()).isEqualTo(7))
                    .hasMessageContaining("mirror refresh failed");
            assertThat(handled).hasSize(1);
        }
    }

    @Test
    void closedBrokerRejectsLaterCalls() throws IOException {
        TaskInboxBroker broker = broker(request -> new byte[] {1});
        int port = broker.port();
        assertThat(TaskInboxBroker.request(port, RUN, null, new Request(Operation.STATUS, TASK, 0, null)))
                .containsExactly(1);

        broker.close();
        broker.close();

        assertThatThrownBy(() -> TaskInboxBroker.request(port, RUN, null,
                new Request(Operation.STATUS, TASK, 0, null)))
                .isInstanceOf(IOException.class);
        assertThatThrownBy(() -> TaskInboxBroker.request(port, RUN, OP,
                new Request(Operation.APPEND, TASK, 0, "after close")))
                .isInstanceOf(IOException.class);
        assertThat(handled).hasSize(1);
    }
}

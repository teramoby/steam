package io.speedle.steam.agent;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectReader;
import io.speedle.steam.agent.DeepSeekClient.Message;
import io.speedle.steam.model.CoordinatorTurn;
import io.speedle.steam.model.CoordinatorTurn.Action;
import io.speedle.steam.util.JsonExtractor;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.function.Consumer;

/** Classifies conversational turns and keeps the context for one intake session. */
public final class IntakeAgent {
    private static final String AGENT_ID = "deepseek";
    private static final String INVALID_OUTPUT = "DeepSeek returned an invalid intake response";
    private static final int MAX_PRIOR_SESSION_ENTRIES = 8;
    /** Budget in characters for earlier non-system messages in one request. The latest user message is exempt. */
    static final int MAX_HISTORY_CHARS = 24_000;
    private static final int MAX_PRIOR_ENTRY_CHARS = 2_000;
    private static final String SCHEMA_REMINDER = """
            SCHEMA REMINDER: your previous reply was not a valid intake response. Reply to the latest user \
            message with exactly one JSON object: {"action":"CHAT","reply":"...","planGoal":null} or \
            {"action":"PLAN","reply":"...","planGoal":"..."}. Use PLAN only for a clear request to start work.""";
    private static final ObjectReader JSON = JsonExtractor.mapper().reader().with(
            DeserializationFeature.FAIL_ON_TRAILING_TOKENS,
            DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY);
    private static final Message SYSTEM_PROMPT = new Message("system", """
            You are the conversational intake agent for steam. Answer in the user's language.
            Return PLAN only if the latest user message clearly asks to start work on a task or issue
            and there is enough context to describe the goal. A clear go-ahead for previously discussed
            work counts. Use CHAT for requests for information or options, quoted instructions, and
            ambiguous requests. A polite request phrased as a question can still be a go-ahead.
            If essential details are missing, ask a clarifying question in the CHAT reply.
            For PLAN, give a brief acknowledgment in reply and write a self-contained planGoal using
            relevant prior turns. Preserve issue references and constraints supplied by the user.
            Your role is to signal intent for the planner. Do not claim to have started or completed the work.
            Return exactly one JSON object using the appropriate format:
            {"action":"CHAT","reply":"...","planGoal":null}
            {"action":"PLAN","reply":"...","planGoal":"..."}
            """);

    private final DeepSeekClient client;
    private final Message systemPrompt;
    private List<Message> history;

    public IntakeAgent(DeepSeekClient client) {
        this(client, null);
    }

    public IntakeAgent(DeepSeekClient client, String ragContext) {
        this.client = Objects.requireNonNull(client, "client");
        systemPrompt = ragContext == null || ragContext.isBlank() ? SYSTEM_PROMPT
                : new Message("system", SYSTEM_PROMPT.content()
                        + "\n\nLOCAL DOCUMENTATION CONTEXT (use this to answer questions about the project accurately):\n"
                        + ragContext.strip());
        history = List.of(systemPrompt);
    }

    public synchronized void clearHistory() {
        history = List.of(systemPrompt);
    }

    public synchronized CoordinatorTurn converse(String userMessage) {
        return converse(userMessage, List.of());
    }

    /** Keeps successful turns in order. Failed requests leave the session ready to retry. */
    public synchronized CoordinatorTurn converse(String userMessage, List<String> priorSessionHistory) {
        return converse(userMessage, priorSessionHistory, null);
    }

    /**
     * Like {@link #converse(String, List)}, but streams the provider response and passes the decoded text of the
     * {@code reply} property to {@code onReplyDelta} while it arrives. Raw JSON, the action, the plan goal and any
     * other property are never passed to the listener.
     *
     * <p>The returned turn is still decided only from the complete, validated response. Callers must not act on the
     * streamed text, and a PLAN is never reported for partial output. If a schema correction request is needed, text
     * that was already delivered is not repeated. When the corrected reply does not start with the delivered text,
     * nothing further is streamed. In that case, or when the request fails after partial output, the caller should
     * use the returned turn's reply to finish the display. A null listener gives the buffered behavior. A listener
     * that throws is detached and does not affect the result.
     */
    public synchronized CoordinatorTurn converse(String userMessage, List<String> priorSessionHistory,
            Consumer<String> onReplyDelta) {
        if (userMessage == null || userMessage.isBlank()) {
            throw new IllegalArgumentException("An intake message is required");
        }
        List<Message> messages = new ArrayList<>(history);
        if (history.size() == 1 && priorSessionHistory != null && !priorSessionHistory.isEmpty()) {
            List<String> recentEntries = new ArrayList<>(MAX_PRIOR_SESSION_ENTRIES);
            for (String entry : priorSessionHistory.reversed()) {
                if (entry != null && !entry.isBlank()) {
                    recentEntries.addFirst("- " + truncate(entry.strip(), MAX_PRIOR_ENTRY_CHARS));
                    if (recentEntries.size() == MAX_PRIOR_SESSION_ENTRIES) {
                        break;
                    }
                }
            }
            if (!recentEntries.isEmpty()) {
                messages.set(0, new Message("system", systemPrompt.content()
                        + "\n\nPRIOR SESSION HISTORY (use this as context for the current conversation):\n"
                        + String.join("\n", recentEntries)));
            }
        }
        messages.add(new Message("user", userMessage));
        messages = bounded(messages);
        try {
            ReplyRelay relay = onReplyDelta == null ? null : new ReplyRelay(onReplyDelta);
            String content = complete(messages, relay);
            CoordinatorTurn turn = parseTurn(content);
            if (turn == null) {
                // Transport succeeded but the schema was not recognized: one bounded correction request.
                List<Message> correction = new ArrayList<>(messages);
                correction.set(0, new Message("system", messages.getFirst().content() + "\n\n" + SCHEMA_REMINDER));
                turn = parseTurn(complete(correction, relay));
                if (turn == null) {
                    return new CoordinatorTurn(Action.CHAT, invalidOutputReply(userMessage), null, AGENT_ID, false);
                }
            }
            messages.add(new Message("assistant", canonical(turn)));
            history = messages;
            return turn;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new CoordinatorTurn(Action.CHAT, "DeepSeek request interrupted", null, AGENT_ID, false);
        } catch (IOException e) {
            return new CoordinatorTurn(Action.CHAT, e.getMessage(), null, AGENT_ID, false);
        }
    }

    private String complete(List<Message> messages, ReplyRelay relay) throws IOException, InterruptedException {
        return relay == null ? client.completeJson(messages) : client.streamJson(messages, relay.beginAttempt());
    }

    /** Forwards each attempt's reply text once, skipping what an earlier attempt already delivered. */
    private static final class ReplyRelay {
        private final Consumer<String> listener;
        private final StringBuilder shown = new StringBuilder();
        private boolean detached;

        ReplyRelay(Consumer<String> listener) {
            this.listener = listener;
        }

        Consumer<String> beginAttempt() {
            ReplyStreamExtractor extractor = new ReplyStreamExtractor();
            return new Consumer<>() {
                private int position;
                private boolean diverged;

                @Override
                public void accept(String fragment) {
                    String text = extractor.accept(fragment);
                    int i = 0;
                    while (!diverged && i < text.length() && position < shown.length()) {
                        if (shown.charAt(position) != text.charAt(i)) {
                            diverged = true;
                        } else {
                            position++;
                            i++;
                        }
                    }
                    if (diverged || i >= text.length()) {
                        return;
                    }
                    String fresh = text.substring(i);
                    position += fresh.length();
                    shown.append(fresh);
                    if (!detached) {
                        try {
                            listener.accept(fresh);
                        } catch (RuntimeException e) {
                            detached = true;
                        }
                    }
                }
            };
        }
    }

    /**
     * Returns the system message, the newest complete user/assistant pairs that fit {@link #MAX_HISTORY_CHARS}, and
     * the latest user message. The latest message is always sent unchanged and does not count against the history
     * budget. Older pairs are dropped whole, oldest first, so a pair is never split.
     */
    static List<Message> bounded(List<Message> messages) {
        if (messages.size() < 2) {
            return messages;
        }
        int last = messages.size() - 1;
        int remaining = MAX_HISTORY_CHARS;
        int first = last;
        while (first - 2 >= 1
                && "user".equals(messages.get(first - 2).role())
                && "assistant".equals(messages.get(first - 1).role())) {
            int size = messages.get(first - 2).content().length() + messages.get(first - 1).content().length();
            if (size > remaining) {
                break;
            }
            remaining -= size;
            first -= 2;
        }
        List<Message> result = new ArrayList<>(last - first + 2);
        result.add(messages.getFirst());
        result.addAll(messages.subList(first, last));
        result.add(messages.get(last));
        return result;
    }

    /** Cuts to at most {@code max} chars without splitting a surrogate pair. */
    private static String truncate(String text, int max) {
        if (text.length() <= max) {
            return text;
        }
        int end = max;
        if (end > 0 && Character.isHighSurrogate(text.charAt(end - 1))) {
            end--;
        }
        return text.substring(0, end);
    }

    private static String invalidOutputReply(String userMessage) {
        boolean chinese = userMessage.codePoints().anyMatch(
                cp -> Character.UnicodeScript.of(cp) == Character.UnicodeScript.HAN);
        return chinese
                ? "没能读懂 DeepSeek 返回的任务指令。可以重新发送；要直接进入规划，请用 /run <目标>。"
                : INVALID_OUTPUT + ". Please rephrase and try again, or use /run <goal> to start explicit work.";
    }

    private static String canonical(CoordinatorTurn turn) throws IOException {
        var node = JsonExtractor.mapper().createObjectNode();
        node.put("action", turn.action().name());
        node.put("reply", turn.reply());
        if (turn.planGoal() == null) {
            node.putNull("planGoal");
        } else {
            node.put("planGoal", turn.planGoal());
        }
        return JsonExtractor.mapper().writeValueAsString(node);
    }

    /** Returns null when the content is not an unambiguous CHAT or PLAN payload. */
    private static CoordinatorTurn parseTurn(String content) {
        JsonNode output;
        try {
            output = JSON.readTree(unwrapFence(content.strip()));
        } catch (JsonProcessingException e) {
            return null;
        }
        if (output == null || !output.isObject()) {
            return null;
        }
        JsonNode reply = output.path("reply");
        JsonNode actionNode = output.path("action");
        if (!reply.isTextual() || reply.textValue().isBlank() || !actionNode.isTextual()) {
            return null;
        }
        String action = actionNode.textValue().strip().toUpperCase(Locale.ROOT);
        JsonNode goal = output.path("planGoal");
        boolean goalAbsent = goal.isMissingNode() || goal.isNull() || (goal.isTextual() && goal.textValue().isBlank());
        if ("PLAN".equals(action) && goal.isTextual() && !goal.textValue().isBlank()) {
            return new CoordinatorTurn(Action.PLAN, reply.textValue(), goal.textValue().strip(), AGENT_ID, true);
        }
        if ("CHAT".equals(action) && goalAbsent) {
            return new CoordinatorTurn(Action.CHAT, reply.textValue(), null, AGENT_ID, true);
        }
        return null;
    }

    /** Accepts exactly one fenced block that spans the whole content. */
    private static String unwrapFence(String text) {
        if (!text.startsWith("```") || !text.endsWith("```") || text.length() < 6) {
            return text;
        }
        int newline = text.indexOf('\n');
        if (newline < 0) {
            return text;
        }
        String info = text.substring(3, newline).strip();
        String inner = text.substring(newline + 1, text.length() - 3);
        if (!(info.isEmpty() || info.equalsIgnoreCase("json")) || inner.contains("```")) {
            return text;
        }
        return inner;
    }
}

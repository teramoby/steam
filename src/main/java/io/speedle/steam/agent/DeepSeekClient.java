package io.speedle.steam.agent;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.speedle.steam.util.JsonExtractor;
import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.PushbackReader;
import java.io.Reader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/** Sends JSON-mode chat completions to DeepSeek, either buffered or as a server-sent event stream. */
public final class DeepSeekClient {
    private static final String INVALID_KEY =
            "DeepSeek API key is invalid: it contains spaces, line breaks or non-ASCII characters. "
                    + "Set DEEPSEEK_API_KEY again.";
    private static final URI DEFAULT_ENDPOINT = URI.create("https://api.deepseek.com/chat/completions");
    private static final String DEFAULT_MODEL = "deepseek-flash";
    private static final ObjectMapper JSON = JsonExtractor.mapper();
    private static final int MAX_LINE_CHARS = 1 << 20;
    private static final int MAX_CONTENT_CHARS = 1 << 20;
    private static final int MAX_BODY_CHARS = 4 << 20;
    private static final int MAX_EVENT_CHARS = 1 << 20;
    private static final int MAX_STREAM_CHARS = MAX_BODY_CHARS;
    private static final Duration DEFAULT_IDLE_TIMEOUT = Duration.ofSeconds(30);
    private static final Duration DEFAULT_TOTAL_TIMEOUT = Duration.ofSeconds(180);
    private static final ScheduledExecutorService WATCHDOG = watchdogExecutor();

    private final String apiKey;
    private final boolean keyUsable;
    private final URI endpoint;
    private final String model;
    private final Transport transport;
    private final StreamTransport streamTransport;
    private final Duration idleTimeout;
    private final Duration totalTimeout;

    public DeepSeekClient(String apiKey) {
        this(apiKey, DEFAULT_ENDPOINT, DEFAULT_MODEL);
    }

    /** The endpoint is the full chat completions URI. */
    public DeepSeekClient(String apiKey, URI endpoint, String model) {
        this(apiKey, endpoint, model, null, null, DEFAULT_IDLE_TIMEOUT, DEFAULT_TOTAL_TIMEOUT);
    }

    DeepSeekClient(String apiKey, URI endpoint, String model, Transport transport) {
        this(apiKey, endpoint, model, Objects.requireNonNull(transport, "transport"), null,
                DEFAULT_IDLE_TIMEOUT, DEFAULT_TOTAL_TIMEOUT);
    }

    /** A null transport means the real HTTP client. A null stream transport replays the buffered transport. */
    DeepSeekClient(String apiKey, URI endpoint, String model, Transport transport, StreamTransport streamTransport,
            Duration idleTimeout, Duration totalTimeout) {
        if (apiKey == null || apiKey.isBlank()) {
            throw new IllegalArgumentException("A DeepSeek API key is required");
        }
        this.apiKey = apiKey.strip();
        this.keyUsable = isHeaderSafe(this.apiKey);
        this.endpoint = Objects.requireNonNull(endpoint, "endpoint");
        this.model = Objects.requireNonNull(model, "model");
        HttpClient http = transport == null ? newHttpClient() : null;
        this.transport = transport != null ? transport : httpTransport(http);
        this.streamTransport = streamTransport != null ? streamTransport
                : transport != null ? replayTransport(transport) : httpStreamTransport(http);
        this.idleTimeout = Objects.requireNonNull(idleTimeout, "idleTimeout");
        this.totalTimeout = Objects.requireNonNull(totalTimeout, "totalTimeout");
    }

    public static DeepSeekClient fromEnvironment() {
        String apiKey = System.getenv("DEEPSEEK_API_KEY");
        if (apiKey == null || apiKey.isBlank()) {
            throw new IllegalStateException("DEEPSEEK_API_KEY is required");
        }
        return new DeepSeekClient(apiKey);
    }

    public record Message(String role, String content) {}

    /** Returns the assistant's JSON text after a completed response. */
    public String completeJson(List<Message> messages) throws IOException, InterruptedException {
        HttpRequest request = request(messages, false);
        Response response;
        try {
            response = transport.send(request);
        } catch (IOException e) {
            throw unreachable(e);
        } catch (IllegalArgumentException e) {
            throw new IOException(INVALID_KEY);
        }
        requireSuccess(response.statusCode());
        return extractContent(response.body());
    }

    /**
     * Streams the assistant's JSON text. Each decoded {@code delta.content} fragment is passed to {@code onDelta} in
     * order as it arrives. The complete text is returned only after the provider reports {@code finish_reason=stop}.
     * A non-streaming JSON response is accepted and delivered as a single fragment.
     *
     * @throws IOException if the connection fails, stalls, closes early or does not end with a complete message
     */
    public String streamJson(List<Message> messages, Consumer<String> onDelta)
            throws IOException, InterruptedException {
        Objects.requireNonNull(onDelta, "onDelta");
        HttpRequest request = request(messages, true);
        StreamResponse response;
        try {
            response = streamTransport.open(request);
        } catch (IOException e) {
            throw unreachable(e);
        } catch (IllegalArgumentException e) {
            throw new IOException(INVALID_KEY);
        }
        try (Watched body = new Watched(response.body(), idleTimeout, totalTimeout)) {
            requireSuccess(response.statusCode());
            try {
                return readResponse(body, response.contentType(), onDelta);
            } catch (IOException e) {
                if (body.expired) {
                    throw new IOException("DeepSeek stream stalled", e);
                }
                throw e;
            }
        } catch (IOException e) {
            if (Thread.currentThread().isInterrupted()) {
                Thread.interrupted();
                throw new InterruptedException("DeepSeek stream interrupted");
            }
            throw e;
        }
    }

    private HttpRequest request(List<Message> messages, boolean stream) throws IOException {
        if (!keyUsable) {
            throw new IOException(INVALID_KEY);
        }
        Map<String, Object> payload = new java.util.LinkedHashMap<>();
        payload.put("model", model);
        payload.put("messages", messages);
        payload.put("response_format", Map.of("type", "json_object"));
        payload.put("thinking", Map.of("type", "disabled"));
        if (stream) {
            payload.put("stream", true);
        }
        try {
            return HttpRequest.newBuilder(endpoint)
                    .header("Authorization", "Bearer " + apiKey)
                    .header("Content-Type", "application/json")
                    .timeout(Duration.ofSeconds(60))
                    .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(payload)))
                    .build();
        } catch (IllegalArgumentException e) {
            // The JDK may echo the rejected header value, so neither its message nor the exception is kept.
            throw new IOException(INVALID_KEY);
        }
    }

    /** Header-safe keys contain only visible ASCII. Anything else could be echoed by request validation. */
    private static boolean isHeaderSafe(String key) {
        for (int i = 0; i < key.length(); i++) {
            char c = key.charAt(i);
            if (c < 0x21 || c > 0x7E) {
                return false;
            }
        }
        return true;
    }

    /** Keeps the transport failure as the cause unless the key could appear in its message chain. */
    private IOException unreachable(Exception e) {
        for (Throwable t = e; t != null; t = t.getCause() == t ? null : t.getCause()) {
            String message = t.getMessage();
            if (message != null && message.contains(apiKey)) {
                return new IOException("Could not reach DeepSeek");
            }
        }
        return new IOException("Could not reach DeepSeek", e);
    }

    private static void requireSuccess(int status) throws IOException {
        if (status < 200 || status >= 300) {
            throw new IOException("DeepSeek request failed (HTTP " + status + ")");
        }
    }

    private static String extractContent(String body) throws IOException {
        if (body == null || body.isBlank()) {
            throw new IOException("DeepSeek returned an empty response");
        }
        if (body.length() > MAX_BODY_CHARS) {
            throw new IOException("DeepSeek returned an oversized response");
        }
        JsonNode result;
        try {
            result = JSON.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readTree(body);
        } catch (JsonProcessingException e) {
            throw new IOException("DeepSeek returned an invalid chat completion");
        }
        if (result == null || !result.isObject()) {
            throw new IOException("DeepSeek returned an invalid chat completion");
        }
        JsonNode choice = result.path("choices").path(0);
        JsonNode content = choice.path("message").path("content");
        if (!"stop".equals(choice.path("finish_reason").asText())
                || !content.isTextual() || content.textValue().isBlank()) {
            throw new IOException("DeepSeek returned no complete assistant message");
        }
        return content.textValue();
    }

    private static String readResponse(InputStream body, String contentType, Consumer<String> onDelta)
            throws IOException {
        PushbackReader reader = new PushbackReader(
                new BufferedReader(new InputStreamReader(body, StandardCharsets.UTF_8)), 1);
        int first;
        do {
            first = reader.read();
        } while (first >= 0 && Character.isWhitespace(first));
        if (first < 0) {
            throw new IOException("DeepSeek returned an empty response");
        }
        reader.unread(first);
        boolean json = first == '{'
                || contentType != null && contentType.toLowerCase(Locale.ROOT).contains("json");
        if (json) {
            StringBuilder text = new StringBuilder();
            char[] buffer = new char[8192];
            int n;
            while ((n = reader.read(buffer)) >= 0) {
                text.append(buffer, 0, n);
                if (text.length() > MAX_BODY_CHARS) {
                    throw new IOException("DeepSeek returned an oversized response");
                }
            }
            String content = extractContent(text.toString());
            onDelta.accept(content);
            return content;
        }
        return readEvents(reader, onDelta);
    }

    /** Parses server-sent events. Trailing bytes without a line terminator are discarded as incomplete. */
    private static String readEvents(Reader reader, Consumer<String> onDelta) throws IOException {
        StringBuilder content = new StringBuilder();
        StringBuilder data = new StringBuilder();
        String finish = null;
        boolean hasData = false;
        boolean skipLf = false;
        StringBuilder line = new StringBuilder();
        boolean done = false;
        long total = 0;
        int c;
        while (!done && (c = reader.read()) >= 0) {
            // Every character counts, including comments, heartbeats and events without content.
            if (++total > MAX_STREAM_CHARS) {
                throw new IOException("DeepSeek returned an oversized response");
            }
            if (skipLf) {
                skipLf = false;
                if (c == '\n') {
                    continue;
                }
            }
            if (c != '\n' && c != '\r') {
                if (line.length() >= MAX_LINE_CHARS) {
                    throw new IOException("DeepSeek stream line too long");
                }
                line.append((char) c);
                continue;
            }
            skipLf = c == '\r';
            String text = line.toString();
            line.setLength(0);
            if (text.isEmpty()) {
                if (hasData) {
                    String event = data.toString();
                    data.setLength(0);
                    hasData = false;
                    if (event.strip().equals("[DONE]")) {
                        done = true;
                    } else {
                        String reason = applyEvent(event, content, onDelta);
                        finish = reason != null ? reason : finish;
                    }
                }
            } else if (text.startsWith("data:")) {
                String value = text.substring(5);
                if ((long) data.length() + 1 + value.length() > MAX_EVENT_CHARS) {
                    throw new IOException("DeepSeek stream event too large");
                }
                data.append(hasData ? "\n" : "").append(value.startsWith(" ") ? value.substring(1) : value);
                hasData = true;
            }
        }
        if (finish == null) {
            throw new IOException("DeepSeek stream ended before completion");
        }
        if (!"stop".equals(finish) || content.toString().isBlank()) {
            throw new IOException("DeepSeek returned no complete assistant message");
        }
        return content.toString();
    }

    /** Applies one chunk and returns its finish reason, if any. */
    private static String applyEvent(String event, StringBuilder content, Consumer<String> onDelta)
            throws IOException {
        JsonNode chunk;
        try {
            chunk = JSON.readTree(event);
        } catch (JsonProcessingException e) {
            throw new IOException("DeepSeek returned an invalid stream event");
        }
        if (chunk == null || !chunk.isObject()) {
            throw new IOException("DeepSeek returned an invalid stream event");
        }
        if (chunk.hasNonNull("error")) {
            throw new IOException("DeepSeek stream reported an error");
        }
        JsonNode choice = chunk.path("choices").path(0);
        JsonNode delta = choice.path("delta").path("content");
        if (delta.isTextual() && !delta.textValue().isEmpty()) {
            if (content.length() + delta.textValue().length() > MAX_CONTENT_CHARS) {
                throw new IOException("DeepSeek returned an oversized response");
            }
            content.append(delta.textValue());
            onDelta.accept(delta.textValue());
        }
        JsonNode reason = choice.path("finish_reason");
        return reason.isTextual() ? reason.textValue() : null;
    }

    private static HttpClient newHttpClient() {
        return HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    }

    private static Transport httpTransport(HttpClient client) {
        return request -> {
            HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
            return new Response(response.statusCode(), response.body());
        };
    }

    private static StreamTransport httpStreamTransport(HttpClient client) {
        return request -> {
            HttpResponse<InputStream> response = client.send(request, HttpResponse.BodyHandlers.ofInputStream());
            return new StreamResponse(response.statusCode(),
                    response.headers().firstValue("Content-Type").orElse(null), response.body());
        };
    }

    private static StreamTransport replayTransport(Transport transport) {
        return request -> {
            Response response = transport.send(request);
            String body = response.body() == null ? "" : response.body();
            return new StreamResponse(response.statusCode(), null,
                    new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8)));
        };
    }

    private static ScheduledExecutorService watchdogExecutor() {
        ScheduledThreadPoolExecutor executor = new ScheduledThreadPoolExecutor(1, task -> {
            Thread thread = new Thread(task, "steam-deepseek-watchdog");
            thread.setDaemon(true);
            return thread;
        });
        executor.setRemoveOnCancelPolicy(true);
        return executor;
    }

    /** Closes the wrapped stream when no bytes arrive for the idle timeout, the total time is exceeded or the reader is interrupted. */
    private static final class Watched extends FilterInputStream {
        private final Thread reader = Thread.currentThread();
        private final long startNanos = System.nanoTime();
        private final long idleNanos;
        private final long totalNanos;
        private final ScheduledFuture<?> check;
        private volatile long lastNanos = startNanos;
        private volatile boolean expired;

        Watched(InputStream in, Duration idle, Duration total) {
            super(in);
            idleNanos = idle.toNanos();
            totalNanos = total.toNanos();
            long period = Math.max(5, Math.min(1000, idle.toMillis() / 4));
            check = WATCHDOG.scheduleWithFixedDelay(this::inspect, period, period, TimeUnit.MILLISECONDS);
        }

        private void inspect() {
            long now = System.nanoTime();
            if (reader.isInterrupted()) {
                closeQuietly();
            } else if (now - lastNanos > idleNanos || now - startNanos > totalNanos) {
                expired = true;
                closeQuietly();
            }
        }

        private void closeQuietly() {
            try {
                in.close();
            } catch (IOException ignored) {
                // Closing only unblocks the reader.
            }
        }

        @Override
        public int read() throws IOException {
            try {
                int b = in.read();
                lastNanos = System.nanoTime();
                return b;
            } catch (IOException e) {
                throw failure(e);
            }
        }

        @Override
        public int read(byte[] buffer, int offset, int length) throws IOException {
            try {
                int n = in.read(buffer, offset, length);
                lastNanos = System.nanoTime();
                return n;
            } catch (IOException e) {
                throw failure(e);
            }
        }

        private IOException failure(IOException e) {
            return expired ? new IOException("DeepSeek stream stalled", e)
                    : new IOException("DeepSeek stream interrupted", e);
        }

        @Override
        public void close() throws IOException {
            check.cancel(false);
            in.close();
        }
    }

    @FunctionalInterface
    interface Transport {
        Response send(HttpRequest request) throws IOException, InterruptedException;
    }

    @FunctionalInterface
    interface StreamTransport {
        StreamResponse open(HttpRequest request) throws IOException, InterruptedException;
    }

    record Response(int statusCode, String body) {}

    record StreamResponse(int statusCode, String contentType, InputStream body) {}
}

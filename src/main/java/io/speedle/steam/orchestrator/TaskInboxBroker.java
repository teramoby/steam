package io.speedle.steam.orchestrator;

import static java.nio.charset.StandardCharsets.US_ASCII;
import static java.nio.charset.StandardCharsets.UTF_8;

import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ProtocolException;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * Loopback transport between Steam processes and the process that owns a run's {@link TaskInboxStore}.
 *
 * <p>The broker listens on an ephemeral {@code 127.0.0.1} port that is bound, and accepting, before the
 * constructor returns, so the port can be published afterwards. Each connection is one exchange:
 *
 * <ol>
 *   <li>server sends {@code HELLO = magic || serverNonce[32]};
 *   <li>client sends {@code REQUEST = body || flag || [mac]}, where {@code body = magic || op ||
 *       clientNonce[32] || runId || taskId || sequence || instruction};
 *   <li>server sends {@code RESPONSE = magic || status || sequence || payload || flag || [mac]}.
 * </ol>
 *
 * Every frame is a 4-byte big-endian length followed by that many bytes; strings are a 4-byte length
 * ({@code -1} for null) followed by strict UTF-8. No Java object serialization is used.
 *
 * <p>Mutations ({@link Operation#APPEND}, {@link Operation#WITHDRAW}) require operator proof. Both sides
 * derive {@code K = HMAC-SHA256(token, "\0steam-inbox-broker-key-v1\n" || runId)}; the token itself is
 * never sent. The request MAC is {@code HMAC(K, requestDomain || serverNonce || body)} and is checked in
 * constant time before the handler runs. Only an authorized mutation receives a response MAC,
 * {@code HMAC(K, responseDomain || serverNonce || clientNonce || SHA-256(request frame) || response
 * without trailer)}, which the client requires before trusting success or a {@code MirrorStaleException}.
 * Status and rematerialize requests carry no authority, are never MACed and reach the handler with
 * {@code sequence == 0} and {@code instruction == null}.
 *
 * <p>Concurrency is capped at {@link #MAX_CONNECTIONS} connections; extra connections are closed
 * immediately. Reading a request has a fixed total deadline and frames are size-bounded. A client
 * closes its socket when its whole-exchange deadline passes, so a peer that stops reading cannot
 * block a write indefinitely.
 */
final class TaskInboxBroker implements AutoCloseable {
    /** Request frames are capped well above any directive the store accepts on one line. */
    static final int MAX_REQUEST_BYTES = 256 * 1024;
    /** Instruction bytes (UTF-8) accepted inside one request frame. */
    static final int MAX_INSTRUCTION_BYTES = 192 * 1024;
    /** Handler payload cap, sized for {@code statuses} over a run's mirrors. */
    static final int MAX_RESPONSE_BODY = 8 * 1024 * 1024;
    static final int MAX_CONNECTIONS = 4;
    private static final int MAX_ERROR_CODE_POINTS = 1000;
    private static final int MAX_RESPONSE_BYTES = MAX_RESPONSE_BODY + 4096;
    private static final int MAX_ID_BYTES = 128;
    private static final int BACKLOG = 8;
    private static final long READ_DEADLINE_NANOS = TimeUnit.SECONDS.toNanos(10);
    private static final long WRITE_DEADLINE_MILLIS = TimeUnit.SECONDS.toMillis(10);
    private static final long CLIENT_DEADLINE_NANOS = TimeUnit.SECONDS.toNanos(60);
    private static final int CONNECT_TIMEOUT_MILLIS = 5_000;
    private static final long SHUTDOWN_GRACE_MILLIS = 5_000;

    private static final int NONCE_BYTES = 32;
    private static final int MAC_BYTES = 32;
    private static final byte[] MAGIC_HELLO = {'S', 'T', 'I', 'B', 1, 'H'};
    private static final byte[] MAGIC_REQUEST = {'S', 'T', 'I', 'B', 1, 'Q'};
    private static final byte[] MAGIC_RESPONSE = {'S', 'T', 'I', 'B', 1, 'R'};
    private static final int HELLO_BYTES = MAGIC_HELLO.length + NONCE_BYTES;
    private static final byte[] KEY_DOMAIN = "\u0000steam-inbox-broker-key-v1\n".getBytes(US_ASCII);
    private static final byte[] REQUEST_DOMAIN = "\u0000steam-inbox-broker-request-v1\n".getBytes(US_ASCII);
    private static final byte[] RESPONSE_DOMAIN = "\u0000steam-inbox-broker-response-v1\n".getBytes(US_ASCII);
    private static final String HMAC = "HmacSHA256";

    private static final int OK = 0;
    private static final int ILLEGAL_ARGUMENT = 1;
    private static final int IO_FAILURE = 2;
    private static final int MIRROR_STALE = 3;
    private static final int AUTH_FAILED = 4;
    private static final int BAD_REQUEST = 5;

    private static final Pattern UNSAFE_TEXT = Pattern.compile("[\\p{Cc}\\p{Cf}\\p{Zl}\\p{Zp}]+");
    private static final SecureRandom RANDOM = new SecureRandom();

    enum Operation {
        APPEND(1, true),
        WITHDRAW(2, true),
        STATUS(3, false),
        STATUSES(4, false),
        REMATERIALIZE(5, false);

        private final int code;
        private final boolean mutation;

        Operation(int code, boolean mutation) {
            this.code = code;
            this.mutation = mutation;
        }

        /** Whether the operation changes the ledger and therefore needs operator proof. */
        boolean mutation() {
            return mutation;
        }

        private static Operation fromCode(int code) throws ProtocolException {
            for (Operation operation : values()) {
                if (operation.code == code) return operation;
            }
            throw malformed();
        }
    }

    /**
     * One broker call. {@code taskId} is null only for {@link Operation#STATUSES}; {@code sequence} is
     * positive only for {@link Operation#WITHDRAW}; {@code instruction} is non-null only for
     * {@link Operation#APPEND}.
     */
    record Request(Operation operation, String taskId, int sequence, String instruction) {}

    /**
     * Executes an authorized or public request. Thrown {@link IllegalArgumentException},
     * {@link IOException} and {@link TaskInboxStore.MirrorStaleException} are relayed to the client
     * with sanitized messages; any other runtime failure is reported generically.
     */
    @FunctionalInterface
    interface Handler {
        byte[] handle(Request request) throws IOException;
    }

    private record DecodedRequest(Operation operation, byte[] clientNonce, String runId, String taskId,
                                  int sequence, String instruction, int signedLength, byte[] mac) {}

    private final String runId;
    private final TaskInboxStore.OperatorCredential operator;
    private final byte[] operatorKey;
    private final Handler handler;
    private final ServerSocket server;
    private final Thread acceptor;
    private final ThreadPoolExecutor workers;
    private final ScheduledThreadPoolExecutor reaper;
    private final Semaphore permits = new Semaphore(MAX_CONNECTIONS);
    /** Open connections; the flag marks connections whose request is already being handled. */
    private final ConcurrentHashMap<Socket, AtomicBoolean> active = new ConcurrentHashMap<>();
    private final AtomicBoolean closed = new AtomicBoolean();

    /**
     * Binds and starts accepting before returning. With a null {@code operator} every mutation is
     * rejected before reaching the handler.
     */
    TaskInboxBroker(String runId, TaskInboxStore.OperatorCredential operator, Handler handler) throws IOException {
        if (!TaskInboxStore.validId(runId)) {
            throw new IllegalArgumentException("Invalid runId for the inbox broker.");
        }
        if (handler == null) {
            throw new IllegalArgumentException("Inbox broker handler is required.");
        }
        this.runId = runId;
        this.operator = operator;
        this.operatorKey = operator == null ? null : deriveKey(operator, runId);
        this.handler = handler;
        byte[] key = this.operatorKey;
        this.workers = new ThreadPoolExecutor(MAX_CONNECTIONS, MAX_CONNECTIONS, 30, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(MAX_CONNECTIONS),
                Thread.ofPlatform().daemon().name("steam-inbox-broker-worker-", 0).factory(),
                new ThreadPoolExecutor.AbortPolicy()) {
            @Override
            protected void terminated() {
                // Runs once the last worker exits, even if that happens after close() stopped waiting.
                if (key != null) Arrays.fill(key, (byte) 0);
            }
        };
        this.workers.allowCoreThreadTimeOut(true);
        this.reaper = new ScheduledThreadPoolExecutor(1,
                Thread.ofPlatform().daemon().name("steam-inbox-broker-reaper").factory());
        this.reaper.setRemoveOnCancelPolicy(true);
        this.reaper.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
        ServerSocket socket = new ServerSocket();
        try {
            socket.bind(new InetSocketAddress(loopback(), 0), BACKLOG);
            this.server = socket;
            this.acceptor = Thread.ofPlatform().daemon().name("steam-inbox-broker-accept").unstarted(this::acceptLoop);
            this.acceptor.start();
        } catch (IOException | RuntimeException | Error e) {
            closeQuietly(socket);
            workers.shutdownNow();
            reaper.shutdownNow();
            throw e;
        }
    }

    /** Loopback port; valid from construction until {@link #close()}. */
    int port() {
        return server.getLocalPort();
    }

    /**
     * Sends one request to the broker on {@code port} and returns the handler payload. Mutations
     * require {@code operator} and a verified response; transport failures after a mutation was sent
     * are reported as an unknown outcome so callers check status instead of blindly retrying.
     */
    static byte[] request(int port, String runId, TaskInboxStore.OperatorCredential operator, Request request)
            throws IOException {
        if (port < 1 || port > 65535) {
            throw new IllegalArgumentException("Invalid inbox broker port.");
        }
        if (!TaskInboxStore.validId(runId)) {
            throw new IllegalArgumentException("Invalid runId for the inbox broker.");
        }
        validateRequest(request);
        Operation operation = request.operation();
        if (operation.mutation() && operator == null) {
            throw new IllegalArgumentException("Operator proof is required for inbox "
                    + operation.name().toLowerCase(java.util.Locale.ROOT) + ".");
        }
        byte[] clientNonce = randomBytes(NONCE_BYTES);
        byte[] body = encodeRequestBody(operation, clientNonce, runId, request);
        byte[] key = operation.mutation() ? deriveKey(operator, runId) : null;
        try {
            byte[] serverNonce;
            byte[] requestFrame;
            byte[] response;
            boolean sent = false;
            AtomicBoolean expired = new AtomicBoolean();
            Socket socket = new Socket();
            Thread watchdog = null;
            try (socket) {
                // Read timeouts cannot bound a blocked write, so closing the socket bounds the whole exchange.
                watchdog = Thread.ofVirtual().start(() -> {
                    try {
                        TimeUnit.NANOSECONDS.sleep(CLIENT_DEADLINE_NANOS);
                        expired.set(true);
                        closeQuietly(socket);
                    } catch (InterruptedException ignored) {
                        // Exchange finished first.
                    }
                });
                long deadline = System.nanoTime() + CLIENT_DEADLINE_NANOS;
                socket.setTcpNoDelay(true);
                socket.connect(new InetSocketAddress(loopback(), port), CONNECT_TIMEOUT_MILLIS);
                InputStream in = socket.getInputStream();
                OutputStream out = new BufferedOutputStream(socket.getOutputStream());
                serverNonce = parseHello(readFrame(in, socket, deadline, HELLO_BYTES));

                ByteArrayOutputStream frame = new ByteArrayOutputStream(body.length + 1 + MAC_BYTES);
                frame.write(body);
                if (key == null) {
                    frame.write(0);
                } else {
                    Mac mac = mac(key);
                    mac.update(REQUEST_DOMAIN);
                    mac.update(serverNonce);
                    mac.update(body);
                    frame.write(1);
                    frame.write(mac.doFinal());
                }
                requestFrame = frame.toByteArray();
                sent = true;
                writeFrame(out, requestFrame);
                out.flush();
                response = readFrame(in, socket, deadline, MAX_RESPONSE_BYTES);
            } catch (IOException e) {
                IOException failure = expired.get()
                        ? (IOException) new SocketTimeoutException("Inbox broker exchange deadline exceeded.").initCause(e)
                        : e;
                if (sent && operation.mutation()) throw unknownOutcome(operation, failure);
                throw failure;
            } finally {
                if (watchdog != null) watchdog.interrupt();
            }
            try {
                return decodeResponse(response, key, serverNonce, clientNonce, sha256(requestFrame), operator);
            } catch (ProtocolException e) {
                if (operation.mutation()) throw unknownOutcome(operation, e);
                throw e;
            }
        } finally {
            if (key != null) Arrays.fill(key, (byte) 0);
        }
    }

    /** Any failure after a mutation might have reached the broker leaves its outcome unknown. */
    private static IOException unknownOutcome(Operation operation, IOException cause) {
        return new IOException("Inbox broker did not confirm the " + operation.name().toLowerCase(java.util.Locale.ROOT)
                + " request; it may have been recorded. Check the inbox status before retrying.", cause);
    }

    /**
     * Stops accepting, drops connections that are still sending their request, lets requests already
     * in the handler finish within a grace period, then interrupts any remaining worker. Idempotent.
     */
    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) return;
        closeQuietly(server);
        workers.shutdown();
        active.forEach((socket, handling) -> {
            if (!handling.get()) closeQuietly(socket);
        });
        boolean interrupted = false;
        try {
            acceptor.join(SHUTDOWN_GRACE_MILLIS);
            if (!workers.awaitTermination(SHUTDOWN_GRACE_MILLIS, TimeUnit.MILLISECONDS)) {
                active.keySet().forEach(TaskInboxBroker::closeQuietly);
                workers.shutdownNow();
                workers.awaitTermination(SHUTDOWN_GRACE_MILLIS, TimeUnit.MILLISECONDS);
            }
        } catch (InterruptedException e) {
            interrupted = true;
            active.keySet().forEach(TaskInboxBroker::closeQuietly);
            workers.shutdownNow();
        } finally {
            reaper.shutdownNow();
            if (operatorKey != null && workers.isTerminated()) Arrays.fill(operatorKey, (byte) 0);
        }
        if (interrupted) Thread.currentThread().interrupt();
    }

    private void acceptLoop() {
        while (!closed.get()) {
            Socket socket;
            try {
                socket = server.accept();
            } catch (IOException e) {
                if (closed.get() || server.isClosed()) return;
                try {
                    Thread.sleep(50);
                } catch (InterruptedException interrupted) {
                    return;
                }
                continue;
            }
            dispatch(socket);
        }
    }

    private void dispatch(Socket socket) {
        if (!socket.getInetAddress().isLoopbackAddress() || !permits.tryAcquire()) {
            closeQuietly(socket);
            return;
        }
        AtomicBoolean handling = new AtomicBoolean();
        active.put(socket, handling);
        if (closed.get()) {
            release(socket);
            return;
        }
        try {
            workers.execute(() -> {
                try {
                    serve(socket, handling);
                } finally {
                    release(socket);
                }
            });
        } catch (RejectedExecutionException e) {
            release(socket);
        }
    }

    private void release(Socket socket) {
        if (active.remove(socket) != null) {
            closeQuietly(socket);
            permits.release();
        }
    }

    private void serve(Socket socket, AtomicBoolean handling) {
        try {
            long deadline = System.nanoTime() + READ_DEADLINE_NANOS;
            socket.setTcpNoDelay(true);
            InputStream in = socket.getInputStream();
            OutputStream out = new BufferedOutputStream(socket.getOutputStream());
            byte[] serverNonce = randomBytes(NONCE_BYTES);
            ByteArrayOutputStream hello = new ByteArrayOutputStream(HELLO_BYTES);
            hello.write(MAGIC_HELLO);
            hello.write(serverNonce);
            ScheduledFuture<?> helloGuard = scheduleClose(socket);
            try {
                writeFrame(out, hello.toByteArray());
                out.flush();
            } finally {
                if (helloGuard != null) helloGuard.cancel(false);
            }
            byte[] request = readFrame(in, socket, deadline, MAX_REQUEST_BYTES);
            handling.set(true);
            if (closed.get()) return;
            byte[] response = respond(serverNonce, request);
            ScheduledFuture<?> guard = scheduleClose(socket);
            try {
                writeFrame(out, response);
                out.flush();
                socket.shutdownOutput();
            } finally {
                if (guard != null) guard.cancel(false);
            }
        } catch (IOException | RuntimeException ignored) {
            // Connection-level failure: nothing further is reported to the peer.
        }
    }

    private ScheduledFuture<?> scheduleClose(Socket socket) {
        try {
            return reaper.schedule(() -> closeQuietly(socket), WRITE_DEADLINE_MILLIS, TimeUnit.MILLISECONDS);
        } catch (RejectedExecutionException e) {
            return null;
        }
    }

    private byte[] respond(byte[] serverNonce, byte[] payload) throws IOException {
        DecodedRequest decoded;
        try {
            decoded = decodeRequest(payload);
        } catch (ProtocolException e) {
            return errorResponse(BAD_REQUEST, 0, "Malformed inbox broker request.", null, null, null, null);
        }
        byte[] requestHash = sha256(payload);
        Request request = new Request(decoded.operation(), decoded.taskId(), decoded.sequence(), decoded.instruction());
        try {
            validateRequest(request);
        } catch (IllegalArgumentException e) {
            return errorResponse(BAD_REQUEST, 0, sanitize(e.getMessage(), operator, "Invalid inbox broker request."),
                    null, null, null, null);
        }
        if (!decoded.runId().equals(runId)) {
            return errorResponse(BAD_REQUEST, 0, "Inbox broker serves a different run.", null, null, null, null);
        }
        byte[] key = null;
        if (decoded.operation().mutation()) {
            if (operatorKey == null) {
                return errorResponse(AUTH_FAILED, 0, "Operator signing is not enabled for run " + runId + ".",
                        null, null, null, null);
            }
            Mac mac = mac(operatorKey);
            mac.update(REQUEST_DOMAIN);
            mac.update(serverNonce);
            mac.update(payload, 0, decoded.signedLength());
            byte[] expected = mac.doFinal();
            if (decoded.mac() == null || !MessageDigest.isEqual(expected, decoded.mac())) {
                return errorResponse(AUTH_FAILED, 0, "Operator authorization failed for run " + runId + ".",
                        null, null, null, null);
            }
            key = operatorKey;
        }
        byte[] clientNonce = decoded.clientNonce();
        byte[] body;
        try {
            body = handler.handle(request);
        } catch (TaskInboxStore.MirrorStaleException e) {
            return errorResponse(MIRROR_STALE, e.sequence(),
                    sanitize(e.getMessage(), operator, "Directive was recorded but the mirror is stale."),
                    key, serverNonce, clientNonce, requestHash);
        } catch (IllegalArgumentException e) {
            return errorResponse(ILLEGAL_ARGUMENT, 0, sanitize(e.getMessage(), operator, "Inbox request rejected."),
                    key, serverNonce, clientNonce, requestHash);
        } catch (IOException e) {
            return errorResponse(IO_FAILURE, 0, sanitize(e.getMessage(), operator, "Inbox request failed."),
                    key, serverNonce, clientNonce, requestHash);
        } catch (RuntimeException e) {
            return errorResponse(IO_FAILURE, 0, "Inbox request failed (" + e.getClass().getSimpleName() + ").",
                    key, serverNonce, clientNonce, requestHash);
        }
        if (body == null) {
            return errorResponse(IO_FAILURE, 0, "Inbox broker handler returned no response.",
                    key, serverNonce, clientNonce, requestHash);
        }
        if (body.length > MAX_RESPONSE_BODY) {
            return errorResponse(IO_FAILURE, 0, "Inbox broker response exceeds " + MAX_RESPONSE_BODY + " bytes.",
                    key, serverNonce, clientNonce, requestHash);
        }
        return encodeResponse(OK, 0, body, key, serverNonce, clientNonce, requestHash);
    }

    private static byte[] errorResponse(int status, int sequence, String message, byte[] key, byte[] serverNonce,
                                        byte[] clientNonce, byte[] requestHash) throws IOException {
        return encodeResponse(status, sequence, message.getBytes(UTF_8), key, serverNonce, clientNonce, requestHash);
    }

    /** {@code key} is non-null only for an authorized mutation; only then is a response proof emitted. */
    private static byte[] encodeResponse(int status, int sequence, byte[] body, byte[] key, byte[] serverNonce,
                                         byte[] clientNonce, byte[] requestHash) throws IOException {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream(body.length + 64);
        DataOutputStream data = new DataOutputStream(buffer);
        data.write(MAGIC_RESPONSE);
        data.writeByte(status);
        data.writeInt(sequence);
        data.writeInt(body.length);
        data.write(body);
        data.flush();
        if (key == null) {
            data.writeByte(0);
        } else {
            byte[] signed = buffer.toByteArray();
            data.writeByte(1);
            data.write(responseMac(key, serverNonce, clientNonce, requestHash, signed, signed.length));
        }
        data.flush();
        return buffer.toByteArray();
    }

    private static byte[] responseMac(byte[] key, byte[] serverNonce, byte[] clientNonce, byte[] requestHash,
                                      byte[] response, int signedLength) {
        Mac mac = mac(key);
        mac.update(RESPONSE_DOMAIN);
        mac.update(serverNonce);
        mac.update(clientNonce);
        mac.update(requestHash);
        mac.update(response, 0, signedLength);
        return mac.doFinal();
    }

    private static byte[] decodeResponse(byte[] payload, byte[] key, byte[] serverNonce, byte[] clientNonce,
                                         byte[] requestHash, TaskInboxStore.OperatorCredential operator)
            throws IOException {
        Reader reader = new Reader(payload);
        reader.expect(MAGIC_RESPONSE);
        int status = reader.u8();
        int sequence = reader.i32();
        int length = reader.i32();
        if (length < 0 || length > MAX_RESPONSE_BODY) throw malformed();
        byte[] body = reader.bytes(length);
        int signedLength = reader.position();
        byte[] proof = switch (reader.u8()) {
            case 0 -> null;
            case 1 -> reader.bytes(MAC_BYTES);
            default -> throw malformed();
        };
        reader.end();
        boolean verified = false;
        if (proof != null) {
            if (key == null) throw malformed();
            byte[] expected = responseMac(key, serverNonce, clientNonce, requestHash, payload, signedLength);
            if (!MessageDigest.isEqual(expected, proof)) {
                throw new ProtocolException("Inbox broker response failed verification.");
            }
            verified = true;
        }
        // Only pre-authorization rejections may arrive unproven for a mutation; they claim no effect.
        if (key != null && !verified && status != AUTH_FAILED && status != BAD_REQUEST) {
            throw new ProtocolException("Inbox broker response could not be verified.");
        }
        if (status == OK) return body;
        String message;
        if (key != null && !verified) {
            // An unproven endpoint may have relayed the request and suppressed the real receipt, and its
            // body is unauthenticated, so report fixed local text instead of echoing it.
            message = (status == AUTH_FAILED
                    ? "Operator authorization failed: the inbox broker rejected the request."
                    : "Inbox broker rejected the request as invalid.")
                    + " The rejection was not signed by the broker, so the request may still have been"
                    + " recorded; check the inbox status before retrying.";
        } else {
            message = sanitize(new String(body, UTF_8), operator, "Inbox broker request failed.");
        }
        switch (status) {
            case ILLEGAL_ARGUMENT, AUTH_FAILED, BAD_REQUEST -> throw new IllegalArgumentException(message);
            case IO_FAILURE -> throw new IOException(message);
            case MIRROR_STALE -> {
                if (sequence < 1) throw malformed();
                throw new TaskInboxStore.MirrorStaleException(sequence, message, null);
            }
            default -> throw malformed();
        }
    }

    private static byte[] encodeRequestBody(Operation operation, byte[] clientNonce, String runId, Request request)
            throws IOException {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        DataOutputStream data = new DataOutputStream(buffer);
        data.write(MAGIC_REQUEST);
        data.writeByte(operation.code);
        data.write(clientNonce);
        writeString(data, runId, MAX_ID_BYTES);
        writeString(data, request.taskId(), MAX_ID_BYTES);
        data.writeInt(request.sequence());
        writeString(data, request.instruction(), MAX_INSTRUCTION_BYTES);
        data.flush();
        byte[] body = buffer.toByteArray();
        if (body.length + 1 + MAC_BYTES > MAX_REQUEST_BYTES) {
            throw new IllegalArgumentException("Inbox broker request exceeds " + MAX_REQUEST_BYTES + " bytes.");
        }
        return body;
    }

    private static DecodedRequest decodeRequest(byte[] payload) throws ProtocolException {
        Reader reader = new Reader(payload);
        reader.expect(MAGIC_REQUEST);
        Operation operation = Operation.fromCode(reader.u8());
        byte[] clientNonce = reader.bytes(NONCE_BYTES);
        String run = reader.string(MAX_ID_BYTES);
        String taskId = reader.string(MAX_ID_BYTES);
        int sequence = reader.i32();
        String instruction = reader.string(MAX_INSTRUCTION_BYTES);
        int signedLength = reader.position();
        byte[] mac = switch (reader.u8()) {
            case 0 -> null;
            case 1 -> reader.bytes(MAC_BYTES);
            default -> throw malformed();
        };
        reader.end();
        if (run == null) throw malformed();
        return new DecodedRequest(operation, clientNonce, run, taskId, sequence, instruction, signedLength, mac);
    }

    /** Shape rules shared by client and server; messages never echo request content. */
    private static void validateRequest(Request request) {
        if (request == null || request.operation() == null) {
            throw new IllegalArgumentException("Inbox broker request requires an operation.");
        }
        Operation operation = request.operation();
        if (operation == Operation.STATUSES) {
            if (request.taskId() != null) {
                throw new IllegalArgumentException("Inbox statuses request must not name a task.");
            }
        } else if (!TaskInboxStore.validId(request.taskId())) {
            throw new IllegalArgumentException(
                    "Invalid taskId: use letters, digits, '_', '-' or '.', without traversal segments.");
        }
        if (operation == Operation.WITHDRAW) {
            if (request.sequence() < 1) {
                throw new IllegalArgumentException("Directive sequence must be a positive number.");
            }
        } else if (request.sequence() != 0) {
            throw new IllegalArgumentException("Only withdraw requests carry a directive sequence.");
        }
        if (operation == Operation.APPEND) {
            if (request.instruction() == null) {
                throw new IllegalArgumentException("Inbox instruction must not be blank.");
            }
        } else if (request.instruction() != null) {
            throw new IllegalArgumentException("Only append requests carry an instruction.");
        }
    }

    private static byte[] parseHello(byte[] hello) throws ProtocolException {
        Reader reader = new Reader(hello);
        reader.expect(MAGIC_HELLO);
        byte[] nonce = reader.bytes(NONCE_BYTES);
        reader.end();
        return nonce;
    }

    private static void writeString(DataOutputStream out, String value, int maxBytes) throws IOException {
        if (value == null) {
            out.writeInt(-1);
            return;
        }
        byte[] bytes;
        try {
            ByteBuffer encoded = UTF_8.newEncoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .encode(CharBuffer.wrap(value));
            bytes = new byte[encoded.remaining()];
            encoded.get(bytes);
        } catch (CharacterCodingException e) {
            throw new IllegalArgumentException("Inbox broker request text is not valid Unicode.");
        }
        if (bytes.length > maxBytes) {
            throw new IllegalArgumentException("Inbox broker request text exceeds " + maxBytes + " bytes.");
        }
        out.writeInt(bytes.length);
        out.write(bytes);
    }

    private static void writeFrame(OutputStream out, byte[] payload) throws IOException {
        out.write(ByteBuffer.allocate(4).putInt(payload.length).array());
        out.write(payload);
    }

    private static byte[] readFrame(InputStream in, Socket socket, long deadline, int maxBytes) throws IOException {
        byte[] header = new byte[4];
        readFully(in, socket, header, deadline);
        int length = ByteBuffer.wrap(header).getInt();
        if (length < 0 || length > maxBytes) throw new ProtocolException("Inbox broker frame exceeds its limit.");
        byte[] payload = new byte[length];
        readFully(in, socket, payload, deadline);
        return payload;
    }

    /** Reads under one total deadline: every read gets only the time left, so trickling cannot extend it. */
    private static void readFully(InputStream in, Socket socket, byte[] buffer, long deadline) throws IOException {
        int offset = 0;
        while (offset < buffer.length) {
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0) throw new SocketTimeoutException("Inbox broker read deadline exceeded.");
            socket.setSoTimeout((int) Math.max(1, Math.min(Integer.MAX_VALUE, TimeUnit.NANOSECONDS.toMillis(remaining))));
            int read = in.read(buffer, offset, buffer.length - offset);
            if (read < 0) throw new EOFException("Inbox broker connection closed.");
            offset += read;
        }
    }

    private static byte[] deriveKey(TaskInboxStore.OperatorCredential operator, String runId) {
        Mac mac = mac(operator.value().getBytes(US_ASCII));
        mac.update(KEY_DOMAIN);
        mac.update(runId.getBytes(US_ASCII));
        return mac.doFinal();
    }

    private static Mac mac(byte[] key) {
        try {
            Mac mac = Mac.getInstance(HMAC);
            mac.init(new SecretKeySpec(key, HMAC));
            return mac;
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("HMAC-SHA256 is unavailable", e);
        }
    }

    private static byte[] sha256(byte[] data) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(data);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is unavailable", e);
        }
    }

    private static byte[] randomBytes(int size) {
        byte[] bytes = new byte[size];
        RANDOM.nextBytes(bytes);
        return bytes;
    }

    private static InetAddress loopback() throws IOException {
        return InetAddress.getByAddress("localhost", new byte[] {127, 0, 0, 1});
    }

    /** One line, no control or format characters, bounded length, operator token redacted. */
    static String sanitize(String text, TaskInboxStore.OperatorCredential operator, String fallback) {
        String value = text == null ? "" : text;
        if (operator != null) value = value.replace(operator.value(), "[redacted]");
        value = truncateChars(value, MAX_ERROR_CODE_POINTS * 4);
        value = UNSAFE_TEXT.matcher(value).replaceAll(" ").strip();
        if (value.codePointCount(0, value.length()) > MAX_ERROR_CODE_POINTS) {
            value = value.substring(0, value.offsetByCodePoints(0, MAX_ERROR_CODE_POINTS)).strip();
        }
        return value.isEmpty() ? fallback : value;
    }

    private static String truncateChars(String value, int maxChars) {
        if (value.length() <= maxChars) return value;
        int end = maxChars;
        if (Character.isHighSurrogate(value.charAt(end - 1))) end--;
        return value.substring(0, end);
    }

    private static void closeQuietly(AutoCloseable closeable) {
        try {
            closeable.close();
        } catch (Exception ignored) {
            // Best effort during cleanup.
        }
    }

    private static ProtocolException malformed() {
        return new ProtocolException("Malformed inbox broker message.");
    }

    /** Strict bounds-checked reader for broker frames. */
    private static final class Reader {
        private final byte[] data;
        private int position;

        Reader(byte[] data) {
            this.data = data;
        }

        void expect(byte[] magic) throws ProtocolException {
            if (!Arrays.equals(bytes(magic.length), magic)) throw malformed();
        }

        int u8() throws ProtocolException {
            require(1);
            return data[position++] & 0xff;
        }

        int i32() throws ProtocolException {
            require(4);
            int value = ((data[position] & 0xff) << 24) | ((data[position + 1] & 0xff) << 16)
                    | ((data[position + 2] & 0xff) << 8) | (data[position + 3] & 0xff);
            position += 4;
            return value;
        }

        byte[] bytes(int length) throws ProtocolException {
            if (length < 0) throw malformed();
            require(length);
            byte[] out = Arrays.copyOfRange(data, position, position + length);
            position += length;
            return out;
        }

        String string(int maxBytes) throws ProtocolException {
            int length = i32();
            if (length == -1) return null;
            if (length < 0 || length > maxBytes) throw malformed();
            require(length);
            String value;
            try {
                value = UTF_8.newDecoder()
                        .onMalformedInput(CodingErrorAction.REPORT)
                        .onUnmappableCharacter(CodingErrorAction.REPORT)
                        .decode(ByteBuffer.wrap(data, position, length))
                        .toString();
            } catch (CharacterCodingException e) {
                throw malformed();
            }
            position += length;
            return value;
        }

        int position() {
            return position;
        }

        void end() throws ProtocolException {
            if (position != data.length) throw malformed();
        }

        private void require(int length) throws ProtocolException {
            if (length > data.length - position) throw malformed();
        }
    }
}

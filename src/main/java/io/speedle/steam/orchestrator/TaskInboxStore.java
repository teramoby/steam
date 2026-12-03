package io.speedle.steam.orchestrator;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static java.nio.file.StandardCopyOption.ATOMIC_MOVE;
import static java.nio.file.StandardCopyOption.REPLACE_EXISTING;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import io.speedle.steam.agent.PromptRulesLoader;
import io.speedle.steam.util.ChildEnvironment;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.ConnectException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.SortedSet;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import java.util.stream.IntStream;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * Durable coordinator directives and worker acknowledgments.
 *
 * <p>The per-run signing key, the operator verifier, the registered task IDs and the digest of every
 * task journal live only in the memory of the JVM that started the run, shared by every store instance
 * of that JVM for the same workspace, key directory and run. No key or verifier is ever written. The
 * signed journals live in an owner-only directory outside the workspace; every trusted read compares
 * the journal with the in-memory digest under the task lock and fails closed on any difference.
 *
 * <p>Other processes reach a live run through {@link TaskInboxBroker}, whose loopback port is the only
 * value published next to the journals. Signing (append, withdraw) requires operator proof. Inspection
 * ({@link #status}, {@link #statuses}) and mirror repair ({@link #rematerializeMirror}) need no token:
 * the run's JVM verifies the journal and ACK proofs and returns the result, and repair only rewrites
 * the mirror from the verified journal. These public replies are not authenticated, so they are
 * advisory if another same-user process tampers with the broker descriptor. Without a live broker
 * these reads fail; the public mirror is never parsed as a status.
 */
public final class TaskInboxStore {
    private static final String LATEST_RUN = "latest-run.txt";
    private static final String INBOX_SUFFIX = ".inbox.md";
    private static final String ACK_SUFFIX = ".inbox-ack.md";
    private static final String LEDGER_SUFFIX = ".directives";
    /** Loopback port of the live run's broker; never holds key, verifier or token material. */
    static final String BROKER_DESCRIPTOR = "broker.port";
    // Files from earlier releases, removed (never opened) when a stale ledger is retired.
    private static final List<String> LEGACY_LEDGER_FILES = List.of("operator.verifier");
    private static final String LEGACY_LOCK_SUFFIX = ".inbox.lock";
    private static final Pattern ID = Pattern.compile("[a-zA-Z0-9_][a-zA-Z0-9_.-]{0,127}");
    private static final Pattern PORT = Pattern.compile("[1-9][0-9]{0,4}\n");
    private static final Pattern MESSAGE = Pattern.compile(
            "^([1-9][0-9]*)\\. (\\S+) \\[token:([0-9a-f]{16})\\] \\[sig:([0-9a-f]{64})\\] (.+)$");
    private static final Pattern WITHDRAW = Pattern.compile(
            "^withdraw ([1-9][0-9]*) (\\S+) \\[sig:([0-9a-f]{64})\\]$");
    private static final Pattern CLOSED = Pattern.compile("^closed (\\S+) \\[sig:([0-9a-f]{64})\\]$");
    /**
     * Worker ACK line: {@code ACK <seq> <token> <UTC-ISO> [proof:<hmac>] <summary>}. The proof is a
     * per-message HMAC keyed by the task's ACK capability; the capability itself is never written.
     */
    private static final Pattern ACK = Pattern.compile(
            "^ACK ([1-9][0-9]{0,9}) ([0-9a-f]{16}) (\\S+) \\[proof:([0-9a-f]{64})\\](?: (.*))?$");
    private static final Pattern CAPABILITY = Pattern.compile("[0-9a-f]{64}");
    private static final String ACK_CAPABILITY_DOMAIN = "\u0000steam-inbox-ack-capability-v1\n";
    private static final String ACK_PROOF_DOMAIN = "\u0000steam-inbox-ack-proof-v1\n";
    /** Maximum ACK summary length in code points, after normalization to one line. */
    public static final int MAX_ACK_SUMMARY = 500;
    private static final int MAX_ACK_FILE_BYTES = 1 << 20;
    private static final int MAX_MIRROR_BYTES = 8 << 20;
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final HexFormat HEX = HexFormat.of();
    private static final String HMAC = "HmacSHA256";
    private static final int KEY_BYTES = 32;
    // FileChannel rejects overlapping locks in the same JVM, even across store instances.
    private static final Object[] JVM_LOCKS = IntStream.range(0, 64).mapToObj(i -> new Object()).toArray();
    private static final ObjectMapper WIRE = new ObjectMapper().registerModule(new JavaTimeModule())
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
    /** Live runs of this JVM; the only place their keys, verifiers and journal digests exist. */
    private static final Map<Scope, LiveRun> LIVE_RUNS = new ConcurrentHashMap<>();
    /** Longest a broker request waits for a task lock; below the broker's shutdown grace period. */
    static final long BROKER_LOCK_WAIT_MILLIS = 2_000;

    private final Path workspace;
    private final Path keyDir;
    private final boolean external;

    public TaskInboxStore(Path workspace) {
        this(workspace, defaultKeyDirectory());
    }

    public TaskInboxStore(Path workspace, Path keyDir) {
        this(workspace, keyDir, false);
    }

    /** Test seam: {@code external} ignores this JVM's live runs, as another process would. */
    TaskInboxStore(Path workspace, Path keyDir, boolean external) {
        this.workspace = workspace.toAbsolutePath().normalize();
        this.keyDir = keyDir.toAbsolutePath().normalize();
        this.external = external;
    }

    /**
     * Trusted config home for inbox state: the optional {@code steam.config.home} JVM property, then
     * {@code XDG_CONFIG_HOME}, then {@code ~/.config}. Worker isolation uses the same resolver.
     */
    public static Path defaultConfigHome() {
        return PromptRulesLoader.defaultConfigHome();
    }

    /** Owner-only directory holding run journals and broker port descriptors (never keys). */
    public static Path defaultKeyDirectory() {
        return defaultConfigHome().resolve("steam").resolve("inbox-keys");
    }

    public record InboxMessage(int sequence, Instant timestampUtc, String instruction) {}
    public record InboxAck(int sequence, String timestampText, String summary) {}

    /**
     * Snapshot of one task inbox. {@code messages} lists every signed directive in sequence order,
     * including withdrawn ones; {@code pending} excludes ACKed and withdrawn directives.
     */
    public record InboxStatus(String runId, String taskId, Path inboxPath, Path ackPath,
                              List<InboxMessage> messages, Map<Integer, InboxAck> acks,
                              List<InboxMessage> pending, Set<Integer> withdrawn, boolean closed) {
        public InboxStatus {
            withdrawn = withdrawn == null ? Set.of() : Set.copyOf(withdrawn);
        }

        public InboxStatus(String runId, String taskId, Path inboxPath, Path ackPath,
                           List<InboxMessage> messages, Map<Integer, InboxAck> acks, List<InboxMessage> pending) {
            this(runId, taskId, inboxPath, ackPath, messages, acks, pending, Set.of(), false);
        }

        /** Directives still in force (not withdrawn), in sequence order. */
        public List<InboxMessage> active() {
            return messages.stream().filter(message -> !withdrawn.contains(message.sequence())).toList();
        }

        public boolean isWithdrawn(int sequence) {
            return withdrawn.contains(sequence);
        }
    }

    /** Outcome of {@link #withdraw}; {@code alreadyWithdrawn} marks an idempotent repeat. */
    public record WithdrawResult(int sequence, Instant timestampUtc, boolean alreadyWithdrawn) {}

    /** ACK appended by {@link #writeWorkerAck}; carries no capability or proof material. */
    public record WorkerAck(String runId, String taskId, int sequence, Path ackPath) {}

    /**
     * The ledger already holds the record for {@link #sequence()}, but the workspace mirror could not
     * be refreshed. Retrying must not sign a new record; {@code steam inbox} rebuilds the mirror.
     */
    public static final class MirrorStaleException extends IOException {
        private static final long serialVersionUID = 1L;
        private final int sequence;

        MirrorStaleException(int sequence, String message, Throwable cause) {
            super(message, cause);
            this.sequence = sequence;
        }

        /** Sequence of the directive whose record is durably persisted in the ledger. */
        public int sequence() {
            return sequence;
        }
    }

    /**
     * Operator proof for signing directives and withdrawals. The value is never rendered by
     * {@link #toString()} and must never be placed in argv, prompts, logs or repository files.
     */
    public static final class OperatorCredential {
        public static final int MIN_LENGTH = 32;
        public static final int MAX_LENGTH = 1024;
        private final String value;

        private OperatorCredential(String value) {
            this.value = value;
        }

        /**
         * Validates a supplied token: 32-1024 visible ASCII characters, surrounding whitespace removed.
         * The error message never echoes the value.
         */
        public static OperatorCredential of(String raw) {
            String token = raw == null ? "" : raw.strip();
            if (token.length() < MIN_LENGTH || token.length() > MAX_LENGTH
                    || token.chars().anyMatch(c -> c < 0x21 || c > 0x7e)) {
                throw new IllegalArgumentException("Operator token must be " + MIN_LENGTH + "-" + MAX_LENGTH
                        + " visible ASCII characters (for example 64 hex digits from a secure random source).");
            }
            return new OperatorCredential(token);
        }

        /** A fresh in-process credential (256 bits) that is never shown or persisted. */
        public static OperatorCredential generate() {
            return new OperatorCredential(HEX.formatHex(randomBytes(32)));
        }

        String value() {
            return value;
        }

        @Override
        public String toString() {
            return "OperatorCredential[redacted]";
        }
    }

    /** Task-scoped operations that are only valid while {@link #withTaskLock} holds the task lock. */
    public interface LockedTask {
        InboxStatus status() throws IOException;

        /** Durably closes the task inbox; later appends and withdrawals are rejected. Idempotent. */
        void close() throws IOException;
    }

    @FunctionalInterface
    public interface LockedAction<T> {
        T run(LockedTask task) throws IOException;
    }

    private record StoredMessage(InboxMessage message, String token) {}

    private record LedgerState(List<StoredMessage> entries, Map<Integer, Instant> withdrawn, boolean closed) {
        Map<Integer, String> tokens() {
            Map<Integer, String> tokens = new LinkedHashMap<>();
            entries.forEach(entry -> tokens.put(entry.message().sequence(), entry.token()));
            return tokens;
        }
    }

    /** Identity of a live run: real workspace, key directory and run ID. */
    private record Scope(Path workspace, Path keyDir, String runId) {}

    /** In-memory trusted state of a run started by this JVM. */
    private static final class LiveRun {
        final String runId;
        final byte[] key;
        final byte[] operatorVerifier;
        final SortedSet<String> taskIds;
        final Path ledger;
        final Object ledgerKey;
        final Map<String, ReentrantLock> locks;
        final Map<String, byte[]> digests = new ConcurrentHashMap<>();
        volatile TaskInboxBroker broker;
        volatile boolean retired;

        LiveRun(String runId, byte[] key, OperatorCredential operator, SortedSet<String> taskIds, Path ledger,
                Object ledgerKey) throws IOException {
            this.runId = runId;
            this.key = key;
            this.taskIds = Collections.unmodifiableSortedSet(new TreeSet<>(taskIds));
            this.ledger = ledger;
            this.ledgerKey = ledgerKey;
            Map<String, ReentrantLock> locks = new LinkedHashMap<>();
            taskIds.forEach(id -> locks.put(id, new ReentrantLock()));
            this.locks = Map.copyOf(locks);
            this.operatorVerifier = operator == null ? null : operatorVerifier(mac(), runId, operator);
        }

        Mac mac() throws IOException {
            try {
                Mac mac = Mac.getInstance(HMAC);
                mac.init(new SecretKeySpec(key, HMAC));
                return mac;
            } catch (GeneralSecurityException e) {
                throw new IOException("Could not initialize inbox signing", e);
            }
        }
    }

    /** Wire DTO of one task status; paths are recomputed by the receiver. */
    record StatusDto(String taskId, List<InboxMessage> messages, List<InboxAck> acks, List<Integer> withdrawn,
                     boolean closed) {}

    /** Starts a run without an operator verifier: signing fails closed for this run. */
    public void startRun(String runId, List<String> taskIds) throws IOException {
        startRun(runId, taskIds, null, false);
    }

    /** Same as {@code startRun(runId, taskIds, operator, false)}. */
    public void startRun(String runId, List<String> taskIds, OperatorCredential operator) throws IOException {
        startRun(runId, taskIds, operator, false);
    }

    /**
     * Registers a run and its task inboxes. The signing key and, when {@code operator} is non-null,
     * the operator verifier are kept in this JVM's memory only. A loopback broker serves public status
     * and mirror repair to other processes, and signing to those that hold {@code operator}.
     *
     * <p>With {@code brokerRequired} the broker must start: {@code operator} is mandatory and any bind
     * or publish failure is thrown after the run is retired. Otherwise a broker failure only leaves the
     * run without outside access; in-process use of the store is unaffected.
     */
    public void startRun(String runId, List<String> taskIds, OperatorCredential operator, boolean brokerRequired)
            throws IOException {
        validateId(runId, "runId");
        taskIds.forEach(id -> validateId(id, "taskId"));
        if (brokerRequired && operator == null) {
            throw new IllegalArgumentException("An operator credential is required when the inbox broker is required.");
        }
        Path run = runsDirectory(true).resolve(runId);
        Files.createDirectory(run);
        prepareKeyDirectory();
        Path ledger = ledgerDirectory(runId);
        Files.createDirectory(ledger);
        Scope scope = scope(runId);
        LiveRun live = null;
        boolean registered = false;
        boolean published = false;
        try {
            live = new LiveRun(runId, randomBytes(KEY_BYTES), operator, new TreeSet<>(taskIds), ledger,
                    Files.readAttributes(ledger, BasicFileAttributes.class, NOFOLLOW_LINKS).fileKey());
            if (LIVE_RUNS.putIfAbsent(scope, live) != null) throw new FileAlreadyExistsException(runId);
            registered = true;
            for (String taskId : live.taskIds) {
                createOwnerOnlyFile(ledger.resolve(taskId + LEDGER_SUFFIX));
                live.digests.put(taskId, digest(""));
                Files.createFile(run.resolve(taskId + INBOX_SUFFIX));
            }
            startBroker(live, operator, brokerRequired);
            atomicWrite(run.getParent().resolve(LATEST_RUN), runId + "\n");
            published = true;
        } finally {
            if (!published) {
                if (registered) retire(scope, live);
                else removeLedger(ledger);
            }
        }
    }

    /**
     * Binds the run's broker and publishes its port. A failure closes the broker and removes the
     * descriptor; it is rethrown only when {@code required}.
     */
    private void startBroker(LiveRun live, OperatorCredential operator, boolean required) throws IOException {
        Path descriptor = live.ledger.resolve(BROKER_DESCRIPTOR);
        TaskInboxBroker broker = null;
        try {
            broker = new TaskInboxBroker(live.runId, operator, request -> serve(live, operator, request));
            atomicWrite(descriptor, broker.port() + "\n");
            live.broker = broker;
        } catch (IOException e) {
            if (broker != null) broker.close();
            try {
                Files.deleteIfExists(descriptor);
            } catch (IOException cleanup) {
                e.addSuppressed(cleanup);
            }
            if (required) throw e;
            // Not required: the run stays usable in this process, without outside access.
        }
    }

    /**
     * Retire trusted run state: the broker, its descriptor, the journals and this JVM's registration.
     * The run is marked retired first so later lock holders fail; once every task lock has been
     * acquired (all earlier holders drained) the in-memory key and verifier are wiped. The workspace
     * mirrors are left for reference only.
     */
    public void finishRun(String runId) throws IOException {
        Scope scope = scope(validateId(runId, "runId"));
        LiveRun live = LIVE_RUNS.get(scope);
        if (live != null) {
            retire(scope, live);
        } else {
            removeLedger(ledgerDirectory(runId));
        }
    }

    private static void retire(Scope scope, LiveRun live) throws IOException {
        live.retired = true;
        IOException failure = null;
        try {
            try {
                Files.deleteIfExists(live.ledger.resolve(BROKER_DESCRIPTOR));
            } catch (IOException e) {
                failure = e;
            }
            TaskInboxBroker broker = live.broker;
            live.broker = null;
            if (broker != null) broker.close();
            for (String taskId : live.taskIds) {
                ReentrantLock lock = live.locks.get(taskId);
                lock.lock();
                try {
                    Files.deleteIfExists(live.ledger.resolve(taskId + LEDGER_SUFFIX));
                } catch (IOException e) {
                    failure = addFailure(failure, e);
                } finally {
                    lock.unlock();
                }
            }
            // Every holder that entered before retirement has left; later holders see `retired`.
            Arrays.fill(live.key, (byte) 0);
            if (live.operatorVerifier != null) Arrays.fill(live.operatorVerifier, (byte) 0);
            live.digests.clear();
            try {
                Files.deleteIfExists(live.ledger);
            } catch (IOException e) {
                failure = addFailure(failure, e);
            }
        } finally {
            LIVE_RUNS.remove(scope, live);
        }
        if (failure != null) throw failure;
    }

    private static IOException addFailure(IOException failure, IOException next) {
        if (failure == null) return next;
        failure.addSuppressed(next);
        return failure;
    }

    /** Removes a ledger left without live state (for example by a crashed run); never opens files. */
    private static void removeLedger(Path ledger) throws IOException {
        if (Files.notExists(ledger, NOFOLLOW_LINKS)) return;
        if (!Files.isDirectory(ledger, NOFOLLOW_LINKS)) throw new IOException("Not a regular inbox directory: " + ledger);
        try (var files = Files.newDirectoryStream(ledger)) {
            for (Path file : files) {
                String name = file.getFileName().toString();
                if (name.endsWith(LEDGER_SUFFIX) || name.endsWith(LEGACY_LOCK_SUFFIX)
                        || name.equals(BROKER_DESCRIPTOR) || LEGACY_LEDGER_FILES.contains(name)) {
                    Files.delete(file);
                }
            }
        }
        Files.delete(ledger);
    }

    public String resolveRunId(String runId) throws IOException {
        if (runId != null) {
            return validateId(runId, "runId");
        }
        Path latest = runsDirectory(false).resolve(LATEST_RUN);
        String id = readFile(latest).strip();
        if (id.isEmpty()) {
            throw new IllegalArgumentException("No latest run found. Start a run or specify --run <runId>.");
        }
        return validateId(id, "runId");
    }

    /**
     * Signs and records a directive. Requires operator proof for the run, verified inside the task
     * lock together with the closed state; sequences are monotonic and never reused.
     */
    public InboxMessage append(String runId, String taskId, String instruction, OperatorCredential operator)
            throws IOException {
        validateId(taskId, "taskId");
        String text = singleLine(instruction);
        if (text.isBlank()) {
            throw new IllegalArgumentException("Inbox instruction must not be blank.");
        }
        inboxPath(runId, taskId);
        LiveRun live = live(runId);
        if (live == null) {
            if (operator == null) throw proofRequired(runId);
            return remote(runId, operator, new TaskInboxBroker.Request(TaskInboxBroker.Operation.APPEND, taskId, 0,
                    text), InboxMessage.class);
        }
        return appendLocal(live, taskId, text, operator, false);
    }

    private InboxMessage appendLocal(LiveRun live, String taskId, String instruction, OperatorCredential operator,
                                     boolean brokered) throws IOException {
        requireTask(live, taskId);
        String text = singleLine(instruction);
        if (text.isBlank()) {
            throw new IllegalArgumentException("Inbox instruction must not be blank.");
        }
        String runId = live.runId;
        return lockTask(live, taskId, brokered, () -> {
            Mac mac = live.mac();
            verifyOperator(live, mac, operator);
            String content = readJournal(live, taskId);
            LedgerState state = parseLedger(content, mac, runId, taskId);
            requireOpen(state, runId, taskId);
            int sequence = Math.incrementExact(state.entries().size());
            InboxMessage message = new InboxMessage(sequence, Instant.now(), text);
            String token = HEX.formatHex(randomBytes(8));
            String sig = HEX.formatHex(sign(mac, runId, taskId, sequence, token, text));
            String updated = content + sequence + ". " + message.timestampUtc()
                    + " [token:" + token + "] [sig:" + sig + "] " + text + "\n";
            writeJournal(live, taskId, updated);
            // Regenerate the mirror from trusted records, never from worker-edited content.
            writeMirror(runId, taskId, updated, sequence, false,
                    "Directive #" + sequence + " was recorded but could not be mirrored for " + runId + "/" + taskId);
            return message;
        });
    }

    /**
     * Withdraws a pending (unACKed) directive with a signed ledger record. Repeating the withdrawal
     * returns the recorded state without signing a new record, and regenerates a stale or missing
     * mirror. ACKed or unknown directives, closed inboxes and missing or wrong operator proof are
     * rejected. A mirror failure raises {@link MirrorStaleException} with the persisted sequence.
     */
    public WithdrawResult withdraw(String runId, String taskId, int sequence, OperatorCredential operator)
            throws IOException {
        validateId(taskId, "taskId");
        if (sequence < 1) {
            throw new IllegalArgumentException("Directive sequence must be a positive number.");
        }
        inboxPath(runId, taskId);
        LiveRun live = live(runId);
        if (live == null) {
            if (operator == null) throw proofRequired(runId);
            return remote(runId, operator, new TaskInboxBroker.Request(TaskInboxBroker.Operation.WITHDRAW, taskId,
                    sequence, null), WithdrawResult.class);
        }
        return withdrawLocal(live, taskId, sequence, operator, false);
    }

    private WithdrawResult withdrawLocal(LiveRun live, String taskId, int sequence, OperatorCredential operator,
                                         boolean brokered) throws IOException {
        requireTask(live, taskId);
        if (sequence < 1) {
            throw new IllegalArgumentException("Directive sequence must be a positive number.");
        }
        String runId = live.runId;
        Path inbox = registeredRun(runId).resolve(taskId + INBOX_SUFFIX);
        return lockTask(live, taskId, brokered, () -> {
            Mac mac = live.mac();
            verifyOperator(live, mac, operator);
            String content = readJournal(live, taskId);
            LedgerState state = parseLedger(content, mac, runId, taskId);
            requireOpen(state, runId, taskId);
            if (sequence > state.entries().size()) {
                throw new IllegalArgumentException("Unknown directive #" + sequence + " for " + runId + "/" + taskId);
            }
            Instant previous = state.withdrawn().get(sequence);
            if (previous != null) {
                // Idempotent repeat: never re-sign, but repair a mirror an earlier attempt left stale.
                writeMirror(runId, taskId, content, sequence, true, "Withdrawal of directive #" + sequence
                        + " is already recorded but the mirror could not be regenerated for " + runId + "/" + taskId);
                return new WithdrawResult(sequence, previous, true);
            }
            Map<Integer, InboxAck> acks = parseAcks(readAckFile(inbox.resolveSibling(taskId + ACK_SUFFIX)),
                    state.tokens(), ackCapability(mac, runId, taskId), runId, taskId);
            if (acks.containsKey(sequence)) {
                throw new IllegalArgumentException("Directive #" + sequence + " is already acknowledged and cannot be withdrawn.");
            }
            Instant now = Instant.now();
            String sig = HEX.formatHex(signWithdraw(mac, runId, taskId, sequence, now.toString()));
            String updated = content + "withdraw " + sequence + " " + now + " [sig:" + sig + "]\n";
            writeJournal(live, taskId, updated);
            writeMirror(runId, taskId, updated, sequence, false, "Withdrawal of directive #" + sequence
                    + " was recorded but could not be mirrored for " + runId + "/" + taskId);
            return new WithdrawResult(sequence, now, false);
        });
    }

    /** Writes the mirror from trusted ledger content; failures report the already persisted sequence. */
    private void writeMirror(String runId, String taskId, String content, int sequence, boolean onlyIfStale,
                             String failure) throws MirrorStaleException {
        try {
            Path mirror = registeredRun(runId).resolve(taskId + INBOX_SUFFIX);
            if (!onlyIfStale || !content.equals(readFile(mirror))) atomicWrite(mirror, content);
        } catch (IOException | IllegalArgumentException e) {
            throw new MirrorStaleException(sequence, failure, e);
        }
    }

    /**
     * Rewrites the workspace mirror from the authoritative journal when it is missing or out of sync.
     * From another process the run's broker performs the rebuild; it needs no token because it only
     * copies already-signed journal content and never signs.
     */
    public void rematerializeMirror(String runId, String taskId) throws IOException {
        inboxPath(runId, taskId);
        LiveRun live = live(runId);
        if (live != null) {
            rematerializeLocal(live, taskId, false);
        } else {
            remote(runId, null, new TaskInboxBroker.Request(TaskInboxBroker.Operation.REMATERIALIZE, taskId, 0,
                    null), Boolean.class);
        }
    }

    private void rematerializeLocal(LiveRun live, String taskId, boolean brokered) throws IOException {
        requireTask(live, taskId);
        String runId = live.runId;
        lockTask(live, taskId, brokered, () -> {
            String content = readJournal(live, taskId);
            parseLedger(content, live.mac(), runId, taskId);
            Path mirror = registeredRun(runId).resolve(taskId + INBOX_SUFFIX);
            if (!content.equals(readFile(mirror))) atomicWrite(mirror, content);
            return null;
        });
    }

    /**
     * Verified status of one task: in the run's JVM directly, elsewhere from the run's broker without
     * a token (see the class notes on public replies). Fails when no process serves the run.
     */
    public InboxStatus status(String runId, String taskId) throws IOException {
        inboxPath(runId, taskId);
        LiveRun live = live(runId);
        if (live != null) return statusLocal(live, taskId, false);
        StatusDto dto = remote(runId, null, new TaskInboxBroker.Request(
                TaskInboxBroker.Operation.STATUS, taskId, 0, null), StatusDto.class);
        if (!taskId.equals(dto.taskId())) throw invalidResponse(runId);
        return fromDto(runId, dto);
    }

    private InboxStatus statusLocal(LiveRun live, String taskId, boolean brokered) throws IOException {
        requireTask(live, taskId);
        return lockTask(live, taskId, brokered, () -> readStatus(live, taskId));
    }

    public Path inboxPath(String runId, String taskId) throws IOException {
        validateId(taskId, "taskId");
        Path path = registeredRun(runId).resolve(taskId + INBOX_SUFFIX);
        LiveRun live = live(runId);
        if (live != null) {
            requireTask(live, taskId);
            return path;
        }
        Path ledger = ledgerDirectory(runId);
        if (Files.notExists(ledger, NOFOLLOW_LINKS)) throw unavailableKey(runId);
        if (Files.notExists(ledger.resolve(taskId + LEDGER_SUFFIX), NOFOLLOW_LINKS)) {
            throw unknownTask(runId, taskId);
        }
        return path;
    }

    /** All task statuses of a run; see {@link #status(String, String)}. */
    public List<InboxStatus> statuses(String runId) throws IOException {
        registeredRun(runId);
        LiveRun live = live(runId);
        if (live != null) return statusesLocal(live, false);
        Path ledger = ledgerDirectory(runId);
        if (Files.notExists(ledger, NOFOLLOW_LINKS)) throw unavailableKey(runId);
        StatusDto[] statuses = remote(runId, null, new TaskInboxBroker.Request(
                TaskInboxBroker.Operation.STATUSES, null, 0, null), StatusDto[].class);
        var result = new ArrayList<InboxStatus>();
        for (StatusDto dto : statuses) {
            if (dto == null) throw invalidResponse(runId);
            result.add(fromDto(runId, dto));
        }
        return List.copyOf(result);
    }

    private List<InboxStatus> statusesLocal(LiveRun live, boolean brokered) throws IOException {
        var result = new ArrayList<InboxStatus>();
        for (String taskId : live.taskIds) result.add(statusLocal(live, taskId, brokered));
        return List.copyOf(result);
    }

    /** Serialize a final status check and integration with concurrent directive appends. */
    public <T> T withTaskLock(String runId, String taskId, Supplier<T> action) throws IOException {
        inboxPath(runId, taskId);
        return lockTask(requireLive(runId), taskId, action::get);
    }

    /**
     * Runs {@code action} under the task lock with access to a consistent status and to the durable
     * close operation, so a final pending check, the close and integration cannot interleave with a
     * concurrent append or withdrawal.
     */
    public <T> T withTaskLock(String runId, String taskId, LockedAction<T> action) throws IOException {
        inboxPath(runId, taskId);
        LiveRun live = requireLive(runId);
        boolean[] active = {true};
        LockedTask task = new LockedTask() {
            @Override
            public InboxStatus status() throws IOException {
                requireActive();
                return readStatus(live, taskId);
            }

            @Override
            public void close() throws IOException {
                requireActive();
                Mac mac = live.mac();
                String content = readJournal(live, taskId);
                LedgerState state = parseLedger(content, mac, runId, taskId);
                if (state.closed()) return;
                String now = Instant.now().toString();
                String updated = content + "closed " + now + " [sig:"
                        + HEX.formatHex(signClosed(mac, runId, taskId, now)) + "]\n";
                writeJournal(live, taskId, updated);
                try {
                    atomicWrite(registeredRun(runId).resolve(taskId + INBOX_SUFFIX), updated);
                } catch (IOException | IllegalArgumentException ignored) {
                    // The ledger is authoritative and already durably closed; the mirror is rebuilt on demand.
                }
            }

            private void requireActive() {
                if (!active[0]) throw new IllegalStateException("Task lock is no longer held");
            }
        };
        try {
            return lockTask(live, taskId, () -> action.run(task));
        } finally {
            active[0] = false;
        }
    }

    private Path registeredRun(String runId) throws IOException {
        Path run = directory(runsDirectory(false).resolve(validateId(runId, "runId")), false);
        if (Files.notExists(run, NOFOLLOW_LINKS)) {
            throw new IllegalArgumentException("Unknown inbox run: " + runId);
        }
        return run;
    }

    private Scope scope(String runId) throws IOException {
        return new Scope(workspace.toRealPath(), keyDir, validateId(runId, "runId"));
    }

    /** This JVM's live state for {@code runId}, or {@code null} when the run is served elsewhere. */
    private LiveRun live(String runId) throws IOException {
        return external ? null : LIVE_RUNS.get(scope(runId));
    }

    private LiveRun requireLive(String runId) throws IOException {
        LiveRun live = live(runId);
        if (live == null) throw unavailableKey(runId);
        return live;
    }

    /** Task IDs are fixed when the run starts; journal files appearing later are never trusted. */
    private static void requireTask(LiveRun live, String taskId) {
        validateId(taskId, "taskId");
        if (!live.taskIds.contains(taskId)) throw unknownTask(live.runId, taskId);
    }

    private static IllegalArgumentException unknownTask(String runId, String taskId) {
        return new IllegalArgumentException("Unknown inbox task: " + taskId + " (run " + runId + ")");
    }

    private InboxStatus readStatus(LiveRun live, String taskId) throws IOException {
        String runId = live.runId;
        Path inbox = registeredRun(runId).resolve(taskId + INBOX_SUFFIX);
        Path ack = inbox.resolveSibling(taskId + ACK_SUFFIX);
        Mac mac = live.mac();
        LedgerState state = parseLedger(readJournal(live, taskId), mac, runId, taskId);
        List<InboxMessage> messages = state.entries().stream().map(StoredMessage::message).toList();
        Map<Integer, InboxAck> acks = Map.copyOf(parseAcks(readAckFile(ack), state.tokens(),
                ackCapability(mac, runId, taskId), runId, taskId));
        return snapshot(runId, taskId, inbox, messages, acks, state.withdrawn().keySet(), state.closed());
    }

    private static InboxStatus snapshot(String runId, String taskId, Path inbox, List<InboxMessage> messages,
                                        Map<Integer, InboxAck> acks, Set<Integer> withdrawn, boolean closed) {
        return new InboxStatus(runId, taskId, inbox, inbox.resolveSibling(taskId + ACK_SUFFIX), messages, acks,
                messages.stream().filter(message -> !acks.containsKey(message.sequence())
                        && !withdrawn.contains(message.sequence())).toList(),
                withdrawn, closed);
    }

    private InboxStatus fromDto(String runId, StatusDto dto) throws IOException {
        String taskId = validateId(dto.taskId(), "taskId");
        if ((dto.acks() != null && dto.acks().contains(null))
                || (dto.messages() != null && dto.messages().contains(null))
                || (dto.withdrawn() != null && dto.withdrawn().contains(null))) {
            throw invalidResponse(runId);
        }
        Map<Integer, InboxAck> acks = new LinkedHashMap<>();
        if (dto.acks() != null) dto.acks().forEach(ack -> acks.put(ack.sequence(), ack));
        return snapshot(runId, taskId, registeredRun(runId).resolve(taskId + INBOX_SUFFIX),
                dto.messages() == null ? List.of() : List.copyOf(dto.messages()), Map.copyOf(acks),
                dto.withdrawn() == null ? Set.of() : Set.copyOf(dto.withdrawn()), dto.closed());
    }

    private static StatusDto toDto(InboxStatus status) {
        return new StatusDto(status.taskId(), status.messages(),
                status.acks().values().stream().sorted(Comparator.comparingInt(InboxAck::sequence)).toList(),
                new TreeSet<>(status.withdrawn()).stream().toList(), status.closed());
    }

    /**
     * Broker handler in the run's JVM. Mutations arrive only after the transport has authenticated
     * the operator; failures propagate as exceptions and the transport relays their kind. Task locks
     * are acquired with a bound here so a long-held lock answers "busy" instead of tying up workers.
     */
    private byte[] serve(LiveRun live, OperatorCredential operator, TaskInboxBroker.Request request)
            throws IOException {
        if (request == null || request.operation() == null) {
            throw new IllegalArgumentException("Invalid inbox request.");
        }
        Object result = switch (request.operation()) {
            case APPEND -> appendLocal(live, request.taskId(), request.instruction(), operator, true);
            case WITHDRAW -> withdrawLocal(live, request.taskId(), request.sequence(), operator, true);
            case STATUS -> toDto(statusLocal(live, request.taskId(), true));
            case STATUSES -> statusesLocal(live, true).stream().map(TaskInboxStore::toDto).toList();
            case REMATERIALIZE -> {
                rematerializeLocal(live, request.taskId(), true);
                yield Boolean.TRUE;
            }
        };
        return WIRE.writeValueAsBytes(result);
    }

    /**
     * Sends {@code request} to the run's broker and decodes the result. Handler failures arrive as the
     * transport's {@link MirrorStaleException}, {@link IllegalArgumentException} or {@link IOException}.
     */
    private <T> T remote(String runId, OperatorCredential operator, TaskInboxBroker.Request request,
                         Class<T> type) throws IOException {
        int port = brokerPort(runId);
        byte[] bytes;
        try {
            bytes = TaskInboxBroker.request(port, runId, operator, request);
        } catch (ConnectException e) {
            // Nothing was sent: the descriptor is left over or names a port nobody listens on.
            throw new IOException("Inbox run " + runId + " is not being served (its process may have ended).", e);
        }
        T value;
        try {
            value = WIRE.readValue(bytes, type);
        } catch (IOException e) {
            throw invalidResponse(runId);
        }
        if (value == null) throw invalidResponse(runId);
        return value;
    }

    private static IOException invalidResponse(String runId) {
        return new IOException("Invalid inbox broker response for run " + runId);
    }

    /** Validated loopback port of the run's broker; the descriptor carries nothing else. */
    private int brokerPort(String runId) throws IOException {
        Path ledger = ledgerDirectory(runId);
        if (Files.notExists(ledger, NOFOLLOW_LINKS)) throw unavailableKey(runId);
        Path descriptor = ledger.resolve(BROKER_DESCRIPTOR);
        if (!Files.isRegularFile(descriptor, NOFOLLOW_LINKS)) {
            throw new IllegalArgumentException("Inbox run " + runId + " has no live broker: its process is not "
                    + "running or could not open a loopback port. Use the REPL session or `steam run` process "
                    + "that started it.");
        }
        String text = readBounded(descriptor, 16);
        int port = PORT.matcher(text).matches() ? Integer.parseInt(text.strip()) : 0;
        if (port < 1 || port > 65535) throw new IOException("Invalid inbox broker descriptor for run " + runId);
        return port;
    }

    private static LedgerState parseLedger(String content, Mac mac, String runId, String taskId)
            throws IOException {
        var entries = new ArrayList<StoredMessage>();
        Map<Integer, Instant> withdrawn = new LinkedHashMap<>();
        boolean closed = false;
        for (String line : content.lines().toList()) {
            if (!closed && parseLedgerLine(line, mac, runId, taskId, entries, withdrawn)) {
                continue;
            }
            var close = CLOSED.matcher(line);
            if (!closed && close.matches()) {
                try {
                    Instant.parse(close.group(1));
                    if (MessageDigest.isEqual(signClosed(mac, runId, taskId, close.group(1)),
                            HEX.parseHex(close.group(2)))) {
                        closed = true;
                        continue;
                    }
                } catch (DateTimeParseException ignored) {
                    // Fall through to reject the entire snapshot.
                }
            }
            throw new IOException("Invalid directive ledger for " + runId + "/" + taskId);
        }
        return new LedgerState(List.copyOf(entries), Map.copyOf(withdrawn), closed);
    }

    private static boolean parseLedgerLine(String line, Mac mac, String runId, String taskId,
                                           List<StoredMessage> entries, Map<Integer, Instant> withdrawn) {
        var m = MESSAGE.matcher(line);
        if (m.matches()) {
            try {
                int seq = Integer.parseInt(m.group(1));
                String token = m.group(3);
                String text = m.group(5);
                if (seq == entries.size() + 1
                        && MessageDigest.isEqual(sign(mac, runId, taskId, seq, token, text), HEX.parseHex(m.group(4)))) {
                    entries.add(new StoredMessage(new InboxMessage(seq, Instant.parse(m.group(2)), text), token));
                    return true;
                }
            } catch (NumberFormatException | DateTimeParseException ignored) {
                return false;
            }
            return false;
        }
        var w = WITHDRAW.matcher(line);
        if (w.matches()) {
            try {
                int seq = Integer.parseInt(w.group(1));
                Instant at = Instant.parse(w.group(2));
                if (seq <= entries.size() && !withdrawn.containsKey(seq)
                        && MessageDigest.isEqual(signWithdraw(mac, runId, taskId, seq, w.group(2)),
                        HEX.parseHex(w.group(3)))) {
                    withdrawn.put(seq, at);
                    return true;
                }
            } catch (NumberFormatException | DateTimeParseException ignored) {
                return false;
            }
        }
        return false;
    }

    /**
     * Trusted journal read, only under the task lock: the content must match the in-memory digest of
     * the last durable write, so a missing, truncated, replaced or rolled-back journal fails closed.
     */
    private static String readJournal(LiveRun live, String taskId) throws IOException {
        requireLedgerIdentity(live);
        String content;
        try {
            content = readRequiredFile(live.ledger.resolve(taskId + LEDGER_SUFFIX));
        } catch (IOException e) {
            throw untrustedJournal(live.runId, taskId, e);
        }
        byte[] expected = live.digests.get(taskId);
        if (expected == null || !MessageDigest.isEqual(expected, digest(content))) {
            throw untrustedJournal(live.runId, taskId, null);
        }
        return content;
    }

    /** Durable atomic journal write; the trusted digest advances only after it succeeds. */
    private static void writeJournal(LiveRun live, String taskId, String updated) throws IOException {
        requireLedgerIdentity(live);
        atomicWrite(live.ledger.resolve(taskId + LEDGER_SUFFIX), updated);
        live.digests.put(taskId, digest(updated));
    }

    private static IOException untrustedJournal(String runId, String taskId, Throwable cause) {
        return new IOException("Invalid directive ledger for " + runId + "/" + taskId
                + " (the journal does not match the run's trusted state)", cause);
    }

    /** Rejects a ledger directory that was removed or replaced since the run started. */
    private static void requireLedgerIdentity(LiveRun live) throws IOException {
        BasicFileAttributes attributes;
        try {
            attributes = Files.readAttributes(live.ledger, BasicFileAttributes.class, NOFOLLOW_LINKS);
        } catch (IOException e) {
            throw new IOException("Inbox ledger for run " + live.runId + " is missing", e);
        }
        if (!attributes.isDirectory() || (live.ledgerKey != null && !live.ledgerKey.equals(attributes.fileKey()))) {
            throw new IOException("Inbox ledger for run " + live.runId + " was replaced");
        }
    }

    private static byte[] digest(String content) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(content.getBytes(StandardCharsets.UTF_8));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private static void requireOpen(LedgerState state, String runId, String taskId) {
        if (state.closed()) {
            throw new IllegalArgumentException("Task inbox is closed (" + runId + "/" + taskId
                    + " is being or has been integrated); new directives and withdrawals are rejected.");
        }
    }

    private static byte[] sign(Mac mac, String runId, String taskId, int seq, String token, String text) {
        return mac.doFinal((runId + "\n" + taskId + "\n" + seq + "\n" + token + "\n" + text)
                .getBytes(StandardCharsets.UTF_8));
    }

    // Record types below start with NUL, which a sanitized directive message can never contain.
    private static byte[] signWithdraw(Mac mac, String runId, String taskId, int seq, String timestamp) {
        return mac.doFinal(("\u0000withdraw\n" + runId + "\n" + taskId + "\n" + seq + "\n" + timestamp)
                .getBytes(StandardCharsets.UTF_8));
    }

    private static byte[] signClosed(Mac mac, String runId, String taskId, String timestamp) {
        return mac.doFinal(("\u0000closed\n" + runId + "\n" + taskId + "\n" + timestamp)
                .getBytes(StandardCharsets.UTF_8));
    }

    private static byte[] operatorVerifier(Mac mac, String runId, OperatorCredential operator) {
        return mac.doFinal(("\u0000operator\n" + runId + "\n" + operator.value()).getBytes(StandardCharsets.UTF_8));
    }

    private static IllegalArgumentException proofRequired(String runId) {
        return new IllegalArgumentException("Operator proof required: pipe the token with "
                + "--operator-token-stdin for run " + runId + " (" + ChildEnvironment.INBOX_OPERATOR_TOKEN
                + " is no longer accepted).");
    }

    /** Fails closed unless {@code operator} matches the run's in-memory verifier (constant-time compare). */
    private static void verifyOperator(LiveRun live, Mac mac, OperatorCredential operator) {
        if (live.operatorVerifier == null) {
            throw new IllegalArgumentException("Operator signing is not enabled for run " + live.runId
                    + ": start the run with `steam run --operator-token-stdin`, or use the REPL session that "
                    + "started it.");
        }
        if (operator == null) throw proofRequired(live.runId);
        if (!MessageDigest.isEqual(live.operatorVerifier, operatorVerifier(mac, live.runId, operator))) {
            throw new IllegalArgumentException("Operator authorization failed for run " + live.runId + ".");
        }
    }

    /** Creates the owner-only key directory outside the workspace; it never receives key material. */
    private void prepareKeyDirectory() throws IOException {
        Path root = workspace.toRealPath();
        // Resolve existing ancestors before creating anything, including through symlinked config homes.
        Path ancestor = keyDir;
        while (Files.notExists(ancestor, NOFOLLOW_LINKS)) ancestor = ancestor.getParent();
        Path resolved = ancestor.toRealPath().resolve(ancestor.relativize(keyDir));
        if (keyDir.startsWith(workspace) || resolved.startsWith(root)) {
            throw new IOException("Inbox ledgers must be outside the workspace");
        }
        Files.createDirectories(keyDir.getParent());
        if (Files.getFileStore(keyDir.getParent()).supportsFileAttributeView("posix")) {
            try {
                Files.createDirectory(keyDir, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
            } catch (FileAlreadyExistsException ignored) {
                // directory() below checks that the existing directory is not a symlink.
            }
        } else {
            Files.createDirectories(keyDir);
        }
        directory(keyDir, false);
        if (Files.getFileStore(keyDir).supportsFileAttributeView("posix")) {
            var permissions = Files.getPosixFilePermissions(keyDir, NOFOLLOW_LINKS);
            if (!PosixFilePermissions.fromString("rwx------").containsAll(permissions)) {
                throw new IOException("Inbox key directory must have owner-only permissions: " + keyDir);
            }
        }
    }

    private static void createOwnerOnlyFile(Path file) throws IOException {
        if (Files.getFileStore(file.getParent()).supportsFileAttributeView("posix")) {
            Files.createFile(file, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        } else {
            Files.createFile(file);
        }
    }

    private Path ledgerDirectory(String runId) throws IOException {
        return directory(directory(keyDir, false).resolve(validateId(runId, "runId") + ".ledger"), false);
    }

    private static IllegalArgumentException unavailableKey(String runId) {
        return new IllegalArgumentException("Inbox signing key unavailable for run " + runId + " (the run may have ended).");
    }

    private static byte[] randomBytes(int size) {
        byte[] bytes = new byte[size];
        RANDOM.nextBytes(bytes);
        return bytes;
    }

    /**
     * Per-task ACK capability derived from the in-memory run key with domain separation. Steam hands
     * it only to that task's CODE worker, through the reserved {@link ChildEnvironment#INBOX_ACK_SECRET}
     * environment variable; it is never written to prompts, argv, logs, ACK files or the mirror.
     * Workers use it only through {@link #writeWorkerAck} ({@code steam ack}), which persists a
     * per-message proof instead of the capability. Only the run's JVM can derive it.
     */
    public String ackSecretFor(String runId, String taskId) throws IOException {
        validateId(taskId, "taskId");
        LiveRun live = requireLive(validateId(runId, "runId"));
        String capability = HEX.formatHex(ackCapability(live.mac(), live.runId, taskId));
        // The key is wiped only after `retired` is set, so a value derived before retirement is genuine.
        if (live.retired) throw unavailableKey(live.runId);
        return capability;
    }

    private static byte[] ackCapability(Mac mac, String runId, String taskId) {
        return mac.doFinal((ACK_CAPABILITY_DOMAIN + runId + "\n" + taskId).getBytes(StandardCharsets.UTF_8));
    }

    /** HMAC proof binding one ACK to its run, task, sequence, directive token, timestamp and summary. */
    private static byte[] ackProof(byte[] capability, String runId, String taskId, int sequence, String token,
                                   String timestamp, String summary) {
        try {
            Mac mac = Mac.getInstance(HMAC);
            mac.init(new SecretKeySpec(capability, HMAC));
            return mac.doFinal((ACK_PROOF_DOMAIN + runId + "\n" + taskId + "\n" + sequence + "\n" + token + "\n"
                    + timestamp + "\n" + summary).getBytes(StandardCharsets.UTF_8));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Could not initialize inbox ACK proof", e);
        }
    }

    /** Test seam: the hex proof a holder of {@code capabilityHex} would write for these fields. */
    static String ackProofHex(String capabilityHex, String runId, String taskId, int sequence, String token,
                              String timestamp, String summary) {
        return HEX.formatHex(ackProof(HEX.parseHex(capabilityHex), runId, taskId, sequence, token, timestamp,
                normalizeAckSummary(summary)));
    }

    /** One line, control characters collapsed, bounded to {@link #MAX_ACK_SUMMARY} code points. */
    static String normalizeAckSummary(String summary) {
        String text = singleLine(summary);
        if (text.codePointCount(0, text.length()) > MAX_ACK_SUMMARY) {
            text = text.substring(0, text.offsetByCodePoints(0, MAX_ACK_SUMMARY)).strip();
        }
        return text;
    }

    /**
     * Malformed, forged, legacy (raw-secret) and wrong-task ACK lines are ignored rather than failing
     * the snapshot, so a worker-controlled file can only leave directives pending.
     */
    private static Map<Integer, InboxAck> parseAcks(String content, Map<Integer, String> tokens, byte[] capability,
                                                    String runId, String taskId) {
        Map<Integer, InboxAck> acks = new LinkedHashMap<>();
        content.lines().map(ACK::matcher).filter(m -> m.matches()).forEach(m -> {
            try {
                int sequence = Integer.parseInt(m.group(1));
                String expectedToken = tokens.get(sequence);
                String token = m.group(2);
                if (expectedToken == null || !MessageDigest.isEqual(token.getBytes(StandardCharsets.US_ASCII),
                        expectedToken.getBytes(StandardCharsets.US_ASCII))) {
                    return;
                }
                String timestamp = m.group(3);
                Instant.parse(timestamp);
                String summary = normalizeAckSummary(m.group(5) == null ? "" : m.group(5));
                byte[] expected = ackProof(capability, runId, taskId, sequence, token, timestamp, summary);
                if (MessageDigest.isEqual(expected, HEX.parseHex(m.group(4)))) {
                    acks.put(sequence, new InboxAck(sequence, timestamp, summary));
                }
            } catch (NumberFormatException | DateTimeParseException ignored) {
                // Ignore malformed ACKs.
            }
        });
        return acks;
    }

    /**
     * Worker entry point behind {@code steam ack}: signs and appends one ACK for directive
     * {@code sequence} of the task whose public inbox mirror is {@code inboxPath}. Uses only the
     * owning task's capability (from the worker environment) and workspace files: no run key, ledger,
     * operator token or trusted directory is read. The capability is never written or echoed.
     */
    public static WorkerAck writeWorkerAck(Path inboxPath, int sequence, String summary, String capability)
            throws IOException {
        return writeWorkerAck(inboxPath, sequence, summary, capability, Instant.now());
    }

    static WorkerAck writeWorkerAck(Path inboxPath, int sequence, String summary, String capability, Instant now)
            throws IOException {
        if (capability == null || !CAPABILITY.matcher(capability).matches()) {
            throw new IllegalArgumentException(ChildEnvironment.INBOX_ACK_SECRET
                    + " is missing or invalid: run `steam ack` only from the owning task's CODE worker.");
        }
        if (sequence < 1) {
            throw new IllegalArgumentException("Directive sequence must be a positive number.");
        }
        Path inbox = inboxPath.toAbsolutePath().normalize();
        Path run = inbox.getParent();
        Path runs = run == null ? null : run.getParent();
        Path steam = runs == null ? null : runs.getParent();
        String name = inbox.getFileName() == null ? "" : inbox.getFileName().toString();
        if (!name.endsWith(INBOX_SUFFIX) || steam == null || steam.getFileName() == null
                || !"runs".equals(runs.getFileName().toString())
                || !".steam".equals(steam.getFileName().toString())) {
            throw new IllegalArgumentException("Not a Steam task inbox: expected <workspace>/.steam/runs/<runId>/<taskId>"
                    + INBOX_SUFFIX);
        }
        String taskId = validateId(name.substring(0, name.length() - INBOX_SUFFIX.length()), "taskId");
        String runId = validateId(run.getFileName().toString(), "runId");
        for (Path dir : List.of(steam, runs, run)) {
            if (!Files.isDirectory(dir, NOFOLLOW_LINKS)) {
                throw new IOException("Not a regular inbox directory: " + dir);
            }
        }
        if (!Files.isRegularFile(inbox, NOFOLLOW_LINKS)) {
            throw new IOException("Not a regular inbox file: " + inbox);
        }
        String token = mirrorToken(readBounded(inbox, MAX_MIRROR_BYTES), sequence);
        String timestamp = now.toString();
        String text = normalizeAckSummary(summary);
        byte[] proof = ackProof(HEX.parseHex(capability), runId, taskId, sequence, token, timestamp, text);
        String line = "ACK " + sequence + " " + token + " " + timestamp + " [proof:" + HEX.formatHex(proof) + "]"
                + (text.isEmpty() ? "" : " " + text) + "\n";
        Path ack = run.resolve(taskId + ACK_SUFFIX);
        appendAckLine(ack, line);
        return new WorkerAck(runId, taskId, sequence, ack);
    }

    /** Token of directive {@code sequence} from the public mirror; the ledger verifies it later. */
    private static String mirrorToken(String mirror, int sequence) {
        String seq = Integer.toString(sequence);
        String token = null;
        for (String line : mirror.lines().toList()) {
            var w = WITHDRAW.matcher(line);
            if (w.matches() && w.group(1).equals(seq)) {
                throw new IllegalArgumentException("Directive #" + sequence + " was withdrawn; do not ACK it.");
            }
            var m = MESSAGE.matcher(line);
            if (token == null && m.matches() && m.group(1).equals(seq)) token = m.group(3);
        }
        if (token == null) {
            throw new IllegalArgumentException("Directive #" + sequence + " is not in the task inbox.");
        }
        return token;
    }

    private static void appendAckLine(Path ack, String line) throws IOException {
        if (Files.exists(ack, NOFOLLOW_LINKS) && !Files.isRegularFile(ack, NOFOLLOW_LINKS)) {
            throw new IOException("Not a regular inbox file: " + ack);
        }
        // Serialize size, trailing-newline check and write across concurrent `steam ack` processes; the
        // JVM stripe avoids OverlappingFileLockException for concurrent appends within one JVM.
        int stripe = Math.floorMod(ack.toAbsolutePath().normalize().toString().toLowerCase(Locale.ROOT).hashCode(),
                JVM_LOCKS.length);
        synchronized (JVM_LOCKS[stripe]) {
            try (var channel = FileChannel.open(ack, Set.<java.nio.file.OpenOption>of(StandardOpenOption.CREATE,
                    StandardOpenOption.READ, StandardOpenOption.WRITE, NOFOLLOW_LINKS));
                 var lock = channel.lock()) {
                appendLocked(channel, ack, line);
            }
        }
    }

    private static void appendLocked(FileChannel channel, Path ack, String line) throws IOException {
        long size = channel.size();
        String text = line;
        if (size > 0) {
            ByteBuffer last = ByteBuffer.allocate(1);
            channel.read(last, size - 1);
            if (last.get(0) != '\n') text = "\n" + line;
        }
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        if (size + bytes.length > MAX_ACK_FILE_BYTES) {
            throw new IOException("ACK file is full: " + ack);
        }
        ByteBuffer buffer = ByteBuffer.wrap(bytes);
        long position = size;
        while (buffer.hasRemaining()) position += channel.write(buffer, position);
        channel.force(true);
    }

    private static String readBounded(Path path, int maxBytes) throws IOException {
        try (var in = Files.newInputStream(path, NOFOLLOW_LINKS)) {
            byte[] bytes = in.readNBytes(maxBytes + 1);
            if (bytes.length > maxBytes) throw new IOException("Inbox file is too large: " + path);
            return new String(bytes, StandardCharsets.UTF_8);
        }
    }

    /**
     * Worker-controlled ACK file: a missing, non-regular, symlinked or unreadable file reads as empty
     * and only the first {@code MAX_ACK_FILE_BYTES} are considered, so it can never block task control.
     */
    private static String readAckFile(Path path) {
        try {
            if (!Files.isRegularFile(path, NOFOLLOW_LINKS)) return "";
            try (var in = Files.newInputStream(path, NOFOLLOW_LINKS)) {
                return new String(in.readNBytes(MAX_ACK_FILE_BYTES), StandardCharsets.UTF_8);
            }
        } catch (IOException | SecurityException e) {
            return "";
        }
    }

    static boolean validId(String id) {
        return id != null && ID.matcher(id).matches() && !id.contains("..") && !id.endsWith(".");
    }

    private static String validateId(String id, String name) {
        if (!validId(id) || ("runId".equals(name) && LATEST_RUN.equalsIgnoreCase(id))) {
            throw new IllegalArgumentException("Invalid " + name
                    + ": use letters, digits, '_', '-' or '.', without traversal segments.");
        }
        return id;
    }

    private Path runsDirectory(boolean create) throws IOException {
        Path steam = directory(workspace.toRealPath().resolve(".steam"), create);
        Path runs = directory(steam.resolve("runs"), create);
        if (create) {
            // Runtime state must stay untracked even in projects without a Steam ignore rule.
            try {
                Files.writeString(runs.resolve(".gitignore"), "*\n", StandardOpenOption.CREATE_NEW);
            } catch (FileAlreadyExistsException ignored) {
                // Respect an existing file.
            }
        }
        return runs;
    }

    private static Path directory(Path path, boolean create) throws IOException {
        if (Files.notExists(path, NOFOLLOW_LINKS) && create) {
            try {
                Files.createDirectory(path);
            } catch (FileAlreadyExistsException ignored) {
                // Another process created the directory; verify it below.
            }
        }
        if (!Files.isDirectory(path, NOFOLLOW_LINKS) && !Files.notExists(path, NOFOLLOW_LINKS)) {
            throw new IOException("Not a regular inbox directory: " + path);
        }
        return path;
    }

    private static void requireRegularFile(Path path) throws IOException {
        if (!Files.isRegularFile(path, NOFOLLOW_LINKS) && !Files.notExists(path, NOFOLLOW_LINKS)) {
            throw new IOException("Not a regular inbox file: " + path);
        }
    }

    private static String readFile(Path path) throws IOException {
        try {
            return readRequiredFile(path);
        } catch (NoSuchFileException ignored) {
            return "";
        }
    }

    private static String readRequiredFile(Path path) throws IOException {
        requireRegularFile(path);
        try (var in = Files.newInputStream(path, NOFOLLOW_LINKS)) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    /** Writes a synced temporary file and atomically replaces {@code path}, then syncs the directory. */
    private static void atomicWrite(Path path, String content) throws IOException {
        requireRegularFile(path);
        Path temp = Files.createTempFile(path.getParent(), ".inbox-", ".tmp");
        try {
            try (var channel = FileChannel.open(temp, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING)) {
                ByteBuffer buffer = ByteBuffer.wrap(content.getBytes(StandardCharsets.UTF_8));
                while (buffer.hasRemaining()) channel.write(buffer);
                channel.force(true);
            }
            Files.move(temp, path, ATOMIC_MOVE, REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temp);
        }
        syncDirectory(path.getParent());
    }

    private static void syncDirectory(Path directory) {
        try (var channel = FileChannel.open(directory, StandardOpenOption.READ)) {
            channel.force(true);
        } catch (IOException | UnsupportedOperationException ignored) {
            // Not every platform can sync a directory; the file contents are already forced.
        }
    }

    /**
     * Holds the in-JVM task lock (reentrant for the holding thread). Only the run's JVM writes its
     * journals, so this lock serializes every trusted read and write; a retired run is rejected.
     * In-process callers wait for the lock; broker requests wait at most {@link #BROKER_LOCK_WAIT_MILLIS}
     * and then fail as busy before anything is read or written.
     */
    private static <T> T lockTask(LiveRun live, String taskId, IoAction<T> action) throws IOException {
        return lockTask(live, taskId, false, action);
    }

    private static <T> T lockTask(LiveRun live, String taskId, boolean brokered, IoAction<T> action)
            throws IOException {
        ReentrantLock lock = live.locks.get(taskId);
        if (lock == null) throw unknownTask(live.runId, taskId);
        if (brokered) {
            boolean acquired;
            try {
                acquired = lock.tryLock(BROKER_LOCK_WAIT_MILLIS, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new InterruptedIOException("Inbox request for " + live.runId + "/" + taskId
                        + " was interrupted before it started; nothing was changed.");
            }
            if (!acquired) {
                throw new IOException("Task inbox " + live.runId + "/" + taskId
                        + " is busy (for example during integration); nothing was changed. Retry shortly.");
            }
        } else {
            lock.lock();
        }
        try {
            if (live.retired) throw unavailableKey(live.runId);
            return action.run();
        } finally {
            lock.unlock();
        }
    }

    @FunctionalInterface
    private interface IoAction<T> {
        T run() throws IOException;
    }

    private static String singleLine(String text) {
        return text == null ? "" : text.replaceAll("[\\p{Cc}\\p{Cf}\\p{Zl}\\p{Zp}]+", " ").strip();
    }
}

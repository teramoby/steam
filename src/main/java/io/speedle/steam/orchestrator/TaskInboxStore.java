package io.speedle.steam.orchestrator;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static java.nio.file.StandardCopyOption.ATOMIC_MOVE;
import static java.nio.file.StandardCopyOption.REPLACE_EXISTING;

import io.speedle.steam.agent.PromptRulesLoader;
import io.speedle.steam.util.ChildEnvironment;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import java.util.stream.IntStream;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * Durable coordinator directives and worker acknowledgments, shared across Steam processes.
 *
 * <p>The authoritative ledger, the per-run signing key and the per-run operator verifier live in an
 * owner-only directory outside the workspace. Signing a directive or a withdrawal requires operator
 * proof that is checked in constant time against that verifier inside the task lock; inspection
 * ({@link #status}, {@link #statuses}) needs no operator proof.
 */
public final class TaskInboxStore {
    private static final String LATEST_RUN = "latest-run.txt";
    private static final String INBOX_SUFFIX = ".inbox.md";
    private static final String ACK_SUFFIX = ".inbox-ack.md";
    private static final String LEDGER_SUFFIX = ".directives";
    private static final String LOCK_SUFFIX = ".inbox.lock";
    private static final String OPERATOR_VERIFIER = "operator.verifier";
    private static final Pattern ID = Pattern.compile("[a-zA-Z0-9_][a-zA-Z0-9_.-]{0,127}");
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

    private final Path workspace;
    private final Path keyDir;

    public TaskInboxStore(Path workspace) {
        this(workspace, defaultKeyDirectory());
    }

    public TaskInboxStore(Path workspace, Path keyDir) {
        this.workspace = workspace.toAbsolutePath().normalize();
        this.keyDir = keyDir.toAbsolutePath().normalize();
    }

    /**
     * Trusted config home for inbox state: the optional {@code steam.config.home} JVM property, then
     * {@code XDG_CONFIG_HOME}, then {@code ~/.config}. Worker isolation uses the same resolver.
     */
    public static Path defaultConfigHome() {
        return PromptRulesLoader.defaultConfigHome();
    }

    /** Owner-only directory holding run keys, ledgers, locks and operator verifiers. */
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

        /** The {@link ChildEnvironment#INBOX_OPERATOR_TOKEN} value, when set and not blank. */
        public static Optional<OperatorCredential> fromEnvironment(Function<String, String> environment) {
            String raw = environment == null ? null : environment.apply(ChildEnvironment.INBOX_OPERATOR_TOKEN);
            return raw == null || raw.isBlank() ? Optional.empty() : Optional.of(of(raw));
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

    /** Starts a run without an operator verifier: outside signing fails closed for this run. */
    public void startRun(String runId, List<String> taskIds) throws IOException {
        startRun(runId, taskIds, null);
    }

    /**
     * Registers a run and its task inboxes. When {@code operator} is non-null, a per-run verifier for
     * it is stored in the owner-only ledger so only holders of that credential can sign.
     */
    public void startRun(String runId, List<String> taskIds, OperatorCredential operator) throws IOException {
        validateId(runId, "runId");
        taskIds.forEach(id -> validateId(id, "taskId"));
        Path run = runsDirectory(true).resolve(runId);
        Files.createDirectory(run);
        Path key = createRunKey(runId);
        Path ledger = key.resolveSibling(runId + ".ledger");
        boolean ledgerCreated = false;
        boolean published = false;
        try {
            Files.createDirectory(ledger);
            ledgerCreated = true;
            if (operator != null) {
                Path verifier = ledger.resolve(OPERATOR_VERIFIER);
                createOwnerOnlyFile(verifier);
                Files.writeString(verifier, HEX.formatHex(operatorVerifier(runMac(runId), runId, operator)) + "\n",
                        StandardOpenOption.WRITE, NOFOLLOW_LINKS);
            }
            for (String taskId : new TreeSet<>(taskIds)) {
                Files.createFile(ledger.resolve(taskId + LOCK_SUFFIX));
                Files.createFile(ledger.resolve(taskId + LEDGER_SUFFIX));
                Files.createFile(run.resolve(taskId + INBOX_SUFFIX));
            }
            atomicWrite(run.getParent().resolve(LATEST_RUN), runId + "\n");
            published = true;
        } finally {
            if (!published) {
                Files.deleteIfExists(key);
                if (ledgerCreated) removeLedger(ledger);
            }
        }
    }

    /** Retire trusted run state; the workspace mirrors are left for reference only. */
    public void finishRun(String runId) throws IOException {
        Files.deleteIfExists(keyPath(runId));
        removeLedger(ledgerDirectory(runId));
    }

    private static void removeLedger(Path ledger) throws IOException {
        if (Files.notExists(ledger, NOFOLLOW_LINKS)) return;
        try (var locks = Files.newDirectoryStream(ledger, "*" + LOCK_SUFFIX)) {
            for (Path lock : locks) {
                String name = lock.getFileName().toString();
                String taskId = name.substring(0, name.length() - LOCK_SUFFIX.length());
                lockTask(ledger, taskId, () -> Files.deleteIfExists(ledger.resolve(taskId + LEDGER_SUFFIX)));
                Files.delete(lock);
            }
        }
        Files.deleteIfExists(ledger.resolve(OPERATOR_VERIFIER));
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
        Path ledger = ledgerDirectory(runId);
        Path records = ledger.resolve(taskId + LEDGER_SUFFIX);
        return lockTask(ledger, taskId, () -> {
            Mac mac = runMac(runId);
            verifyOperator(ledger, mac, runId, operator);
            String content = readRequiredFile(records);
            LedgerState state = parseLedger(content, mac, runId, taskId);
            requireOpen(state, runId, taskId);
            int sequence = Math.incrementExact(state.entries().size());
            InboxMessage message = new InboxMessage(sequence, Instant.now(), text);
            String token = HEX.formatHex(randomBytes(8));
            String sig = HEX.formatHex(sign(mac, runId, taskId, sequence, token, text));
            String updated = content + sequence + ". " + message.timestampUtc()
                    + " [token:" + token + "] [sig:" + sig + "] " + text + "\n";
            atomicWrite(records, updated);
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
        Path inbox = inboxPath(runId, taskId);
        Path ledger = ledgerDirectory(runId);
        Path records = ledger.resolve(taskId + LEDGER_SUFFIX);
        return lockTask(ledger, taskId, () -> {
            Mac mac = runMac(runId);
            verifyOperator(ledger, mac, runId, operator);
            String content = readRequiredFile(records);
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
            atomicWrite(records, updated);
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

    /** Rewrite the workspace mirror from the authoritative ledger when it is missing or out of sync. */
    public void rematerializeMirror(String runId, String taskId) throws IOException {
        inboxPath(runId, taskId);
        Path ledger = ledgerDirectory(runId);
        Path records = ledger.resolve(taskId + LEDGER_SUFFIX);
        lockTask(ledger, taskId, () -> {
            String content = readRequiredFile(records);
            parseLedger(content, runMac(runId), runId, taskId);
            Path mirror = registeredRun(runId).resolve(taskId + INBOX_SUFFIX);
            if (!content.equals(readFile(mirror))) atomicWrite(mirror, content);
            return null;
        });
    }

    public InboxStatus status(String runId, String taskId) throws IOException {
        return readStatus(inboxPath(runId, taskId), runId, taskId);
    }

    public Path inboxPath(String runId, String taskId) throws IOException {
        validateId(taskId, "taskId");
        Path path = registeredRun(runId).resolve(taskId + INBOX_SUFFIX);
        runKeyAvailable(runId);
        if (Files.notExists(ledgerDirectory(runId).resolve(taskId + LEDGER_SUFFIX), NOFOLLOW_LINKS)) {
            throw new IllegalArgumentException("Unknown inbox task: " + taskId + " (run " + runId + ")");
        }
        return path;
    }

    public List<InboxStatus> statuses(String runId) throws IOException {
        Path run = registeredRun(runId);
        runKeyAvailable(runId);
        TreeSet<String> taskIds = new TreeSet<>();
        try (var files = Files.newDirectoryStream(ledgerDirectory(runId), "*" + LEDGER_SUFFIX)) {
            for (Path path : files) {
                String name = path.getFileName().toString();
                String id = name.substring(0, name.length() - LEDGER_SUFFIX.length());
                if (validId(id)) taskIds.add(id);
            }
        }
        var result = new ArrayList<InboxStatus>();
        for (String taskId : taskIds) {
            result.add(readStatus(run.resolve(taskId + INBOX_SUFFIX), runId, taskId));
        }
        return List.copyOf(result);
    }

    /** Serialize a final status check and integration with concurrent directive appends. */
    public <T> T withTaskLock(String runId, String taskId, Supplier<T> action) throws IOException {
        inboxPath(runId, taskId);
        return lockTask(ledgerDirectory(runId), taskId, action::get);
    }

    /**
     * Runs {@code action} under the task lock with access to a consistent status and to the durable
     * close operation, so a final pending check, the close and integration cannot interleave with a
     * concurrent append or withdrawal.
     */
    public <T> T withTaskLock(String runId, String taskId, LockedAction<T> action) throws IOException {
        Path inbox = inboxPath(runId, taskId);
        Path ledger = ledgerDirectory(runId);
        Path records = ledger.resolve(taskId + LEDGER_SUFFIX);
        boolean[] active = {true};
        LockedTask task = new LockedTask() {
            @Override
            public InboxStatus status() throws IOException {
                requireActive();
                return readStatus(inbox, runId, taskId);
            }

            @Override
            public void close() throws IOException {
                requireActive();
                Mac mac = runMac(runId);
                String content = readRequiredFile(records);
                LedgerState state = parseLedger(content, mac, runId, taskId);
                if (state.closed()) return;
                String now = Instant.now().toString();
                String updated = content + "closed " + now + " [sig:"
                        + HEX.formatHex(signClosed(mac, runId, taskId, now)) + "]\n";
                atomicWrite(records, updated);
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
            return lockTask(ledger, taskId, () -> action.run(task));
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

    private InboxStatus readStatus(Path inbox, String runId, String taskId) throws IOException {
        Path ack = inbox.resolveSibling(taskId + ACK_SUFFIX);
        Mac mac = runMac(runId);
        Path records = ledgerDirectory(runId).resolve(taskId + LEDGER_SUFFIX);
        LedgerState state = parseLedger(readRequiredFile(records), mac, runId, taskId);
        List<InboxMessage> messages = state.entries().stream().map(StoredMessage::message).toList();
        Map<Integer, InboxAck> acks = Map.copyOf(parseAcks(readAckFile(ack), state.tokens(),
                ackCapability(mac, runId, taskId), runId, taskId));
        Set<Integer> withdrawn = state.withdrawn().keySet();
        return new InboxStatus(runId, taskId, inbox, ack, messages, acks,
                messages.stream().filter(message -> !acks.containsKey(message.sequence())
                        && !withdrawn.contains(message.sequence())).toList(),
                withdrawn, state.closed());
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

    /** Fails closed unless {@code operator} matches the run's stored verifier (constant-time compare). */
    private static void verifyOperator(Path ledger, Mac mac, String runId, OperatorCredential operator)
            throws IOException {
        Path verifierPath = ledger.resolve(OPERATOR_VERIFIER);
        String stored;
        try {
            stored = readRequiredFile(verifierPath).strip();
        } catch (NoSuchFileException e) {
            throw new IllegalArgumentException("Operator signing is not enabled for run " + runId
                    + ": start the run with " + ChildEnvironment.INBOX_OPERATOR_TOKEN
                    + " set, or use the REPL session that started it.");
        }
        if (operator == null) {
            throw new IllegalArgumentException("Operator proof required: provide " + ChildEnvironment.INBOX_OPERATOR_TOKEN
                    + " or --operator-token-stdin for run " + runId + ".");
        }
        byte[] expected;
        try {
            expected = HEX.parseHex(stored);
        } catch (IllegalArgumentException e) {
            throw new IOException("Invalid operator verifier for run " + runId);
        }
        if (expected.length != 32 || !MessageDigest.isEqual(expected, operatorVerifier(mac, runId, operator))) {
            throw new IllegalArgumentException("Operator authorization failed for run " + runId + ".");
        }
    }

    private Mac runMac(String runId) throws IOException {
        byte[] key;
        try (var in = Files.newInputStream(keyPath(runId), NOFOLLOW_LINKS)) {
            key = in.readNBytes(KEY_BYTES + 1);
        } catch (NoSuchFileException e) {
            throw unavailableKey(runId);
        }
        if (key.length != KEY_BYTES) throw new IOException("Invalid inbox signing key for run " + runId);
        try {
            Mac mac = Mac.getInstance(HMAC);
            mac.init(new SecretKeySpec(key, HMAC));
            return mac;
        } catch (GeneralSecurityException e) {
            throw new IOException("Could not initialize inbox signing", e);
        }
    }

    private Path createRunKey(String runId) throws IOException {
        Path root = workspace.toRealPath();
        // Resolve existing ancestors before creating anything, including through symlinked config homes.
        Path ancestor = keyDir;
        while (Files.notExists(ancestor, NOFOLLOW_LINKS)) ancestor = ancestor.getParent();
        Path resolved = ancestor.toRealPath().resolve(ancestor.relativize(keyDir));
        if (keyDir.startsWith(workspace) || resolved.startsWith(root)) {
            throw new IOException("Inbox signing keys must be outside the workspace");
        }
        Files.createDirectories(keyDir.getParent());
        if (Files.getFileStore(keyDir.getParent()).supportsFileAttributeView("posix")) {
            try {
                Files.createDirectory(keyDir, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
            } catch (FileAlreadyExistsException ignored) {
                // keyPath checks that the existing directory is not a symlink.
            }
        } else {
            Files.createDirectories(keyDir);
        }
        Path key = keyPath(runId);
        if (Files.getFileStore(keyDir).supportsFileAttributeView("posix")) {
            var permissions = Files.getPosixFilePermissions(keyDir, NOFOLLOW_LINKS);
            if (!PosixFilePermissions.fromString("rwx------").containsAll(permissions)) {
                throw new IOException("Inbox key directory must have owner-only permissions: " + keyDir);
            }
        }
        createOwnerOnlyFile(key);
        try {
            Files.write(key, randomBytes(KEY_BYTES), StandardOpenOption.WRITE, NOFOLLOW_LINKS);
        } catch (IOException e) {
            Files.deleteIfExists(key);
            throw e;
        }
        return key;
    }

    private static void createOwnerOnlyFile(Path file) throws IOException {
        if (Files.getFileStore(file.getParent()).supportsFileAttributeView("posix")) {
            Files.createFile(file, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        } else {
            Files.createFile(file);
        }
    }

    private Path keyPath(String runId) throws IOException {
        return directory(keyDir, false).resolve(validateId(runId, "runId") + ".key");
    }

    private Path ledgerDirectory(String runId) throws IOException {
        return directory(keyPath(runId).resolveSibling(runId + ".ledger"), false);
    }

    private void runKeyAvailable(String runId) throws IOException {
        Path key = keyPath(runId);
        requireRegularFile(key);
        if (Files.notExists(key, NOFOLLOW_LINKS)) throw unavailableKey(runId);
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
     * Per-task ACK capability derived from the per-run key with domain separation. Steam hands it only
     * to that task's CODE worker, through the reserved {@link ChildEnvironment#INBOX_ACK_SECRET}
     * environment variable; it is never written to prompts, argv, logs, ACK files or the mirror.
     * Workers use it only through {@link #writeWorkerAck} ({@code steam ack}), which persists a
     * per-message proof instead of the capability.
     */
    public String ackSecretFor(String runId, String taskId) throws IOException {
        validateId(taskId, "taskId");
        return HEX.formatHex(ackCapability(runMac(runId), validateId(runId, "runId"), taskId));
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

    private static <T> T lockTask(Path run, String taskId, IoAction<T> action) throws IOException {
        Path lockPath = run.resolve(taskId + LOCK_SUFFIX);
        // Case-fold the mutex index for case-insensitive filesystems.
        int stripe = Math.floorMod(lockPath.toString().toLowerCase(Locale.ROOT).hashCode(),
                JVM_LOCKS.length);
        synchronized (JVM_LOCKS[stripe]) {
            try (var channel = FileChannel.open(lockPath, StandardOpenOption.WRITE, NOFOLLOW_LINKS);
                 var lock = channel.lock()) {
                return action.run();
            }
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

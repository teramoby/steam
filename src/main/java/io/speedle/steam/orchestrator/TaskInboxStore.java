package io.speedle.steam.orchestrator;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static java.nio.file.StandardCopyOption.ATOMIC_MOVE;
import static java.nio.file.StandardCopyOption.REPLACE_EXISTING;

import io.speedle.steam.agent.PromptRulesLoader;
import java.io.IOException;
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
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import java.util.stream.IntStream;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/** Durable coordinator directives and worker acknowledgments, shared across Steam processes. */
public final class TaskInboxStore {
    private static final String LATEST_RUN = "latest-run.txt";
    private static final String INBOX_SUFFIX = ".inbox.md";
    private static final String ACK_SUFFIX = ".inbox-ack.md";
    private static final Pattern ID = Pattern.compile("[a-zA-Z0-9_][a-zA-Z0-9_.-]{0,127}");
    private static final Pattern MESSAGE = Pattern.compile(
            "^([1-9][0-9]*)\\. (\\S+) \\[token:([0-9a-f]{16})\\] \\[sig:([0-9a-f]{64})\\] (.+)$");
    private static final Pattern ACK = Pattern.compile("^ACK\\s+(\\d+)\\s+([0-9a-f]{16})\\s+(\\S+)(?:\\s+(.*))?$",
            Pattern.CASE_INSENSITIVE);
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final HexFormat HEX = HexFormat.of();
    private static final String HMAC = "HmacSHA256";
    private static final int KEY_BYTES = 32;
    private static final System.Logger LOG = System.getLogger(TaskInboxStore.class.getName());
    // FileChannel rejects overlapping locks in the same JVM, even across store instances.
    private static final Object[] JVM_LOCKS = IntStream.range(0, 64).mapToObj(i -> new Object()).toArray();

    private final Path workspace;
    private final Path keyDir;

    public TaskInboxStore(Path workspace) {
        this(workspace, PromptRulesLoader.defaultConfigHome().resolve("steam/inbox-keys"));
    }

    public TaskInboxStore(Path workspace, Path keyDir) {
        this.workspace = workspace.toAbsolutePath().normalize();
        this.keyDir = keyDir.toAbsolutePath().normalize();
    }

    public record InboxMessage(int sequence, Instant timestampUtc, String instruction) {}
    public record InboxAck(int sequence, String timestampText, String summary) {}
    public record InboxStatus(String runId, String taskId, Path inboxPath, Path ackPath,
                              List<InboxMessage> messages, Map<Integer, InboxAck> acks,
                              List<InboxMessage> pending) {}

    private record StoredMessage(InboxMessage message, String token) {}

    public void startRun(String runId, List<String> taskIds) throws IOException {
        validateId(runId, "runId");
        taskIds.forEach(id -> validateId(id, "taskId"));
        Path run = runsDirectory(true).resolve(runId);
        Files.createDirectory(run);
        Path key = createRunKey(runId);
        boolean published = false;
        try {
            for (String taskId : new TreeSet<>(taskIds)) {
                Files.createFile(run.resolve(taskId + INBOX_SUFFIX));
            }
            atomicWrite(run.getParent().resolve(LATEST_RUN), runId + "\n");
            published = true;
        } finally {
            if (!published) Files.deleteIfExists(key);
        }
    }

    /** Retire the signing key; historical raw files are no longer a trusted status source. */
    public void finishRun(String runId) throws IOException {
        Files.deleteIfExists(keyPath(runId));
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

    public InboxMessage append(String runId, String taskId, String instruction) throws IOException {
        validateId(taskId, "taskId");
        String text = singleLine(instruction);
        if (text.isBlank()) {
            throw new IllegalArgumentException("Inbox instruction must not be blank.");
        }
        Path path = inboxPath(runId, taskId);
        return lockTask(path.getParent(), taskId, () -> {
            String content = readRequiredFile(path);
            Mac mac = runMac(runId);
            int sequence = Math.incrementExact(parseMessages(content, mac, runId, taskId).stream()
                    .mapToInt(entry -> entry.message().sequence()).max().orElse(0));
            InboxMessage message = new InboxMessage(sequence, Instant.now(), text);
            String token = HEX.formatHex(randomBytes(8));
            String sig = HEX.formatHex(sign(mac, runId, taskId, sequence, token, text));
            atomicWrite(path, newlineTerminated(content) + sequence + ". " + message.timestampUtc()
                    + " [token:" + token + "] [sig:" + sig + "] " + text + "\n");
            return message;
        });
    }

    public InboxStatus status(String runId, String taskId) throws IOException {
        return readStatus(inboxPath(runId, taskId), runId, taskId);
    }

    public Path inboxPath(String runId, String taskId) throws IOException {
        validateId(taskId, "taskId");
        Path path = registeredRun(runId).resolve(taskId + INBOX_SUFFIX);
        requireRegularFile(path);
        if (Files.notExists(path, NOFOLLOW_LINKS)) {
            throw new IllegalArgumentException("Unknown inbox task: " + taskId + " (run " + runId + ")");
        }
        return path;
    }

    public List<InboxStatus> statuses(String runId) throws IOException {
        Path run = registeredRun(runId);
        TreeSet<String> taskIds = new TreeSet<>();
        try (var files = Files.newDirectoryStream(run, "*" + INBOX_SUFFIX)) {
            for (Path path : files) {
                String name = path.getFileName().toString();
                String id = name.substring(0, name.length() - INBOX_SUFFIX.length());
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
        Path path = inboxPath(runId, taskId);
        return lockTask(path.getParent(), taskId, action::get);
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
        List<StoredMessage> entries = parseMessages(readRequiredFile(inbox), runMac(runId), runId, taskId);
        Map<Integer, String> tokens = new LinkedHashMap<>();
        entries.forEach(entry -> tokens.put(entry.message().sequence(), entry.token()));
        List<InboxMessage> messages = entries.stream().map(StoredMessage::message).toList();
        Map<Integer, InboxAck> acks = Map.copyOf(parseAcks(readFile(ack), tokens));
        return new InboxStatus(runId, taskId, inbox, ack, messages, acks,
                messages.stream().filter(message -> !acks.containsKey(message.sequence())).toList());
    }

    private static List<StoredMessage> parseMessages(String content, Mac mac, String runId, String taskId) {
        var entries = new TreeMap<Integer, StoredMessage>();
        int rejected = 0;
        for (String line : content.lines().toList()) {
            if (line.isBlank()) continue;
            var m = MESSAGE.matcher(line);
            if (m.matches()) {
                try {
                    int seq = Integer.parseInt(m.group(1));
                    String token = m.group(3);
                    String text = m.group(5);
                    if (MessageDigest.isEqual(sign(mac, runId, taskId, seq, token, text), HEX.parseHex(m.group(4)))) {
                        var entry = new StoredMessage(new InboxMessage(seq, Instant.parse(m.group(2)), text), token);
                        if (entries.putIfAbsent(seq, entry) == null) continue;
                    }
                } catch (NumberFormatException | DateTimeParseException ignored) {
                    // Malformed directives never enter the trusted snapshot.
                }
            }
            rejected++;
        }
        if (rejected > 0) {
            LOG.log(System.Logger.Level.WARNING, "Ignored {0} invalid inbox line(s) for {1}/{2}", rejected, runId, taskId);
        }
        return List.copyOf(entries.values());
    }

    private static byte[] sign(Mac mac, String runId, String taskId, int seq, String token, String text) {
        return mac.doFinal((runId + "\n" + taskId + "\n" + seq + "\n" + token + "\n" + text)
                .getBytes(StandardCharsets.UTF_8));
    }

    private Mac runMac(String runId) throws IOException {
        byte[] key;
        try (var in = Files.newInputStream(keyPath(runId), NOFOLLOW_LINKS)) {
            key = in.readNBytes(KEY_BYTES + 1);
        } catch (NoSuchFileException e) {
            throw new IllegalArgumentException("Inbox signing key unavailable for run " + runId + " (the run may have ended).");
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
        if (resolved.startsWith(root)) throw new IOException("Inbox signing keys must be outside the workspace");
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
            Files.createFile(key, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        } else {
            Files.createFile(key);
        }
        try {
            Files.write(key, randomBytes(KEY_BYTES), StandardOpenOption.WRITE, NOFOLLOW_LINKS);
        } catch (IOException e) {
            Files.deleteIfExists(key);
            throw e;
        }
        return key;
    }

    private Path keyPath(String runId) throws IOException {
        return directory(keyDir, false).resolve(validateId(runId, "runId") + ".key");
    }

    private static byte[] randomBytes(int size) {
        byte[] bytes = new byte[size];
        RANDOM.nextBytes(bytes);
        return bytes;
    }

    private static Map<Integer, InboxAck> parseAcks(String content, Map<Integer, String> tokens) {
        Map<Integer, InboxAck> acks = new LinkedHashMap<>();
        content.lines().map(ACK::matcher).filter(m -> m.matches()).forEach(m -> {
            try {
                int sequence = Integer.parseInt(m.group(1));
                if (m.group(2).equals(tokens.get(sequence))) {
                    Instant.parse(m.group(3));
                    acks.put(sequence, new InboxAck(sequence, m.group(3), m.group(4) == null ? "" : m.group(4)));
                }
            } catch (NumberFormatException | DateTimeParseException ignored) {
                // Ignore malformed ACKs.
            }
        });
        return acks;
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

    private static void atomicWrite(Path path, String content) throws IOException {
        requireRegularFile(path);
        Path temp = Files.createTempFile(path.getParent(), ".inbox-", ".tmp");
        try {
            Files.writeString(temp, content);
            Files.move(temp, path, ATOMIC_MOVE, REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    private static <T> T lockTask(Path run, String taskId, IoAction<T> action) throws IOException {
        Path lockPath = run.resolve(taskId + ".inbox.lock");
        // Case-fold the mutex index for case-insensitive filesystems.
        int stripe = Math.floorMod(lockPath.toString().toLowerCase(Locale.ROOT).hashCode(),
                JVM_LOCKS.length);
        synchronized (JVM_LOCKS[stripe]) {
            try (var channel = FileChannel.open(lockPath, StandardOpenOption.CREATE,
                    StandardOpenOption.WRITE, NOFOLLOW_LINKS);
                 var lock = channel.lock()) {
                return action.run();
            }
        }
    }

    @FunctionalInterface
    private interface IoAction<T> {
        T run() throws IOException;
    }

    private static String newlineTerminated(String content) {
        return content.isEmpty() || content.endsWith("\n") ? content : content + "\n";
    }

    private static String singleLine(String text) {
        return text == null ? "" : text.replaceAll("[\\p{Cc}\\p{Cf}\\p{Zl}\\p{Zp}]+", " ").strip();
    }
}

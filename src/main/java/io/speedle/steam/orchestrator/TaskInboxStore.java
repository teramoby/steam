package io.speedle.steam.orchestrator;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static java.nio.file.StandardCopyOption.ATOMIC_MOVE;
import static java.nio.file.StandardCopyOption.REPLACE_EXISTING;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.SecureRandom;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeSet;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import java.util.stream.IntStream;

/** Durable coordinator directives and worker acknowledgments, shared across Steam processes. */
public final class TaskInboxStore {
    private static final String LATEST_RUN = "latest-run.txt";
    private static final String INBOX_SUFFIX = ".inbox.md";
    private static final String ACK_SUFFIX = ".inbox-ack.md";
    private static final Pattern ID = Pattern.compile("[a-zA-Z0-9_][a-zA-Z0-9_.-]{0,127}");
    // Keep older directives visible and sequenced, but never accept an unbound ACK for one.
    private static final Pattern MESSAGE = Pattern.compile(
            "^(\\d+)\\. (\\S+) (?:\\[token:([0-9a-f]{16})\\] )?(.+)$");
    private static final Pattern ACK = Pattern.compile("^ACK\\s+(\\d+)\\s+([0-9a-f]{16})\\s+(\\S+)(?:\\s+(.*))?$",
            Pattern.CASE_INSENSITIVE);
    private static final SecureRandom RANDOM = new SecureRandom();
    // FileChannel rejects overlapping locks in the same JVM, even across store instances.
    private static final Object[] JVM_LOCKS = IntStream.range(0, 64).mapToObj(i -> new Object()).toArray();

    private final Path workspace;

    public TaskInboxStore(Path workspace) {
        this.workspace = workspace.toAbsolutePath().normalize();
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
        Path run = runDirectory(runId, true);
        for (String taskId : taskIds) {
            Path path = run.resolve(taskId + INBOX_SUFFIX);
            try {
                Files.createFile(path);
            } catch (FileAlreadyExistsException ignored) {
                requireRegularFile(path);
            }
        }
        atomicWrite(run.getParent().resolve(LATEST_RUN), runId + "\n");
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
            int sequence = Math.incrementExact(parseMessages(content).stream()
                    .mapToInt(entry -> entry.message().sequence()).max().orElse(0));
            InboxMessage message = new InboxMessage(sequence, Instant.now(), text);
            byte[] token = new byte[8];
            RANDOM.nextBytes(token);
            atomicWrite(path, newlineTerminated(content) + sequence + ". " + message.timestampUtc()
                    + " [token:" + HexFormat.of().formatHex(token) + "] " + text + "\n");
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
        Path run = runDirectory(runId, false);
        if (Files.notExists(run, NOFOLLOW_LINKS)) {
            throw new IllegalArgumentException("Unknown inbox run: " + runId);
        }
        return run;
    }

    private static InboxStatus readStatus(Path inbox, String runId, String taskId) throws IOException {
        Path ack = inbox.resolveSibling(taskId + ACK_SUFFIX);
        List<StoredMessage> entries = parseMessages(readRequiredFile(inbox));
        Map<Integer, String> tokens = new LinkedHashMap<>();
        entries.forEach(entry -> tokens.put(entry.message().sequence(), entry.token()));
        List<InboxMessage> messages = entries.stream().map(StoredMessage::message).toList();
        Map<Integer, InboxAck> acks = Map.copyOf(parseAcks(readFile(ack), tokens));
        return new InboxStatus(runId, taskId, inbox, ack, messages, acks,
                messages.stream().filter(message -> !acks.containsKey(message.sequence())).toList());
    }

    private static List<StoredMessage> parseMessages(String content) throws IOException {
        try {
            return content.lines().map(MESSAGE::matcher).filter(m -> m.matches())
                    .map(m -> new StoredMessage(
                            new InboxMessage(Integer.parseInt(m.group(1)), Instant.parse(m.group(2)), m.group(4)),
                            m.group(3)))
                    .toList();
        } catch (NumberFormatException | DateTimeParseException e) {
            throw new IOException("Malformed numbered inbox directive", e);
        }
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

    private Path runDirectory(String runId, boolean create) throws IOException {
        validateId(runId, "runId");
        return directory(runsDirectory(create).resolve(runId), create);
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

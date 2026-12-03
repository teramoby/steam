package io.speedle.steam.agent;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;

/**
 * Persistent rolling-window record of recent {@code CODE} outcomes per worker CLI.
 *
 * <p>When an agent accumulates at least {@code threshold} failures within its last {@code window}
 * recorded runs, it is demoted for {@code demotionSeconds}. A demotion ends when it expires or when
 * the agent completes a run successfully. State is shared across sessions through
 * {@code $XDG_CONFIG_HOME/steam/worker-failures.json}, written atomically under a file lock.
 */
public final class WorkerFailureStore {
    public static final int DEFAULT_WINDOW = 5;
    public static final int DEFAULT_THRESHOLD = 3;
    public static final long DEFAULT_DEMOTION_SECONDS = 600L;

    private static final ObjectMapper MAPPER = new ObjectMapper()
            .enable(SerializationFeature.INDENT_OUTPUT);
    private static final ConcurrentHashMap<Path, Object> JVM_LOCKS = new ConcurrentHashMap<>();

    /** Persisted state of one agent. {@code recent} holds outcomes oldest first ({@code true} = success). */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record AgentState(List<Boolean> recent, long demotedUntilEpochSec, int demotionFailures) {
        public AgentState {
            recent = recent == null ? List.of() : recent.stream().filter(Objects::nonNull).toList();
        }
    }

    /** An active demotion. */
    public record Demotion(String agentId, long untilEpochSec, int failures, int window) {
        public long remainingSeconds(long nowEpochSec) {
            return Math.max(0L, untilEpochSec - nowEpochSec);
        }
    }

    private final Path storePath;
    private final int window;
    private final int threshold;
    private final long demotionSeconds;
    private final LongSupplier clock;

    public WorkerFailureStore() {
        this(defaultStorePath());
    }

    public WorkerFailureStore(Path storePath) {
        this(storePath,
                envInt("STEAM_WORKER_FAILURE_WINDOW", DEFAULT_WINDOW),
                envInt("STEAM_WORKER_FAILURE_THRESHOLD", DEFAULT_THRESHOLD),
                envInt("STEAM_WORKER_DEMOTION_SECONDS", (int) DEFAULT_DEMOTION_SECONDS),
                () -> Instant.now().getEpochSecond());
    }

    public WorkerFailureStore(Path storePath, int window, int threshold, long demotionSeconds, LongSupplier clock) {
        this.storePath = storePath;
        this.window = Math.max(1, window);
        this.threshold = Math.max(1, Math.min(threshold, this.window));
        this.demotionSeconds = Math.max(1L, demotionSeconds);
        this.clock = clock == null ? () -> Instant.now().getEpochSecond() : clock;
    }

    public static Path defaultStorePath() {
        String xdg = System.getenv("XDG_CONFIG_HOME");
        Path base = (xdg != null && !xdg.isBlank())
                ? Path.of(xdg)
                : Path.of(System.getProperty("user.home"), ".config");
        return base.resolve("steam").resolve("worker-failures.json");
    }

    public int window() {
        return window;
    }

    public int threshold() {
        return threshold;
    }

    public long demotionSeconds() {
        return demotionSeconds;
    }

    /** Records one finished {@code CODE} run for {@code agentId}. */
    public synchronized void recordOutcome(String agentId, boolean success) {
        if (agentId == null || agentId.isBlank()) {
            return;
        }
        locked(() -> {
            long now = clock.getAsLong();
            Map<String, AgentState> states = load(now);
            AgentState prev = states.getOrDefault(agentId, new AgentState(List.of(), 0L, 0));
            List<Boolean> recent = new ArrayList<>(prev.recent());
            recent.add(success);
            while (recent.size() > window) {
                recent.remove(0);
            }
            boolean demoted = prev.demotedUntilEpochSec() > now;
            if (success) {
                // A successful run ends any active demotion.
                states.put(agentId, new AgentState(recent, 0L, 0));
            } else {
                long failures = recent.stream().filter(ok -> !ok).count();
                if (failures >= threshold && !demoted) {
                    // Start a fresh window once the demotion lapses.
                    states.put(agentId, new AgentState(List.of(), now + demotionSeconds, (int) failures));
                } else {
                    states.put(agentId, new AgentState(recent, prev.demotedUntilEpochSec(), prev.demotionFailures()));
                }
            }
            persist(states);
        });
    }

    public synchronized boolean isDemoted(String agentId) {
        return activeDemotion(agentId).isPresent();
    }

    public synchronized Optional<Demotion> activeDemotion(String agentId) {
        long now = clock.getAsLong();
        AgentState state = load(now).get(agentId);
        if (state == null || state.demotedUntilEpochSec() <= now) {
            return Optional.empty();
        }
        return Optional.of(new Demotion(agentId, state.demotedUntilEpochSec(), state.demotionFailures(), window));
    }

    public synchronized List<Demotion> listActive() {
        long now = clock.getAsLong();
        List<Demotion> out = new ArrayList<>();
        load(now).forEach((id, state) -> {
            if (state.demotedUntilEpochSec() > now) {
                out.add(new Demotion(id, state.demotedUntilEpochSec(), state.demotionFailures(), window));
            }
        });
        return List.copyOf(out);
    }

    public synchronized void clear(String agentId) {
        locked(() -> {
            Map<String, AgentState> states = load(clock.getAsLong());
            if (states.remove(agentId) != null) {
                persist(states);
            }
        });
    }

    public synchronized void clearAll() {
        locked(() -> persist(new LinkedHashMap<>()));
    }

    private Map<String, AgentState> load(long now) {
        if (!Files.isRegularFile(storePath)) {
            return new LinkedHashMap<>();
        }
        try {
            Map<String, AgentState> raw = MAPPER.readValue(
                    storePath.toFile(), new TypeReference<Map<String, AgentState>>() {});
            Map<String, AgentState> out = new LinkedHashMap<>();
            if (raw != null) {
                raw.forEach((id, state) -> {
                    if (id != null && state != null) {
                        // An expired demotion starts over with a clean window.
                        out.put(id, state.demotedUntilEpochSec() > 0 && state.demotedUntilEpochSec() <= now
                                ? new AgentState(List.of(), 0L, 0) : state);
                    }
                });
            }
            return out;
        } catch (IOException e) {
            return new LinkedHashMap<>();
        }
    }

    /** Serializes read-modify-write cycles across threads and processes via an advisory lock file. */
    private void locked(Runnable action) {
        Path lockFile = storePath.resolveSibling(storePath.getFileName() + ".lock");
        Path canonicalLock = canonicalLockKey(lockFile);
        synchronized (JVM_LOCKS.computeIfAbsent(canonicalLock, ignored -> new Object())) {
            FileChannel channel = null;
            FileLock lock = null;
            try {
                Path parent = lockFile.getParent();
                if (parent != null) {
                    Files.createDirectories(parent);
                }
                channel = FileChannel.open(lockFile, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                lock = channel.lock();
            } catch (IOException | OverlappingFileLockException e) {
                // Best-effort: never fail a user task over cache I/O.
                closeQuietly(lock);
                closeQuietly(channel);
                action.run();
                return;
            }
            try {
                action.run();
            } finally {
                closeQuietly(lock);
                closeQuietly(channel);
            }
        }
    }

    private static Path canonicalLockKey(Path lockFile) {
        Path abs = lockFile.toAbsolutePath().normalize();
        Path parent = abs.getParent();
        if (parent != null) {
            try {
                Files.createDirectories(parent);
                return parent.toRealPath().resolve(abs.getFileName());
            } catch (IOException ignored) {
                // Fall back to normalized absolute path.
            }
        }
        return abs;
    }

    private void persist(Map<String, AgentState> states) {
        Path tmp = null;
        try {
            Path parent = storePath.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            tmp = storePath.resolveSibling(storePath.getFileName() + ".tmp." + ProcessHandle.current().pid());
            MAPPER.writeValue(tmp.toFile(), states);
            try {
                Files.move(tmp, storePath, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException ex) {
                Files.move(tmp, storePath, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException ignored) {
            if (tmp != null) {
                try {
                    Files.deleteIfExists(tmp);
                } catch (IOException ignoredToo) {
                    // Nothing more to do.
                }
            }
        }
    }

    private static int envInt(String name, int fallback) {
        String raw = System.getenv(name);
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        try {
            int value = Integer.parseInt(raw.trim());
            return value > 0 ? value : fallback;
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private static void closeQuietly(AutoCloseable c) {
        if (c != null) {
            try {
                c.close();
            } catch (Exception ignored) {
                // ignore
            }
        }
    }
}

package io.speedle.steam.agent;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import io.speedle.steam.model.CooldownEntry;
import io.speedle.steam.model.FailureKind;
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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * Persistent circuit-breaker registry tracking temporary CLI cooldowns across invocations.
 */
public final class CooldownStore {
    private static final ObjectMapper MAPPER = new ObjectMapper()
            .enable(SerializationFeature.INDENT_OUTPUT);
    private static final ConcurrentHashMap<Path, Object> JVM_LOCKS = new ConcurrentHashMap<>();

    private final Path storePath;
    private final Consumer<String> warnings;
    private final AtomicBoolean lockWarningReported = new AtomicBoolean();

    public CooldownStore() {
        this(defaultStorePath());
    }

    public CooldownStore(Path storePath) {
        this(storePath, System.err::println);
    }

    /** {@code warnings} receives degraded-locking and persistence failure reports. */
    CooldownStore(Path storePath, Consumer<String> warnings) {
        this.storePath = storePath;
        this.warnings = warnings == null ? message -> { } : warnings;
    }

    public Path storePath() {
        return storePath;
    }

    public static Path defaultStorePath() {
        String xdg = System.getenv("XDG_CONFIG_HOME");
        Path base = (xdg != null && !xdg.isBlank())
                ? Path.of(xdg)
                : Path.of(System.getProperty("user.home"), ".config");
        return base.resolve("steam").resolve("cooldowns.json");
    }

    public static final String MODEL_KEY_SEPARATOR = "::";
    private static final String DEFAULT_MODEL_LABEL = "<default>";

    /**
     * Storage key for a model-level cooldown. A {@code null} model maps to the CLI default model.
     */
    public static String cooldownKey(String agentId, String model) {
        return agentId + MODEL_KEY_SEPARATOR + (model == null || model.isBlank() ? DEFAULT_MODEL_LABEL : model);
    }

    /** Agent-level cooldown only (auth, binary, unavailable, or an exhausted agent). */
    public synchronized Optional<CooldownEntry> activeFor(String agentId, long nowEpochSec) {
        Map<String, CooldownEntry> entries = loadActive(nowEpochSec);
        return Optional.ofNullable(entries.get(agentId));
    }

    /** All active cooldowns, agent-level and model-level. */
    public synchronized List<CooldownEntry> listActive(long nowEpochSec) {
        return List.copyOf(loadActive(nowEpochSec).values());
    }

    public synchronized Optional<CooldownEntry> activeModelCooldown(String agentId, String model, long nowEpochSec) {
        return Optional.ofNullable(loadActive(nowEpochSec).get(cooldownKey(agentId, model)));
    }

    public synchronized boolean isModelCoolingDown(String agentId, String model, long nowEpochSec) {
        return activeModelCooldown(agentId, model, nowEpochSec).isPresent();
    }

    /**
     * Records a cooldown scoped to one model of an agent, leaving the agent itself available.
     */
    public synchronized CooldownEntry recordModel(
            String agentId, String model, FailureKind kind, long durationSeconds, String detail
    ) {
        long now = Instant.now().getEpochSecond();
        long ttl = durationSeconds > 0 ? durationSeconds : Math.max(30L, kind.defaultCooldownSeconds());
        String label = model == null || model.isBlank() ? DEFAULT_MODEL_LABEL : model;
        CooldownEntry entry = new CooldownEntry(agentId, kind, detail, now, now + ttl, label);
        recordEntry(cooldownKey(agentId, model), entry);
        return entry;
    }

    public synchronized CooldownEntry record(String agentId, FailureKind kind, long durationSeconds, String reason) {
        long now = Instant.now().getEpochSecond();
        long ttl = durationSeconds > 0 ? durationSeconds : Math.max(30L, kind.defaultCooldownSeconds());
        CooldownEntry entry = new CooldownEntry(agentId, kind, reason, now, now + ttl);
        recordEntry(agentId, entry);
        return entry;
    }

    private void recordEntry(String key, CooldownEntry entry) {
        locked(() -> {
            Map<String, CooldownEntry> entries = loadActive(Instant.now().getEpochSecond());
            entries.put(key, entry);
            persist(entries);
        });
    }

    public synchronized void clear(String agentId) {
        locked(() -> {
            Map<String, CooldownEntry> entries = loadActive(Instant.now().getEpochSecond());
            boolean changed = entries.entrySet().removeIf(e -> {
                CooldownEntry entry = e.getValue();
                String entryAgentId = entry == null ? null : entry.agentId();
                if (entryAgentId != null) {
                    return entryAgentId.equalsIgnoreCase(agentId);
                }
                String key = e.getKey();
                return agentId != null
                    && (key.equals(agentId) || key.startsWith(agentId + MODEL_KEY_SEPARATOR));
            });
            if (changed) {
                persist(entries);
            }
        });
    }

    public synchronized void clearAll() {
        locked(() -> persist(Map.of()));
    }

    /**
     * Serializes read-modify-write cycles across threads and processes via a sibling lock file.
     *
     * <p>The action always runs exactly once. If the advisory file lock is unavailable (unsupported
     * file system, unwritable or non-file lock path, overlapping lock), the update still runs under
     * the in-JVM monitor and the degraded cross-process protection is reported. A pending interrupt
     * is cleared before the lock is acquired and restored only after the action and lock cleanup,
     * so a cancellation that arrives during failover cannot make an interruptible channel silently
     * drop a cooldown. An interrupt during acquisition is likewise kept for the caller.
     */
    void locked(Runnable action) {
        Path lockFile = storePath.toAbsolutePath().resolveSibling(storePath.getFileName() + ".lock");
        Path monitorKey = lockFile.normalize();
        try {
            Files.createDirectories(lockFile.getParent());
            monitorKey = lockFile.getParent().toRealPath().resolve(lockFile.getFileName());
        } catch (IOException | RuntimeException e) {
            reportLockUnavailable(lockFile, e);
        }
        // Clear a pending interrupt for the whole lock/action/cleanup sequence and restore it only
        // at the end, so interruptible channels cannot abort the lock or the cooldown persistence.
        boolean interrupted = Thread.interrupted();
        try {
            synchronized (JVM_LOCKS.computeIfAbsent(monitorKey, ignored -> new Object())) {
                FileChannel channel = null;
                FileLock lock = null;
                try {
                    channel = FileChannel.open(monitorKey, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                    lock = channel.lock();
                } catch (IOException | OverlappingFileLockException | UnsupportedOperationException e) {
                    // An interrupt arriving during acquisition (ClosedByInterruptException or
                    // FileLockInterruptionException) is remembered for the caller and cleared so the
                    // single, degraded update below can still persist.
                    interrupted |= Thread.interrupted();
                    reportLockUnavailable(monitorKey, e);
                    closeQuietly(channel);
                    channel = null;
                }
                try {
                    action.run();
                } finally {
                    if (lock != null) {
                        try {
                            lock.release();
                        } catch (IOException ignored) {
                            // Closing the channel below releases the lock as well.
                        }
                    }
                    closeQuietly(channel);
                }
            }
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private void reportLockUnavailable(Path lockFile, Exception cause) {
        if (lockWarningReported.compareAndSet(false, true)) {
            warnings.accept("steam: cooldown lock " + lockFile + " is unavailable ("
                    + describe(cause) + "); updating " + storePath + " without cross-process locking");
        }
    }

    private static String describe(Exception e) {
        return e.getMessage() == null ? e.getClass().getSimpleName()
                : e.getClass().getSimpleName() + ": " + e.getMessage();
    }

    private static void closeQuietly(FileChannel channel) {
        if (channel != null) {
            try {
                channel.close();
            } catch (IOException ignored) {
                // Nothing more to do.
            }
        }
    }

    private Map<String, CooldownEntry> loadActive(long nowEpochSec) {
        if (!Files.isRegularFile(storePath)) {
            return new LinkedHashMap<>();
        }
        try {
            Map<String, CooldownEntry> raw = MAPPER.readValue(
                    storePath.toFile(),
                    new TypeReference<Map<String, CooldownEntry>>() {}
            );
            Map<String, CooldownEntry> active = new LinkedHashMap<>();
            if (raw != null) {
                for (Map.Entry<String, CooldownEntry> e : raw.entrySet()) {
                    if (e.getValue() != null
                            && e.getValue().kind() != FailureKind.MODEL_UNAVAILABLE
                            && e.getValue().isActive(nowEpochSec)) {
                        active.put(e.getKey(), e.getValue());
                    }
                }
            }
            return active;
        } catch (IOException e) {
            return new LinkedHashMap<>();
        }
    }

    private void persist(Map<String, CooldownEntry> entries) {
        Path tmp = storePath.resolveSibling(storePath.getFileName() + ".tmp." + ProcessHandle.current().pid());
        try {
            MAPPER.writeValue(tmp.toFile(), entries);
            try {
                Files.move(tmp, storePath, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException ex) {
                Files.move(tmp, storePath, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException e) {
            warnings.accept("steam: failed to persist cooldowns to " + storePath + " (" + describe(e) + ")");
            try {
                Files.deleteIfExists(tmp);
            } catch (IOException ignoredToo) {
                // Nothing more to do.
            }
        }
    }
}

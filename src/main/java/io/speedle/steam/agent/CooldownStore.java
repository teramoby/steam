package io.speedle.steam.agent;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import io.speedle.steam.model.CooldownEntry;
import io.speedle.steam.model.FailureKind;
import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Persistent circuit-breaker registry tracking temporary CLI cooldowns across invocations.
 */
public final class CooldownStore {
    private static final ObjectMapper MAPPER = new ObjectMapper()
            .enable(SerializationFeature.INDENT_OUTPUT);

    private final Path storePath;

    public CooldownStore() {
        this(defaultStorePath());
    }

    public CooldownStore(Path storePath) {
        this.storePath = storePath;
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
        Map<String, CooldownEntry> entries = loadActive(now);
        String label = model == null || model.isBlank() ? DEFAULT_MODEL_LABEL : model;
        CooldownEntry entry = new CooldownEntry(agentId, kind, detail, now, now + ttl, label);
        entries.put(cooldownKey(agentId, model), entry);
        persist(entries);
        return entry;
    }

    public synchronized CooldownEntry record(String agentId, FailureKind kind, long durationSeconds, String reason) {
        long now = Instant.now().getEpochSecond();
        long ttl = durationSeconds > 0 ? durationSeconds : Math.max(30L, kind.defaultCooldownSeconds());
        Map<String, CooldownEntry> entries = loadActive(now);
        CooldownEntry entry = new CooldownEntry(agentId, kind, reason, now, now + ttl);
        entries.put(agentId, entry);
        persist(entries);
        return entry;
    }

    public synchronized void clear(String agentId) {
        long now = Instant.now().getEpochSecond();
        Map<String, CooldownEntry> entries = loadActive(now);
        boolean changed = entries.remove(agentId) != null;
        changed |= entries.keySet().removeIf(key -> key.startsWith(agentId + MODEL_KEY_SEPARATOR));
        if (changed) {
            persist(entries);
        }
    }

    public synchronized void clearAll() {
        persist(Map.of());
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
        try {
            Path parent = storePath.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Path tmp = storePath.resolveSibling(storePath.getFileName() + ".tmp." + ProcessHandle.current().pid());
            MAPPER.writeValue(tmp.toFile(), entries);
            try {
                Files.move(tmp, storePath, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException ex) {
                Files.move(tmp, storePath, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException ignored) {
            // Best-effort persistence; never crash a user task over cache I/O
        }
    }
}

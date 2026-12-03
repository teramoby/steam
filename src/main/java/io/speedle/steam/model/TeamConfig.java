package io.speedle.steam.model;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Persistent Coordinator-Worker team selection and per-role model/effort overrides.
 *
 * <p>{@code coordinator} is a CLI id such as {@code claude}, {@code agy}, {@code kiro}, or
 * {@code codex}. {@code null} or {@code auto} means the orchestrator picks the healthiest CLI
 * by {@code PLAN} strength. {@code workers} empty means every healthy installed CLI may code.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record TeamConfig(
        String coordinator,
        List<String> backupCoordinators,
        List<String> workers,
        int maxParallelWorkers,
        @JsonInclude(JsonInclude.Include.NON_EMPTY)
        Map<String, ModelOptions> coordinatorOptions,
        @JsonInclude(JsonInclude.Include.NON_EMPTY)
        Map<String, ModelOptions> workerOptions,
        @JsonInclude(JsonInclude.Include.NON_EMPTY)
        Map<String, Integer> workerLimits
) {
    public TeamConfig(
            String coordinator,
            List<String> backupCoordinators,
            List<String> workers,
            int maxParallelWorkers,
            Map<String, ModelOptions> coordinatorOptions,
            Map<String, ModelOptions> workerOptions
    ) {
        this(coordinator, backupCoordinators, workers, maxParallelWorkers,
                coordinatorOptions, workerOptions, Map.of());
    }

    public TeamConfig(
            String coordinator,
            List<String> backupCoordinators,
            List<String> workers,
            int maxParallelWorkers
    ) {
        this(coordinator, backupCoordinators, workers, maxParallelWorkers, Map.of(), Map.of());
    }

    public TeamConfig {
        coordinator = normalizeId(coordinator);
        backupCoordinators = normalizeIds(backupCoordinators);
        workers = normalizeIds(workers);
        if (maxParallelWorkers <= 0) {
            maxParallelWorkers = 3;
        }
        coordinatorOptions = normalizeOptions(coordinatorOptions, "coordinatorOptions");
        workerOptions = normalizeOptions(workerOptions, "workerOptions");
        workerLimits = normalizeLimits(workerLimits);
    }

    public static TeamConfig autoDefaults() {
        return new TeamConfig(null, List.of(), List.of(), 3, Map.of(), Map.of());
    }

    @JsonIgnore
    public boolean isAutoCoordinator() {
        return coordinator == null;
    }

    private static Map<String, ModelOptions> normalizeOptions(
            Map<String, ModelOptions> raw,
            String fieldName
    ) {
        if (raw == null || raw.isEmpty()) {
            return Map.of();
        }
        Map<String, ModelOptions> out = new LinkedHashMap<>();
        for (Map.Entry<String, ModelOptions> entry : raw.entrySet()) {
            String key = normalizeId(entry.getKey());
            if (key == null) {
                throw new IllegalArgumentException(
                        fieldName + " contains an invalid agent id: " + entry.getKey());
            }
            ModelOptions value = entry.getValue();
            if (value == null) {
                throw new IllegalArgumentException(
                        fieldName + " for agent '" + key + "' must not be null");
            }
            if (out.putIfAbsent(key, value) != null) {
                throw new IllegalArgumentException("Duplicate agent id '" + key + "' in " + fieldName);
            }
        }
        out.values().removeIf(ModelOptions::isEmpty);
        return out.isEmpty() ? Map.of() : Collections.unmodifiableMap(out);
    }

    private static Map<String, Integer> normalizeLimits(Map<String, Integer> raw) {
        if (raw == null || raw.isEmpty()) {
            return Map.of();
        }
        Map<String, Integer> out = new LinkedHashMap<>();
        for (Map.Entry<String, Integer> entry : raw.entrySet()) {
            String key = normalizeId(entry.getKey());
            if (key == null) {
                throw new IllegalArgumentException(
                        "workerLimits contains an invalid agent id: " + entry.getKey());
            }
            Integer value = entry.getValue();
            if (value == null || value < 1) {
                throw new IllegalArgumentException(
                        "workerLimits for agent '" + key + "' must be a positive integer (>= 1)");
            }
            if (out.putIfAbsent(key, value) != null) {
                throw new IllegalArgumentException("Duplicate agent id '" + key + "' in workerLimits");
            }
        }
        return Collections.unmodifiableMap(out);
    }

    private static List<String> normalizeIds(List<String> raw) {
        if (raw == null || raw.isEmpty()) {
            return List.of();
        }
        List<String> out = new ArrayList<>();
        for (String id : raw) {
            String normalized = normalizeId(id);
            if (normalized != null && !out.contains(normalized)) {
                out.add(normalized);
            }
        }
        return List.copyOf(out);
    }

    private static String normalizeId(String raw) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim();
        if (trimmed.isEmpty() || "auto".equalsIgnoreCase(trimmed)) {
            return null;
        }
        return trimmed.toLowerCase(Locale.ROOT);
    }
}

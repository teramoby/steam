package io.speedle.steam.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Persistent Coordinator-Worker team selection.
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
        int maxParallelWorkers
) {
    public TeamConfig {
        coordinator = normalizeId(coordinator);
        backupCoordinators = normalizeIds(backupCoordinators);
        workers = normalizeIds(workers);
        if (maxParallelWorkers <= 0) {
            maxParallelWorkers = 3;
        }
    }

    public static TeamConfig autoDefaults() {
        return new TeamConfig(null, List.of(), List.of(), 3);
    }

    public boolean isAutoCoordinator() {
        return coordinator == null;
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

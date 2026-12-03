package io.speedle.steam.model;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;

/**
 * Per-agent model and reasoning-effort overrides.
 *
 * <p>All fields are optional; {@code null} indicates that the value is inherited from a lower
 * precedence layer or the agent's built-in default.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record ModelOptions(
        String model,
        String effort,
        @JsonInclude(JsonInclude.Include.NON_EMPTY)
        List<String> fallbackModels
) {
    public static final ModelOptions EMPTY = new ModelOptions(null, null, List.of());

    public ModelOptions(String model, String effort) {
        this(model, effort, List.of());
    }

    public ModelOptions {
        model = sanitize(model, "model");
        effort = sanitize(effort, "effort");
        fallbackModels = sanitizeModels(fallbackModels);
    }

    @JsonIgnore
    public boolean isEmpty() {
        return model == null && effort == null && fallbackModels.isEmpty();
    }

    /**
     * Returns a copy without fallback models, suitable for a single CLI invocation.
     */
    public ModelOptions withoutFallbacks() {
        return fallbackModels.isEmpty() ? this : new ModelOptions(model, effort, List.of());
    }

    /**
     * Returns a copy of this instance that targets exactly {@code targetModel} and no fallbacks.
     */
    public ModelOptions forModel(String targetModel) {
        return new ModelOptions(targetModel, effort, List.of());
    }

    /**
     * Overlays non-null fields from {@code override} onto this instance.
     */
    public ModelOptions merge(ModelOptions override) {
        if (override == null || override.isEmpty()) {
            return this;
        }
        return new ModelOptions(
                override.model != null ? override.model : this.model,
                override.effort != null ? override.effort : this.effort,
                override.fallbackModels.isEmpty() ? this.fallbackModels : override.fallbackModels
        );
    }

    private static String sanitize(String raw, String fieldName) {
        if (raw == null) {
            return null;
        }
        for (int i = 0; i < raw.length(); i++) {
            if (Character.isISOControl(raw.charAt(i))) {
                throw new IllegalArgumentException(fieldName + " must not contain control characters");
            }
        }
        String trimmed = raw.trim();
        if (trimmed.isEmpty()) {
            throw new IllegalArgumentException(fieldName + " must not be blank");
        }
        return trimmed;
    }

    private static List<String> sanitizeModels(List<String> raw) {
        if (raw == null || raw.isEmpty()) {
            return List.of();
        }
        LinkedHashSet<String> out = new LinkedHashSet<>();
        for (String item : raw) {
            if (item == null) {
                throw new IllegalArgumentException("fallbackModels must not contain null entries");
            }
            out.add(sanitize(item, "fallbackModels entry"));
        }
        return List.copyOf(new ArrayList<>(out));
    }
}

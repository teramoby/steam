package io.speedle.steam.model;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * Per-agent model and reasoning-effort overrides.
 *
 * <p>Both fields are optional; {@code null} indicates that the value is inherited from a lower
 * precedence layer or the agent's built-in default.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record ModelOptions(
        String model,
        String effort
) {
    public static final ModelOptions EMPTY = new ModelOptions(null, null);

    public ModelOptions {
        model = sanitize(model, "model");
        effort = sanitize(effort, "effort");
    }

    @JsonIgnore
    public boolean isEmpty() {
        return model == null && effort == null;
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
                override.effort != null ? override.effort : this.effort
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
}

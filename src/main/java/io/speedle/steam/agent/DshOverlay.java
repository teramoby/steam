package io.speedle.steam.agent;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/** The DSH overlay replaces the whole model-selection row, including the provider route. */
final class DshOverlay {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Pattern ROUTE = Pattern.compile("([A-Za-z0-9][A-Za-z0-9._-]*)/(.+)");

    private DshOverlay() {}

    static Map<String, String> selection(String id, String model, String effort) {
        if (model == null && effort == null) return Map.of();
        var route = ROUTE.matcher(model == null ? "" : model);
        if (!route.matches() || route.group(2).isBlank()) {
            throw new IllegalArgumentException("Agent '" + id + "' requires a fully qualified provider/model "
                    + "for model or effort overrides (for example deepseek-official/deepseek-flash).");
        }
        Map<String, String> selection = new HashMap<>();
        selection.put("provider", route.group(1));
        selection.put("model", route.group(2));
        if (effort != null) selection.put("reasoningEffort", effort);
        return Map.copyOf(selection);
    }

    /** DSH applies patches from left to right. Keep custom patches and apply role selection last. */
    static int insertionPoint(List<String> template) {
        int afterPatch = 0;
        for (int i = 0; i < template.size() && !template.get(i).equals("--"); i++) {
            if (template.get(i).equals("--patch")) {
                if (i + 1 >= template.size() || template.get(i + 1).startsWith("-")
                        || template.get(i + 1).equals("{prompt}")) {
                    throw new IllegalArgumentException("DSH template --patch requires a file path");
                }
                afterPatch = ++i + 1;
            } else if (template.get(i).startsWith("--patch=")) {
                afterPatch = i + 1;
            }
        }
        return afterPatch;
    }

    static void write(Path path, Map<String, String> selection) throws IOException {
        JSON.writeValue(path.toFile(), List.of(Map.of("id", "agent-default-model", "config", selection)));
    }
}

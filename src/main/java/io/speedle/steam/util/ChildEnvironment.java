package io.speedle.steam.util;

import java.util.Map;

/** Removes parent-only credentials from the environment of child processes. */
public final class ChildEnvironment {
    /** Credential used only by Steam's own DeepSeek intake client. */
    public static final String DEEPSEEK_API_KEY = "DEEPSEEK_API_KEY";

    private ChildEnvironment() {
    }

    /** Removes the intake credential from {@code env}; all other entries are kept. */
    public static void scrub(Map<String, String> env) {
        // Case-insensitive so the removal also holds on Windows.
        env.keySet().removeIf(k -> k.equalsIgnoreCase(DEEPSEEK_API_KEY));
    }

    /** Scrubs the environment of {@code pb} and returns it. */
    public static ProcessBuilder scrub(ProcessBuilder pb) {
        scrub(pb.environment());
        return pb;
    }
}

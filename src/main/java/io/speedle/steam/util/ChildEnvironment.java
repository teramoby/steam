package io.speedle.steam.util;

import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** Removes parent-only credentials from the environment of child processes. */
public final class ChildEnvironment {
    /** Credential used only by Steam's own DeepSeek intake client. */
    public static final String DEEPSEEK_API_KEY = "DEEPSEEK_API_KEY";

    /** Comma-separated names or {@code PREFIX*} globs that worker processes may keep. */
    public static final String PASS_ENV_VARIABLE = "STEAM_PASS_ENV";

    private static final Set<String> DENIED_NAMES = Set.of(
            DEEPSEEK_API_KEY, "GH_TOKEN", "GITHUB_TOKEN", "GH_ENTERPRISE_TOKEN",
            "GITHUB_ENTERPRISE_TOKEN", "NPM_TOKEN", "NODE_AUTH_TOKEN", "ARK_API_KEY",
            "SSH_AUTH_SOCK", "SSH_AGENT_PID", "GIT_ASKPASS", "SSH_ASKPASS",
            "GOOGLE_APPLICATION_CREDENTIALS", "KUBECONFIG", "DOCKER_CONFIG", "PGPASSWORD",
            "MYSQL_PWD", "VAULT_TOKEN", "HF_TOKEN", "PYPI_TOKEN", "TWINE_PASSWORD",
            "CARGO_REGISTRY_TOKEN");

    private static final List<String> DENIED_PREFIXES = List.of(
            "AWS_", "AZURE_", "ARM_", "GCP_", "GCLOUD_", "CLOUDSDK_", "CF_", "CLOUDFLARE_",
            "DIGITALOCEAN_", "HEROKU_", "VOLC", "ALIBABA_CLOUD_", "TENCENTCLOUD_", "TF_VAR_",
            "ORG_GRADLE_PROJECT_", "HOMEBREW_GITHUB_", "NPM_CONFIG__");

    /** Token-boundary match, so {@code TOKENIZERS_PARALLELISM} is kept. */
    private static final Pattern DENIED_PATTERN = Pattern.compile(
            "(^|_)(SECRETS?|TOKENS?|PASSWORD|PASSWD|PASSPHRASE|API_?KEY|ACCESS_?KEY|PRIVATE_?KEY"
                    + "|CREDENTIALS?|AUTH_?TOKEN)(_|$)");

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

    /**
     * Strips host credentials from a worker's environment. Variables matching {@code passEnv}
     * (exact names or {@code PREFIX*} globs, case-insensitive) or the {@code STEAM_PASS_ENV}
     * variable of {@code env} itself are kept. The intake key is removed in every case. Only
     * names are inspected; values are never read.
     */
    public static void scrubForWorker(Map<String, String> env, Collection<String> passEnv) {
        List<String> pass = new java.util.ArrayList<>();
        if (passEnv != null) {
            pass.addAll(passEnv);
        }
        String global = null;
        for (Map.Entry<String, String> e : env.entrySet()) {
            if (e.getKey().equalsIgnoreCase(PASS_ENV_VARIABLE)) {
                global = e.getValue();
            }
        }
        if (global != null) {
            for (String part : global.split(",")) {
                if (!part.isBlank()) {
                    pass.add(part.trim());
                }
            }
        }
        env.keySet().removeIf(k -> !allowed(k, pass) && isCredential(k));
        scrub(env);
    }

    /** Whether the variable name looks like a host credential (ignoring any pass list). */
    public static boolean isCredential(String name) {
        String n = name.toUpperCase(Locale.ROOT);
        if (DENIED_NAMES.contains(n)) {
            return true;
        }
        for (String prefix : DENIED_PREFIXES) {
            if (n.startsWith(prefix)) {
                return true;
            }
        }
        return DENIED_PATTERN.matcher(n).find();
    }

    private static boolean allowed(String name, List<String> pass) {
        if (name.equalsIgnoreCase(DEEPSEEK_API_KEY)) {
            return false;
        }
        for (String rule : pass) {
            if (matches(rule, name)) {
                return true;
            }
        }
        return false;
    }

    /** Matches {@code name} against an exact name or a trailing-{@code *} prefix glob. */
    public static boolean matches(String rule, String name) {
        if (rule.endsWith("*")) {
            return name.regionMatches(true, 0, rule, 0, rule.length() - 1);
        }
        return rule.equalsIgnoreCase(name);
    }
}

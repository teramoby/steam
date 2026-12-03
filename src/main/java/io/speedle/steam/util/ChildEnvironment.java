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

    /**
     * Legacy operator-token variable. It no longer grants any authority (a same-UID worker may be able
     * to read the parent's initial environment), but it stays reserved: it is still scrubbed from every
     * child process and no profile or pass-through rule may supply it.
     */
    public static final String INBOX_OPERATOR_TOKEN = "STEAM_INBOX_OPERATOR_TOKEN";

    /**
     * Reserved worker variable carrying the task-specific inbox ACK capability. Steam sets it only for
     * the CODE worker of the owning task, after scrubbing and profile injection; inherited or
     * profile-provided values are always removed.
     */
    public static final String INBOX_ACK_SECRET = "STEAM_INBOX_ACK_SECRET";

    /** Variables no child process may inherit and no profile or pass-through rule may supply. */
    public static final List<String> RESERVED_NAMES = List.of(
            DEEPSEEK_API_KEY, INBOX_OPERATOR_TOKEN, INBOX_ACK_SECRET);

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

    /**
     * Removes the intake credential and Steam's reserved inbox credentials from {@code env}; all
     * other entries are kept.
     */
    public static void scrub(Map<String, String> env) {
        // Case-insensitive so the removal also holds on Windows.
        env.keySet().removeIf(ChildEnvironment::isReserved);
    }

    /** Whether {@code name} is a reserved Steam credential variable (case-insensitive). */
    public static boolean isReserved(String name) {
        if (name == null) {
            return false;
        }
        for (String reserved : RESERVED_NAMES) {
            if (reserved.equalsIgnoreCase(name)) {
                return true;
            }
        }
        return false;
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
        if (isReserved(name)) {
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

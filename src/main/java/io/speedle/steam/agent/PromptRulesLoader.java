package io.speedle.steam.agent;

import java.io.IOException;
import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

/**
 * Loads optional shared prompt rules from the user config directory and the project
 * {@code .steam/rules.md}, with deterministic global-then-project precedence and a hard
 * character bound. Rule file text is used literally — environment variables and secrets are
 * never expanded or interpolated.
 */
public final class PromptRulesLoader {
    public static final int DEFAULT_MAX_CHARS = 16_000;
    public static final String TRUNCATION_MARKER = "...[truncated]";

    public static final String SCOPE_GLOBAL = "global";
    public static final String SCOPE_PROJECT = "project";

    private final Path configHome;
    private final int maxTotalChars;

    public PromptRulesLoader() {
        this(defaultConfigHome(), DEFAULT_MAX_CHARS);
    }

    public PromptRulesLoader(Path configHome) {
        this(configHome, DEFAULT_MAX_CHARS);
    }

    public PromptRulesLoader(Path configHome, int maxTotalChars) {
        this.configHome = configHome == null ? defaultConfigHome() : configHome;
        this.maxTotalChars = Math.max(0, maxTotalChars);
    }

    public static Path defaultConfigHome() {
        // Optional override for in-process tests that cannot mutate XDG_CONFIG_HOME.
        String override = System.getProperty("steam.config.home");
        if (override != null && !override.isBlank()) {
            return Path.of(override);
        }
        String xdg = System.getenv("XDG_CONFIG_HOME");
        if (xdg != null && !xdg.isBlank()) {
            return Path.of(xdg);
        }
        return Path.of(System.getProperty("user.home", ""), ".config");
    }

    public Path configHome() {
        return configHome;
    }

    public int maxTotalChars() {
        return maxTotalChars;
    }

    public Path globalFile() {
        return configHome.resolve("steam").resolve("rules.md");
    }

    public Path projectFile(Path workspace) {
        if (workspace == null) {
            throw new IllegalArgumentException("workspace must not be null");
        }
        return workspace.toAbsolutePath().normalize().resolve(".steam").resolve("rules.md");
    }

    /**
     * Loads active rule sources for {@code workspace}. Missing, blank or unreadable files are
     * skipped. Global rules come first; project rules follow. The combined text is capped at
     * {@link #maxTotalChars()}.
     */
    public LoadedRules load(Path workspace) {
        Objects.requireNonNull(workspace, "workspace");
        List<RuleSource> sources = new ArrayList<>(2);
        StringBuilder combined = new StringBuilder();
        boolean truncated = false;

        truncated |= appendSource(sources, combined, SCOPE_GLOBAL, globalFile());
        truncated |= appendSource(sources, combined, SCOPE_PROJECT, projectFile(workspace));

        return new LoadedRules(List.copyOf(sources), combined.toString(), truncated);
    }

    private boolean appendSource(
            List<RuleSource> sources,
            StringBuilder combined,
            String scope,
            Path path
    ) {
        // Read one past the total budget so oversized files are detected without loading everything.
        String body = readLiteral(path, maxTotalChars + 1);
        if (body == null) {
            return false;
        }

        Path absolute = path.toAbsolutePath().normalize();
        String header = combined.isEmpty()
                ? scopeHeader(scope)
                : "\n\n" + scopeHeader(scope);
        int remaining = maxTotalChars - combined.length();
        if (remaining <= header.length()) {
            sources.add(new RuleSource(scope, absolute, body.length(), true));
            return true;
        }

        int availableForBody = remaining - header.length();
        boolean sourceTruncated = body.length() > availableForBody;
        String included;
        if (!sourceTruncated) {
            included = body;
        } else if (availableForBody <= TRUNCATION_MARKER.length()) {
            // Not enough room for a full marker; keep a raw prefix within budget.
            included = body.substring(0, availableForBody);
        } else {
            int keep = availableForBody - TRUNCATION_MARKER.length();
            included = body.substring(0, keep) + TRUNCATION_MARKER;
        }

        combined.append(header).append(included);
        sources.add(new RuleSource(scope, absolute, body.length(), sourceTruncated));
        return sourceTruncated;
    }

    private static String scopeHeader(String scope) {
        if (SCOPE_GLOBAL.equals(scope)) {
            return "GLOBAL RULES:\n";
        }
        if (SCOPE_PROJECT.equals(scope)) {
            return "PROJECT RULES:\n";
        }
        return scope.toUpperCase(Locale.ROOT) + " RULES:\n";
    }

    /**
     * Reads a UTF-8 rules file literally up to {@code maxChars}. Returns {@code null} when the
     * file is missing, not a regular file, blank after trim, or unreadable. Does not expand
     * environment variables.
     */
    private static String readLiteral(Path path, int maxChars) {
        if (path == null || maxChars <= 0 || !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
            return null;
        }
        try {
            String raw = readPrefix(path, maxChars);
            if (raw == null || raw.isBlank()) {
                return null;
            }
            return stripTrailingNewlines(raw);
        } catch (IOException | SecurityException ignored) {
            return null;
        }
    }

    private static String readPrefix(Path file, int maxChars) throws IOException {
        try (Reader reader = new InputStreamReader(
                Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS),
                StandardCharsets.UTF_8.newDecoder())) {
            StringBuilder content = new StringBuilder(Math.min(maxChars, 4096));
            char[] buffer = new char[4096];
            int count;
            while (content.length() < maxChars && (count = reader.read(buffer)) != -1) {
                int allowed = Math.min(count, maxChars - content.length());
                content.append(buffer, 0, allowed);
            }
            return content.toString();
        }
    }

    private static String stripTrailingNewlines(String raw) {
        int end = raw.length();
        while (end > 0) {
            char c = raw.charAt(end - 1);
            if (c != '\n' && c != '\r') {
                break;
            }
            end--;
        }
        return raw.substring(0, end);
    }

    /**
     * One loaded rules file that contributed to the assembled prompt text.
     *
     * @param scope     {@link #SCOPE_GLOBAL} or {@link #SCOPE_PROJECT}
     * @param path      absolute path of the rules file
     * @param charCount character count of the file body observed before assembly truncation
     * @param truncated whether this source was truncated to fit the bound
     */
    public record RuleSource(String scope, Path path, int charCount, boolean truncated) {
        public RuleSource {
            scope = scope == null ? "" : scope;
            path = path == null ? null : path.toAbsolutePath().normalize();
        }
    }

    /**
     * Assembled rules ready for prompt injection or CLI/REPL display.
     *
     * @param sources      active sources in precedence order (global then project)
     * @param combinedText assembled text (empty when no rules are configured)
     * @param truncated    whether the combined text hit the character bound
     */
    public record LoadedRules(List<RuleSource> sources, String combinedText, boolean truncated) {
        public LoadedRules {
            sources = sources == null ? List.of() : List.copyOf(sources);
            combinedText = combinedText == null ? "" : combinedText;
        }

        public boolean isEmpty() {
            return combinedText.isBlank();
        }
    }
}

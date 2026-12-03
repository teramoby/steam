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

    /** Cap for counting characters in oversized files without loading the whole file into memory. */
    private static final int CHAR_COUNT_SCAN_LIMIT = 1_000_000;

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
        Path normalizedWorkspace = workspace.toAbsolutePath().normalize();
        List<RuleSource> sources = new ArrayList<>(2);
        StringBuilder combined = new StringBuilder();
        boolean truncated = false;

        truncated |= appendSource(sources, combined, SCOPE_GLOBAL, globalFile(), null);
        truncated |= appendSource(sources, combined, SCOPE_PROJECT, projectFile(normalizedWorkspace), normalizedWorkspace);

        return new LoadedRules(List.copyOf(sources), combined.toString(), truncated);
    }

    private boolean appendSource(
            List<RuleSource> sources,
            StringBuilder combined,
            String scope,
            Path path,
            Path workspaceRoot
    ) {
        ResolvedRulesFile resolved = resolveReadableRulesFile(path, workspaceRoot);
        if (resolved == null) {
            return false;
        }

        ReadResult read = readLiteral(resolved.readablePath(), Math.max(1, maxTotalChars + 1));
        if (read == null || read.prefix().isBlank()) {
            return false;
        }

        String body = stripTrailingNewlines(read.prefix());
        if (body.isBlank()) {
            return false;
        }
        int charCount = Math.max(read.totalChars(), body.length());

        Path absolute = path.toAbsolutePath().normalize();
        String header = combined.isEmpty()
                ? scopeHeader(scope)
                : "\n\n" + scopeHeader(scope);
        int remaining = maxTotalChars - combined.length();

        // Prefer an explicit truncation marker over a silent raw prefix. If the budget cannot hold
        // header + marker, skip including this source's text but still report it as truncated.
        int minimumWithMarker = header.length() + TRUNCATION_MARKER.length();
        if (remaining < minimumWithMarker) {
            sources.add(new RuleSource(scope, absolute, charCount, true));
            return true;
        }

        int availableForBody = remaining - header.length();
        boolean sourceTruncated = body.length() > availableForBody || read.hitScanLimit();
        String included;
        if (!sourceTruncated && body.length() <= availableForBody) {
            included = body;
        } else {
            sourceTruncated = true;
            if (availableForBody <= TRUNCATION_MARKER.length()) {
                included = TRUNCATION_MARKER;
            } else {
                int keep = availableForBody - TRUNCATION_MARKER.length();
                included = body.substring(0, keep) + TRUNCATION_MARKER;
            }
        }

        combined.append(header).append(included);
        sources.add(new RuleSource(scope, absolute, charCount, sourceTruncated));
        return sourceTruncated;
    }

    /**
     * Resolves a rules file path for reading. Global rules may follow symlinks. Project rules may
     * follow symlinks only when the real path stays inside the workspace.
     */
    private static ResolvedRulesFile resolveReadableRulesFile(Path path, Path workspaceRoot) {
        if (path == null) {
            return null;
        }
        try {
            if (Files.isSymbolicLink(path)) {
                Path real = path.toRealPath();
                if (workspaceRoot != null) {
                    Path workspaceReal = workspaceRoot.toRealPath();
                    if (!real.startsWith(workspaceReal)) {
                        return null;
                    }
                }
                if (!Files.isRegularFile(real)) {
                    return null;
                }
                return new ResolvedRulesFile(real);
            }
            if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
                return null;
            }
            return new ResolvedRulesFile(path);
        } catch (IOException | SecurityException ignored) {
            return null;
        }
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
     * Reads a UTF-8 rules file literally. Keeps at most {@code maxKeep} characters in memory while
     * scanning up to {@link #CHAR_COUNT_SCAN_LIMIT} characters so {@code charCount} reflects the
     * real size of moderately large files. Does not expand environment variables.
     */
    private static ReadResult readLiteral(Path path, int maxKeep) {
        if (path == null || maxKeep <= 0) {
            return null;
        }
        try (Reader reader = new InputStreamReader(
                Files.newInputStream(path),
                StandardCharsets.UTF_8.newDecoder())) {
            StringBuilder kept = new StringBuilder(Math.min(maxKeep, 4096));
            char[] buffer = new char[4096];
            int total = 0;
            boolean hitScanLimit = false;
            int count;
            while ((count = reader.read(buffer)) != -1) {
                for (int i = 0; i < count; i++) {
                    total++;
                    if (kept.length() < maxKeep) {
                        kept.append(buffer[i]);
                    }
                    if (total >= CHAR_COUNT_SCAN_LIMIT) {
                        hitScanLimit = true;
                        break;
                    }
                }
                if (hitScanLimit) {
                    break;
                }
            }
            String raw = kept.toString();
            if (raw.isBlank()) {
                return null;
            }
            return new ReadResult(raw, total, hitScanLimit || total > maxKeep);
        } catch (IOException | SecurityException ignored) {
            return null;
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

    private record ResolvedRulesFile(Path readablePath) {}

    private record ReadResult(String prefix, int totalChars, boolean hitScanLimit) {}

    /**
     * One loaded rules file that contributed to the assembled prompt text.
     *
     * @param scope     {@link #SCOPE_GLOBAL} or {@link #SCOPE_PROJECT}
     * @param path      absolute path of the rules file (as configured, before symlink resolution)
     * @param charCount character count observed for the file body (scanned up to 1,000,000)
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

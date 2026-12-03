package io.speedle.steam.agent;

import java.io.IOException;
import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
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

    /** Sentinel markers used when embedding rules into prompts; neutralized inside rule bodies. */
    public static final String BEGIN_SHARED_RULES_MARKER = "--- BEGIN SHARED RULES ---";
    public static final String END_SHARED_RULES_MARKER = "--- END SHARED RULES ---";

    /**
     * Cap for counting characters in oversized files without loading the whole file into memory.
     * Also used by callers that bound trusted Git blob reads ({@code * 4} for UTF-8 worst case).
     */
    public static final int CHAR_COUNT_SCAN_LIMIT = 1_000_000;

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
        return load(workspace, true, null);
    }

    /**
     * Loads rules with optional control over the project layer.
     *
     * @param workspace            project workspace root
     * @param includeProjectFile   when {@code projectBodyOverride} is null, whether to read
     *                             {@code <workspace>/.steam/rules.md}
     * @param projectBodyOverride  when non-null, use this literal text as project rules instead of
     *                             reading the workspace file (e.g. trusted {@code git show} content)
     */
    public LoadedRules load(Path workspace, boolean includeProjectFile, String projectBodyOverride) {
        Objects.requireNonNull(workspace, "workspace");
        Path normalizedWorkspace = workspace.toAbsolutePath().normalize();
        List<RuleSource> sources = new ArrayList<>(2);
        StringBuilder combined = new StringBuilder();
        boolean truncated = false;

        truncated |= appendSource(sources, combined, SCOPE_GLOBAL, globalFile(), null, null);
        if (projectBodyOverride != null) {
            truncated |= appendLiteralSource(
                    sources,
                    combined,
                    SCOPE_PROJECT,
                    projectFile(normalizedWorkspace),
                    projectBodyOverride
            );
        } else if (includeProjectFile) {
            truncated |= appendSource(
                    sources,
                    combined,
                    SCOPE_PROJECT,
                    projectFile(normalizedWorkspace),
                    normalizedWorkspace,
                    null
            );
        }

        return new LoadedRules(List.copyOf(sources), combined.toString(), truncated);
    }

    private boolean appendSource(
            List<RuleSource> sources,
            StringBuilder combined,
            String scope,
            Path path,
            Path workspaceRoot,
            String literalBody
    ) {
        String body;
        int charCount;
        boolean hitScanLimit;
        if (literalBody != null) {
            body = stripTrailingNewlines(literalBody);
            if (body.isBlank()) {
                return false;
            }
            charCount = body.length();
            hitScanLimit = false;
        } else {
            ResolvedRulesFile resolved = resolveReadableRulesFile(path, workspaceRoot);
            if (resolved == null) {
                return false;
            }
            ReadResult read = readLiteral(resolved.readablePath(), Math.max(1, maxTotalChars + 1));
            if (read == null || read.prefix().isBlank()) {
                return false;
            }
            body = stripTrailingNewlines(read.prefix());
            if (body.isBlank()) {
                return false;
            }
            charCount = Math.max(read.totalChars(), body.length());
            hitScanLimit = read.hitScanLimit();
        }

        return appendPreparedBody(sources, combined, scope, path, body, charCount, hitScanLimit);
    }

    private boolean appendLiteralSource(
            List<RuleSource> sources,
            StringBuilder combined,
            String scope,
            Path path,
            String literalBody
    ) {
        return appendSource(sources, combined, scope, path, null, literalBody);
    }

    private boolean appendPreparedBody(
            List<RuleSource> sources,
            StringBuilder combined,
            String scope,
            Path path,
            String rawBody,
            int charCount,
            boolean hitScanLimit
    ) {
        String body = neutralizeFenceMarkers(rawBody);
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
        boolean sourceTruncated = body.length() > availableForBody || hitScanLimit;
        String included;
        if (!sourceTruncated && body.length() <= availableForBody) {
            included = body;
        } else {
            sourceTruncated = true;
            if (availableForBody <= TRUNCATION_MARKER.length()) {
                included = TRUNCATION_MARKER;
            } else {
                int keep = Math.max(0, Math.min(availableForBody - TRUNCATION_MARKER.length(), body.length()));
                if (keep > 0 && Character.isHighSurrogate(body.charAt(keep - 1))) {
                    keep--;
                }
                included = body.substring(0, keep) + TRUNCATION_MARKER;
            }
        }

        combined.append(header).append(included);
        sources.add(new RuleSource(scope, absolute, charCount, sourceTruncated));
        return sourceTruncated;
    }

    /**
     * Resolves a rules file path for reading. Global rules may follow symlinks. Project rules always
     * resolve {@link Path#toRealPath()} and require the real path to stay inside the workspace.
     */
    private static ResolvedRulesFile resolveReadableRulesFile(Path path, Path workspaceRoot) {
        if (path == null) {
            return null;
        }
        try {
            if (workspaceRoot != null) {
                // Project scope: always resolve real paths (covers symlinked parents like .steam →
                // outside) and require containment inside the workspace real path.
                if (!Files.exists(path)) {
                    return null;
                }
                Path realPath = path.toRealPath();
                Path realWorkspace = workspaceRoot.toRealPath();
                if (!realPath.startsWith(realWorkspace)) {
                    return null;
                }
                if (!Files.isRegularFile(realPath)) {
                    return null;
                }
                return new ResolvedRulesFile(realPath);
            }
            // Global scope: may follow symlinks (dotfiles Stow/chezmoi).
            if (Files.isSymbolicLink(path)) {
                Path real = path.toRealPath();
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
     * Neutralizes prompt fence markers so rule files cannot spoof an early end of the advisory block.
     */
    static String neutralizeFenceMarkers(String text) {
        if (text == null || text.isEmpty()) {
            return text == null ? "" : text;
        }
        if (!text.contains("BEGIN SHARED RULES") && !text.contains("END SHARED RULES")) {
            return text;
        }
        return text
                .replace(BEGIN_SHARED_RULES_MARKER, "- - - BEGIN SHARED RULES - - -")
                .replace(END_SHARED_RULES_MARKER, "- - - END SHARED RULES - - -");
    }

    /**
     * Reads a UTF-8 rules file literally. Malformed / unmappable bytes are replaced so non-UTF-8
     * files still contribute text instead of looking missing. Keeps at most {@code maxKeep}
     * characters in memory while scanning up to {@link #CHAR_COUNT_SCAN_LIMIT} characters.
     * Does not expand environment variables.
     */
    private static ReadResult readLiteral(Path path, int maxKeep) {
        if (path == null || maxKeep <= 0) {
            return null;
        }
        CharsetDecoder decoder = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPLACE)
                .onUnmappableCharacter(CodingErrorAction.REPLACE);
        try (Reader reader = new InputStreamReader(Files.newInputStream(path), decoder)) {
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

        /** True when no rule sources contributed (missing/blank/unreadable). */
        public boolean isEmpty() {
            return sources.isEmpty();
        }

        /** True when there is assembled text to inject into prompts. */
        public boolean hasInjectableText() {
            return !combinedText.isBlank();
        }
    }
}

package io.speedle.steam.util;

import io.speedle.steam.model.TaskPhase;
import java.io.PrintStream;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.IntSupplier;
import java.util.regex.Pattern;
import org.jline.utils.WCWidth;

/**
 * Clean ANSI console reporter that writes orchestration telemetry to stderr so stdout
 * remains clean for final answers or `--json` machine output.
 *
 * <p>Every running progress handle owns one animated row in interactive terminals. Rows are
 * redrawn together under this object's monitor so frames never interleave.
 */
public final class ConsoleUi {
    private static final String RESET = "\u001B[0m";
    private static final String BOLD = "\u001B[1m";
    private static final String CYAN = "\u001B[36m";
    private static final String GREEN = "\u001B[32m";
    private static final String YELLOW = "\u001B[33m";
    private static final String RED = "\u001B[31m";
    private static final String DIM = "\u001B[2m";
    private static final String CLEAR = "\r\u001B[2K";
    private static final String CLEAR_BELOW = "\r\u001B[J";
    private static final String FRAMES = "⠋⠙⠹⠸⠼⠴⠦⠧⠇⠏";
    private static final Pattern ESCAPES = Pattern.compile(
            "\u001B\\][^\u0007\u001B]*(?:\u0007|\u001B\\\\|$)|\u001B\\[[0-?]*[ -/]*[@-~]");
    private static final Pattern SPACING = Pattern.compile("[\\p{Cc}\\p{Cf}\\p{Z}]+");
    private static final Pattern JSON_OR_FENCE = Pattern.compile(
            "\\{|\"|```|\\[\\s*(?:\\{|\\[|\"|-?\\d|true\\b|false\\b|null\\b)");
    private static final int MAX_COLUMNS = 110;
    private static final int DEFAULT_ROWS = 24;
    private static final long PAGE_MILLIS = 3_000L;
    private static final int PREVIEW_COLUMNS = 48;
    private static final ScheduledThreadPoolExecutor TIMER = new ScheduledThreadPoolExecutor(
            1, Thread.ofPlatform().name("steam-console-progress").daemon().factory());
    static {
        TIMER.setRemoveOnCancelPolicy(true);
    }

    public interface ProgressHandle extends AutoCloseable {
        void update(String detail);
        @Override
        void close();
    }

    private static final ProgressHandle SILENT = new ProgressHandle() {
        @Override
        public void update(String detail) {}
        @Override
        public void close() {}
    };

    private final PrintStream err;
    private final boolean color;
    private final boolean quiet;
    private final boolean verbose;
    private final boolean interactive;
    private final long intervalMs;
    private final IntSupplier columns;
    private final IntSupplier rows;
    private final long pageTicks;
    // This UI's monitor protects the handles, timer registration, and all stderr writes.
    private final LinkedHashSet<ActiveProgress> active = new LinkedHashSet<>();
    private ScheduledFuture<?> ticker;
    private int paintedRows;
    private long ticks;

    public ConsoleUi(PrintStream err, boolean color, boolean quiet, boolean verbose) {
        this(err, color, quiet, verbose, color, 100L, 10_000L);
    }

    public ConsoleUi(PrintStream err, boolean color, boolean quiet, boolean verbose,
                     boolean interactive, long spinnerIntervalMs, long heartbeatIntervalMs) {
        if (spinnerIntervalMs <= 0 || heartbeatIntervalMs <= 0) {
            throw new IllegalArgumentException("Progress intervals must be positive");
        }
        this.err = err;
        this.color = color && System.getenv("NO_COLOR") == null;
        this.quiet = quiet;
        this.verbose = verbose;
        this.interactive = interactive;
        this.intervalMs = interactive ? spinnerIntervalMs : heartbeatIntervalMs;
        if (interactive && err == System.err) {
            TerminalSize size = TerminalSize.SHARED;
            this.columns = () -> Math.min(MAX_COLUMNS, size.columns - 1);
            this.rows = () -> size.rows;
        } else {
            this.columns = () -> MAX_COLUMNS;
            this.rows = () -> Integer.MAX_VALUE;
        }
        this.pageTicks = Math.max(1L, PAGE_MILLIS / this.intervalMs);
    }

    /** Test hook with fixed terminal dimensions and a custom number of ticks per overflow page. */
    ConsoleUi(PrintStream err, boolean color, boolean quiet, boolean verbose, long spinnerIntervalMs,
              int columns, int rows, long pageTicks) {
        this.err = err;
        this.color = color;
        this.quiet = quiet;
        this.verbose = verbose;
        this.interactive = true;
        this.intervalMs = spinnerIntervalMs;
        this.columns = () -> columns;
        this.rows = () -> rows;
        this.pageTicks = Math.max(1L, pageTicks);
    }

    public static ConsoleUi defaults(boolean quiet, boolean verbose) {
        boolean interactive = System.console() != null;
        return new ConsoleUi(System.err, interactive, quiet, verbose, interactive, 100L, 10_000L);
    }

    /**
     * Canonical compound badge for a real agent+phase pair: {@code agentId:phase}.
     * Workflow-only labels ({@code task:…}, {@code git:merge}, {@code race}, …) stay separate.
     */
    public static String formatAgentPhase(String agentId, TaskPhase phase) {
        Objects.requireNonNull(phase, "phase");
        String id = agentId == null ? "" : agentId;
        return id + ":" + phase.name().toLowerCase(Locale.ROOT);
    }

    public boolean isVerbose() {
        return verbose;
    }

    public void step(String badge, String message) {
        if (quiet) return;
        log(style(BOLD + CYAN, "▸ [" + badge + "]") + " " + message);
    }

    public void success(String badge, String message) {
        if (quiet) return;
        log(style(BOLD + GREEN, "✔ [" + badge + "]") + " " + message);
    }

    public void warn(String badge, String message) {
        if (quiet) return;
        log(style(BOLD + YELLOW, "⚡ [" + badge + "]") + " " + message);
    }

    public void error(String badge, String message) {
        log(style(BOLD + RED, "✖ [" + badge + "]") + " " + message);
    }

    public void detail(String line) {
        if (quiet || !verbose) return;
        log(style(DIM, "    " + line));
    }

    private synchronized void log(String line) {
        boolean repaint = interactive && !active.isEmpty();
        StringBuilder out = new StringBuilder();
        if (repaint) out.append(eraseBlock());
        out.append(line).append(System.lineSeparator());
        if (repaint) out.append(renderBlock());
        err.print(out);
        err.flush();
    }

    /**
     * Starts an independent progress row. Interactive terminals animate it until closed;
     * other streams get periodic plain-text heartbeats. Quiet mode returns a shared no-op handle.
     */
    public synchronized ProgressHandle startProgress(String badge, String message) {
        if (quiet) return SILENT;
        ActiveProgress handle = new ActiveProgress(singleLine(badge), singleLine(message));
        active.add(handle);
        if (interactive) repaint();
        if (ticker == null) {
            ticker = TIMER.scheduleWithFixedDelay(this::tick, intervalMs, intervalMs, TimeUnit.MILLISECONDS);
        }
        return handle;
    }

    /** Adapter for the agent-prefixed lines delivered by CliRunner on either stream. */
    public Consumer<String> liveLineListener(String agentId, ProgressHandle progress) {
        if (quiet) return null;
        String prefix = "[" + agentId + "] ";
        return line -> {
            if (isVerbose()) detail(line);
            progress.update(line.startsWith(prefix) ? line.substring(prefix.length()) : line);
        };
    }

    private synchronized void tick() {
        if (active.isEmpty()) return;
        if (interactive) {
            for (ActiveProgress p : active) p.frame = (p.frame + 1) % FRAMES.length();
            ticks++;
            repaint();
        } else {
            long now = System.nanoTime();
            StringBuilder out = new StringBuilder();
            for (ActiveProgress p : active) {
                out.append(fit("… 仍在执行中 " + describe(p, now), columns.getAsInt())).append(System.lineSeparator());
            }
            err.print(out);
            err.flush();
        }
    }

    private void repaint() {
        err.print(eraseBlock() + renderBlock());
        err.flush();
    }

    /** Returns the sequence that blanks the painted rows and leaves the cursor at the block's top. */
    private String eraseBlock() {
        int rows = paintedRows;
        paintedRows = 0;
        if (rows == 0) return "";
        if (rows == 1) return CLEAR;
        return "\u001B[" + (rows - 1) + "A" + CLEAR_BELOW;
    }

    /** Draws one row per active handle without a trailing newline so the cursor rests on the last row. */
    private String renderBlock() {
        if (active.isEmpty()) return "";
        long now = System.nanoTime();
        int cols = columns.getAsInt();
        int total = active.size();
        // Keep the block shorter than the screen so cursor-up erasing never reaches scrollback.
        int limit = Math.max(1, rows.getAsInt() - 1);
        int start = 0;
        int end = total;
        boolean summary = false;
        if (total > limit) {
            summary = limit > 1;
            int perPage = summary ? limit - 1 : 1;
            int pages = (total + perPage - 1) / perPage;
            start = (int) ((pageTicks == 0 ? 0 : ticks / pageTicks) % pages) * perPage;
            end = Math.min(total, start + perPage);
        }
        StringBuilder out = new StringBuilder();
        int row = 0;
        int index = 0;
        for (ActiveProgress p : active) {
            if (index >= end) break;
            if (index++ < start) continue;
            if (row > 0) out.append('\n');
            out.append(formatRow(FRAMES.charAt(p.frame), p.badge, p.message, p.elapsed(now), p.preview, cols));
            row++;
        }
        if (summary) {
            out.append('\n').append(fit("… 显示 " + (start + 1) + "-" + end + " / 共 " + total + " 项执行中", cols));
            row++;
        }
        paintedRows = row;
        return out.toString();
    }

    private static String describe(ActiveProgress p, long now) {
        return "[" + p.badge + "] " + p.message + " (" + p.elapsed(now) + ")"
                + (p.preview.isEmpty() ? "" : " · " + p.preview);
    }

    /**
     * Formats one progress row, truncated to the given display width. Shared so other front-ends
     * can render rows identical to the animator's.
     */
    public static String formatRow(char frame, String badge, String message, String elapsed,
                                   String preview, int maxColumns) {
        String line = frame + " [" + badge + "] " + message + " (" + elapsed + ")"
                + (preview.isEmpty() ? "" : " · " + preview);
        return fit(line, maxColumns);
    }

    private final class ActiveProgress implements ProgressHandle {
        final String badge;
        final String message;
        final long started = System.nanoTime();
        String preview = "";
        int frame;

        ActiveProgress(String badge, String message) {
            this.badge = badge;
            this.message = message;
        }

        String elapsed(long now) {
            return formatDuration(TimeUnit.NANOSECONDS.toMillis(now - started));
        }

        @Override
        public void update(String detail) {
            String clean = singleLine(detail);
            if (JSON_OR_FENCE.matcher(clean).lookingAt() || clean.codePoints().noneMatch(Character::isLetterOrDigit)) {
                return;
            }
            String next = fit(clean, PREVIEW_COLUMNS);
            synchronized (ConsoleUi.this) {
                if (!active.contains(this)) return;
                preview = next;
                if (interactive) repaint();
            }
        }

        @Override
        public void close() {
            synchronized (ConsoleUi.this) {
                if (!active.remove(this)) return;
                if (active.isEmpty() && ticker != null) {
                    ticker.cancel(false);
                    ticker = null;
                }
                if (interactive) repaint();
            }
        }
    }

    public static String formatDuration(long millis) {
        long seconds = TimeUnit.MILLISECONDS.toSeconds(millis);
        return seconds < 60 ? seconds + "s" : String.format(Locale.ROOT, "%dm%02ds", seconds / 60, seconds % 60);
    }

    private static String singleLine(String text) {
        if (text == null) return "";
        String plain = ESCAPES.matcher(text).replaceAll("");
        return SPACING.matcher(plain).replaceAll(" ").strip();
    }

    /**
     * Terminal dimensions cached for the process. The size comes from COLUMNS/LINES hints, then
     * at most one bounded {@code stty size} query. It never owns the terminal or installs signal
     * handlers, so painting never queries anything.
     */
    private static final class TerminalSize {
        private static final TerminalSize SHARED = detect();
        volatile int columns = MAX_COLUMNS + 1;
        volatile int rows = DEFAULT_ROWS;

        private static TerminalSize detect() {
            TerminalSize size = new TerminalSize();
            int cols = parseSize(System.getenv("COLUMNS"));
            int lines = parseSize(System.getenv("LINES"));
            if (cols <= 0 || lines <= 0) {
                int[] queried = querySttySize();
                if (queried != null) {
                    if (cols <= 0) cols = queried[1];
                    if (lines <= 0) lines = queried[0];
                }
            }
            if (cols > 0) size.columns = cols;
            if (lines > 0) size.rows = lines;
            return size;
        }
    }

    /** Parses a positive terminal dimension (greater than 1), returning 0 when invalid. */
    static int parseSize(String value) {
        if (value == null) return 0;
        try {
            int parsed = Integer.parseInt(value.strip());
            return parsed > 1 ? parsed : 0;
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    /** Parses {@code stty size} output ("rows cols") into {rows, cols}, or null when invalid. */
    static int[] parseSttySize(String output) {
        if (output == null) return null;
        String[] parts = output.strip().split("\\s+");
        if (parts.length != 2) return null;
        int r = parseSize(parts[0]);
        int c = parseSize(parts[1]);
        return r > 0 && c > 0 ? new int[] {r, c} : null;
    }

    private static int[] querySttySize() {
        Process process = null;
        try {
            process = new ProcessBuilder("stty", "size")
                    .redirectInput(ProcessBuilder.Redirect.INHERIT)
                    .redirectError(ProcessBuilder.Redirect.DISCARD)
                    .start();
            if (!process.waitFor(500, TimeUnit.MILLISECONDS)) return null;
            if (process.exitValue() != 0) return null;
            return parseSttySize(new String(process.getInputStream().readAllBytes(),
                    java.nio.charset.StandardCharsets.US_ASCII));
        } catch (java.io.IOException | RuntimeException e) {
            return null;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        } finally {
            if (process != null) process.destroyForcibly();
        }
    }

    private static String fit(String text, int maxColumns) {
        int width = 0;
        int ellipsisAt = 0;
        for (int i = 0; i < text.length();) {
            int cp = text.codePointAt(i);
            width += Math.max(0, WCWidth.wcwidth(cp));
            if (width > maxColumns) return text.substring(0, ellipsisAt) + "…";
            i += Character.charCount(cp);
            if (width < maxColumns) ellipsisAt = i;
        }
        return text;
    }

    private String style(String ansi, String text) {
        return color ? ansi + text + RESET : text;
    }
}

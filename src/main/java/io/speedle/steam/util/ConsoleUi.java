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
import java.util.function.LongSupplier;
import java.util.function.Supplier;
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
    private final IntSupplier termColumns;
    private final IntSupplier termRows;
    private final Runnable refreshSize;
    private final long pageTicks;
    private final long heartbeatNanos;
    /**
     * Optional line sink owned by a live line editor (the REPL's JLine reader). While attached,
     * telemetry is delivered as whole lines and progress as periodic heartbeats, because the
     * animated block cannot share cursor ownership with the editor. Invoked outside this UI's
     * monitor so it may take the editor's own lock without risking a lock-order cycle.
     */
    private volatile Consumer<String> lineSink;
    private long lastHeartbeat;
    // This UI's monitor protects the handles, timer registration, and all stderr writes.
    private final LinkedHashSet<ActiveProgress> active = new LinkedHashSet<>();
    private ScheduledFuture<?> ticker;
    // Display width of each logical row of the last painted block.
    private int[] paintedWidths = new int[0];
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
            this.termColumns = () -> size.columns;
            this.termRows = () -> size.rows;
            this.refreshSize = size::refresh;
        } else {
            this.termColumns = () -> MAX_COLUMNS + 1;
            this.termRows = () -> Integer.MAX_VALUE;
            this.refreshSize = () -> {};
        }
        this.pageTicks = Math.max(1L, PAGE_MILLIS / this.intervalMs);
        this.heartbeatNanos = TimeUnit.MILLISECONDS.toNanos(heartbeatIntervalMs);
    }

    /** Test hook with fixed terminal dimensions and a custom number of ticks per overflow page. */
    ConsoleUi(PrintStream err, boolean color, boolean quiet, boolean verbose, long spinnerIntervalMs,
              int columns, int rows, long pageTicks) {
        this(err, color, quiet, verbose, spinnerIntervalMs, () -> columns + 1, () -> rows, pageTicks);
    }

    /** Test hook whose terminal size is read live, so tests can simulate resizes. */
    ConsoleUi(PrintStream err, boolean color, boolean quiet, boolean verbose, long spinnerIntervalMs,
              IntSupplier termColumns, IntSupplier termRows, long pageTicks) {
        this.err = err;
        this.color = color;
        this.quiet = quiet;
        this.verbose = verbose;
        this.interactive = true;
        this.intervalMs = spinnerIntervalMs;
        this.termColumns = termColumns;
        this.termRows = termRows;
        this.refreshSize = () -> {};
        this.pageTicks = Math.max(1L, pageTicks);
        this.heartbeatNanos = TimeUnit.SECONDS.toNanos(10);
    }

    private int paintColumns() {
        return Math.min(MAX_COLUMNS, Math.max(1, termColumns.getAsInt() - 1));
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

    private void log(String line) {
        Consumer<String> sink = lineSink;
        if (sink != null) {
            sink.accept(line);
            return;
        }
        synchronized (this) {
            boolean repaint = animating() && !active.isEmpty();
            StringBuilder out = new StringBuilder();
            if (repaint) out.append(eraseBlock());
            out.append(line).append(System.lineSeparator());
            if (repaint) out.append(renderBlock());
            err.print(out);
            err.flush();
        }
    }

    /** True when progress rows are animated in place on {@link #err}. Caller holds the monitor. */
    private boolean animating() {
        return interactive && lineSink == null;
    }

    /**
     * Routes telemetry lines to {@code sink} (for example JLine's {@code LineReader::printAbove})
     * instead of {@link #err}, and switches progress to line-based heartbeats at the heartbeat
     * interval. Any painted progress block is erased first. Intended only while a line editor owns
     * the terminal; pair with {@link #detachLineSink()}.
     */
    public synchronized void attachLineSink(Consumer<String> sink) {
        Objects.requireNonNull(sink, "sink");
        if (paintedWidths.length > 0) {
            err.print(eraseBlock());
            err.flush();
        }
        lastHeartbeat = System.nanoTime();
        lineSink = sink;
    }

    /** Restores direct {@link #err} output, repainting any still-active progress rows. */
    public synchronized void detachLineSink() {
        if (lineSink == null) return;
        lineSink = null;
        if (interactive && !active.isEmpty()) repaint();
    }

    /**
     * Starts an independent progress row. Interactive terminals animate it until closed;
     * other streams get periodic plain-text heartbeats. Quiet mode returns a shared no-op handle.
     */
    public synchronized ProgressHandle startProgress(String badge, String message) {
        if (quiet) return SILENT;
        ActiveProgress handle = new ActiveProgress(singleLine(badge), singleLine(message));
        if (active.isEmpty()) lastHeartbeat = System.nanoTime();
        active.add(handle);
        if (animating()) repaint();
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

    private void tick() {
        Consumer<String> sink;
        StringBuilder out = new StringBuilder();
        synchronized (this) {
            if (active.isEmpty()) return;
            sink = lineSink;
            if (sink == null && interactive) {
                refreshSize.run();
                for (ActiveProgress p : active) p.frame = (p.frame + 1) % FRAMES.length();
                ticks++;
                repaint();
                return;
            }
            long now = System.nanoTime();
            if (sink != null) {
                // The ticker may run at the spinner rate; keep heartbeats at the heartbeat interval.
                if (now - lastHeartbeat < heartbeatNanos) return;
                lastHeartbeat = now;
            }
            String separator = sink == null ? System.lineSeparator() : "\n";
            for (ActiveProgress p : active) {
                if (sink != null && !out.isEmpty()) out.append(separator);
                out.append(fit("… 仍在执行中 " + describe(p, now), paintColumns()));
                if (sink == null) out.append(separator);
            }
            if (sink == null) {
                err.print(out);
                err.flush();
                return;
            }
        }
        sink.accept(out.toString());
    }

    private void repaint() {
        err.print(eraseBlock() + renderBlock());
        err.flush();
    }

    /** Returns the sequence that blanks the painted rows and leaves the cursor at the block's top. */
    private String eraseBlock() {
        int[] widths = paintedWidths;
        paintedWidths = new int[0];
        if (widths.length == 0) return "";
        // Rows painted before a narrowing resize reflow onto several physical lines.
        int cols = Math.max(1, termColumns.getAsInt());
        long physical = 0;
        for (int w : widths) physical += Math.max(1, (w + cols - 1) / cols);
        // After a height shrink the block may exceed the screen; never move above the top row.
        int up = (int) Math.min(physical - 1, Math.max(0, termRows.getAsInt() - 1L));
        if (up == 0) return physical > 1 ? CLEAR_BELOW : CLEAR;
        return "\u001B[" + up + "A" + CLEAR_BELOW;
    }

    /** Draws one row per active handle without a trailing newline so the cursor rests on the last row. */
    private String renderBlock() {
        if (active.isEmpty()) return "";
        long now = System.nanoTime();
        int cols = paintColumns();
        int total = active.size();
        // Keep the block shorter than the screen so cursor-up erasing never reaches scrollback.
        int limit = Math.max(1, termRows.getAsInt() - 1);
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
        java.util.ArrayList<Integer> widths = new java.util.ArrayList<>();
        int index = 0;
        for (ActiveProgress p : active) {
            if (index >= end) break;
            if (index++ < start) continue;
            if (!widths.isEmpty()) out.append('\n');
            String row = formatRow(FRAMES.charAt(p.frame), p.badge, p.message, p.elapsed(now), p.preview, cols);
            out.append(row);
            widths.add(displayWidth(row));
        }
        if (summary) {
            String row = fit("… 显示 " + (start + 1) + "-" + end + " / 共 " + total + " 项执行中", cols);
            out.append('\n').append(row);
            widths.add(displayWidth(row));
        }
        paintedWidths = widths.stream().mapToInt(Integer::intValue).toArray();
        return out.toString();
    }

    private static int displayWidth(String text) {
        int width = 0;
        for (int i = 0; i < text.length();) {
            int cp = text.codePointAt(i);
            width += Math.max(0, WCWidth.wcwidth(cp));
            i += Character.charCount(cp);
        }
        return width;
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
                if (animating()) repaint();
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
                if (animating()) repaint();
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
     * Terminal dimensions shared by the process. The initial size comes from COLUMNS/LINES hints,
     * then at most one bounded {@code stty size} query. {@link #refresh()} re-queries at most once
     * per {@link #REFRESH_NANOS} so resizes are noticed without spawning a process per frame. It
     * never owns the terminal or installs signal handlers.
     */
    static final class TerminalSize {
        static final long REFRESH_NANOS = TimeUnit.SECONDS.toNanos(1);
        private static final TerminalSize SHARED = detect();
        private final Supplier<int[]> source;
        private final LongSupplier nanos;
        private long lastQuery;
        volatile int columns = MAX_COLUMNS + 1;
        volatile int rows = DEFAULT_ROWS;

        TerminalSize(int columns, int rows, Supplier<int[]> source, LongSupplier nanos) {
            this.source = source;
            this.nanos = nanos;
            if (columns > 0) this.columns = columns;
            if (rows > 0) this.rows = rows;
            this.lastQuery = nanos.getAsLong();
        }

        /** Re-reads {rows, cols} from the source unless queried within the refresh interval. */
        synchronized void refresh() {
            long now = nanos.getAsLong();
            if (now - lastQuery < REFRESH_NANOS) return;
            lastQuery = now;
            int[] size = source.get();
            if (size != null && size.length == 2 && size[0] > 1 && size[1] > 1) {
                rows = size[0];
                columns = size[1];
            }
        }

        private static TerminalSize detect() {
            int cols = parseSize(System.getenv("COLUMNS"));
            int lines = parseSize(System.getenv("LINES"));
            if (cols <= 0 || lines <= 0) {
                int[] queried = querySttySize();
                if (queried != null) {
                    if (cols <= 0) cols = queried[1];
                    if (lines <= 0) lines = queried[0];
                }
            }
            return new TerminalSize(cols, lines, ConsoleUi::querySttySize, System::nanoTime);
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
            process = ChildEnvironment.scrub(new ProcessBuilder("stty", "size"))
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

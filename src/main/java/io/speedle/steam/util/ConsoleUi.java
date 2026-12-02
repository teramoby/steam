package io.speedle.steam.util;

import java.io.PrintStream;

/**
 * Clean ANSI console reporter that writes orchestration telemetry to stderr so stdout
 * remains clean for final answers or `--json` machine output.
 */
public final class ConsoleUi {
    private static final String RESET = "\u001B[0m";
    private static final String BOLD = "\u001B[1m";
    private static final String CYAN = "\u001B[36m";
    private static final String GREEN = "\u001B[32m";
    private static final String YELLOW = "\u001B[33m";
    private static final String RED = "\u001B[31m";
    private static final String DIM = "\u001B[2m";

    private final PrintStream err;
    private final boolean color;
    private final boolean quiet;
    private final boolean verbose;

    public ConsoleUi(PrintStream err, boolean color, boolean quiet, boolean verbose) {
        this.err = err;
        this.color = color && System.getenv("NO_COLOR") == null;
        this.quiet = quiet;
        this.verbose = verbose;
    }

    public static ConsoleUi defaults(boolean quiet, boolean verbose) {
        boolean tty = System.console() != null;
        return new ConsoleUi(System.err, tty, quiet, verbose);
    }

    public boolean isVerbose() {
        return verbose;
    }

    public void step(String badge, String message) {
        if (quiet) return;
        err.println(style(BOLD + CYAN, "▸ [" + badge + "]") + " " + message);
    }

    public void success(String badge, String message) {
        if (quiet) return;
        err.println(style(BOLD + GREEN, "✔ [" + badge + "]") + " " + message);
    }

    public void warn(String badge, String message) {
        if (quiet) return;
        err.println(style(BOLD + YELLOW, "⚡ [" + badge + "]") + " " + message);
    }

    public void error(String badge, String message) {
        err.println(style(BOLD + RED, "✖ [" + badge + "]") + " " + message);
    }

    public void detail(String line) {
        if (quiet || !verbose) return;
        err.println(style(DIM, "    " + line));
    }

    private String style(String ansi, String text) {
        return color ? ansi + text + RESET : text;
    }
}

package io.speedle.steam.util;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;
import org.jline.utils.AttributedString;
import org.junit.jupiter.api.Test;

class ConsoleUiTest {
    private static final String CLEAR = "\r\u001B[2K";
    private static final String NL = System.lineSeparator();
    private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    private final PrintStream err = new PrintStream(bytes, false, StandardCharsets.UTF_8);

    @Test
    void parsesSttySizeOutputAsRowsThenColumns() {
        assertThat(ConsoleUi.parseSttySize("40 132\n")).containsExactly(40, 132);
        assertThat(ConsoleUi.parseSttySize("0 0")).isNull();
        assertThat(ConsoleUi.parseSttySize("garbage")).isNull();
        assertThat(ConsoleUi.parseSttySize("1 2 3")).isNull();
        assertThat(ConsoleUi.parseSttySize(null)).isNull();
    }

    @Test
    void parsesSizeHintsAndRejectsInvalidValues() {
        assertThat(ConsoleUi.parseSize("120")).isEqualTo(120);
        assertThat(ConsoleUi.parseSize(" 80 ")).isEqualTo(80);
        assertThat(ConsoleUi.parseSize("1")).isZero();
        assertThat(ConsoleUi.parseSize("abc")).isZero();
        assertThat(ConsoleUi.parseSize(null)).isZero();
    }

    @Test
    void nonInteractiveHeartbeatUsesFixedWidthWithoutTerminalQueries() throws Exception {
        ConsoleUi ui = new ConsoleUi(err, false, false, false, false, 60_000, 20);
        try (var p = ui.startProgress("codex:code", "work")) {
            TimeUnit.MILLISECONDS.sleep(120);
        }
        assertThat(bytes.toString(StandardCharsets.UTF_8)).contains("仍在执行中 [codex:code] work");
    }

    @Test
    void everyActiveHandleHasItsOwnVisibleRowEvenForTheSameAgent() {
        ConsoleUi ui = new ConsoleUi(err, false, false, false, true, 60_000, 60_000);
        try (var a = ui.startProgress("codex:code", "one");
             var b = ui.startProgress("codex:code", "two");
             var c = ui.startProgress("kiro:code", "three")) {
            String[] rows = lastBlock();
            assertThat(rows).hasSize(3);
            assertThat(rows[0]).startsWith("⠋ [codex:code] one (0s)");
            assertThat(rows[1]).startsWith("⠋ [codex:code] two (0s)");
            assertThat(rows[2]).startsWith("⠋ [kiro:code] three (0s)");
        }
    }

    @Test
    void closeOrderOnlyRemovesTheClosedRow() {
        ConsoleUi ui = new ConsoleUi(err, false, false, false, true, 60_000, 60_000);
        var a = ui.startProgress("a:code", "A");
        var b = ui.startProgress("b:code", "B");
        var c = ui.startProgress("c:code", "C");
        b.close();
        assertThat(lastBlock()).hasSize(2);
        assertThat(String.join("|", lastBlock())).contains("[a:code]", "[c:code]").doesNotContain("[b:code]");
        a.close();
        assertThat(lastBlock()).hasSize(1);
        assertThat(lastBlock()[0]).contains("[c:code]");
        b.close();
        c.close();
        assertThat(output()).endsWith(CLEAR);
        String after = output();
        a.close();
        c.update("stale");
        assertThat(output()).isEqualTo(after);
    }

    @Test
    void framesAdvanceIndependentlyPerHandle() throws Exception {
        ConsoleUi ui = new ConsoleUi(err, false, false, false, true, 25, 60_000);
        try (var first = ui.startProgress("first", "x")) {
            awaitOutput(s -> s.contains("⠙ [first]"));
            try (var second = ui.startProgress("second", "y")) {
                String[] rows = lastBlock();
                assertThat(rows[0].charAt(0)).isNotEqualTo('⠋');
                assertThat(rows[1]).startsWith("⠋ [second]");
            }
        }
    }

    @Test
    void rowsAreBoundedToTheTerminalWidth() {
        ConsoleUi ui = new ConsoleUi(err, false, false, false, true, 60_000, 60_000);
        var handles = new ConsoleUi.ProgressHandle[12];
        try {
            for (int i = 0; i < handles.length; i++) {
                handles[i] = ui.startProgress("界".repeat(100) + i, "working");
            }
            String[] rows = lastBlock();
            assertThat(rows).hasSize(12);
            for (String row : rows) {
                assertThat(new AttributedString(row).columnLength()).isLessThanOrEqualTo(110);
            }
        } finally {
            for (var h : handles) if (h != null) h.close();
        }
        assertThat(ConsoleUi.formatRow('⠋', "abc", "msg", "0s", "", 8)).hasSize(8).endsWith("…");
    }

    @Test
    void everyWorkerIsShownWhenTheyFitOnTheScreen() {
        ConsoleUi ui = new ConsoleUi(err, false, false, false, 60_000, 80, 40, 1);
        var handles = new ConsoleUi.ProgressHandle[12];
        try {
            for (int i = 0; i < handles.length; i++) handles[i] = ui.startProgress("w" + i, "job");
            String[] rows = lastBlock();
            assertThat(rows).hasSize(12);
            assertThat(rows[11]).contains("[w11]");
        } finally {
            for (var h : handles) if (h != null) h.close();
        }
    }

    @Test
    void shortScreensRotateThroughOverflowWorkers() throws Exception {
        // 6 rows leave a 5-row block: 4 workers plus a summary line.
        ConsoleUi ui = new ConsoleUi(err, false, false, false, 5, 80, 6, 1);
        var handles = new ConsoleUi.ProgressHandle[10];
        try {
            for (int i = 0; i < handles.length; i++) handles[i] = ui.startProgress("w" + i, "job");
            String[] first = lastBlock();
            assertThat(first).hasSize(5);
            assertThat(first[0]).contains("[w0]");
            assertThat(first[4]).contains("1-4").contains("10");
            awaitOutput(s -> s.contains("[w9]"));
        } finally {
            for (var h : handles) if (h != null) h.close();
        }
    }

    @Test
    void logsWhileActiveRepaintEveryRow() {
        ConsoleUi ui = new ConsoleUi(err, false, false, true, true, 60_000, 60_000);
        try (var a = ui.startProgress("a", "one"); var b = ui.startProgress("b", "two")) {
            int before = output().length();
            ui.step("x", "hello");
            String added = output().substring(before);
            assertThat(added).startsWith("\u001B[1A\r\u001B[J▸ [x] hello" + NL)
                    .contains("⠋ [a] one").contains("⠋ [b] two");
        }
    }

    @Test
    void nonInteractiveNeverEmitsAnsiOrCarriageReturnsAndHeartbeatsEveryHandle() throws Exception {
        ConsoleUi ui = new ConsoleUi(err, false, false, false, false, 60_000, 15);
        try (var a = ui.startProgress("a", "one"); var b = ui.startProgress("a", "two")) {
            awaitOutput(s -> s.contains("[a] one") && s.contains("[a] two"));
            ui.step("x", "step");
        }
        assertThat(output()).doesNotContain("\u001B", "\r").endsWith(NL);
    }

    @Test
    void quietIsSilentAndSharesNoopHandle() {
        ConsoleUi ui = new ConsoleUi(err, true, true, true, true, 1, 1);
        try (var a = ui.startProgress("a", "one"); var b = ui.startProgress("b", "two")) {
            assertThat(a).isSameAs(b);
            assertThat(ui.liveLineListener("a", a)).isNull();
            ui.step("a", "step");
        }
        assertThat(output()).isEmpty();
    }

    @Test
    void timerStopsWhenAllHandlesClose() throws Exception {
        ConsoleUi ui = new ConsoleUi(err, false, false, false, true, 5, 60_000);
        try (var a = ui.startProgress("a", "one")) {
            awaitOutput(s -> s.contains("⠙"));
        }
        String closed = output();
        Thread.sleep(60);
        assertThat(output()).isEqualTo(closed);
    }

    private String output() {
        return bytes.toString(StandardCharsets.UTF_8);
    }

    /** Rows of the most recent paint, assuming interactive frames are separated by erase sequences. */
    private String[] lastBlock() {
        String s = output();
        int cut = Math.max(s.lastIndexOf(CLEAR), s.lastIndexOf("\r\u001B[J"));
        String tail = s.substring(cut + (s.startsWith("\r\u001B[J", cut) ? 4 : CLEAR.length()));
        return tail.isEmpty() ? new String[0] : tail.split("\n");
    }

    private void awaitOutput(Predicate<String> expected) throws InterruptedException {
        long start = System.nanoTime();
        while (!expected.test(output()) && System.nanoTime() - start < TimeUnit.SECONDS.toNanos(5)) {
            Thread.sleep(10);
        }
        assertThat(output()).matches(expected);
    }
}

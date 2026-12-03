package io.speedle.steam.model;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class WorkerReportTest {
    @TempDir
    Path tempDir;

    @Test
    void parsesExplicitStatusPrefixesCaseInsensitive() {
        assertStatus("READY: ship it", 0, WorkerReport.Status.READY, "ship it", true);
        assertStatus("question: which API?", 0, WorkerReport.Status.QUESTION, "which API?", true);
        assertStatus("Blocked: same NPE again - need fixture", 0,
                WorkerReport.Status.BLOCKED, "same NPE again - need fixture", true);
        assertStatus("failed: cannot compile", 0, WorkerReport.Status.FAILED, "cannot compile", true);
    }

    @Test
    void nonZeroExitWithReadyHeaderIsDowngradedToFailed() {
        WorkerReport report = WorkerReport.parse("READY: claimed success\n", 1);
        assertThat(report.status()).isEqualTo(WorkerReport.Status.FAILED);
        assertThat(report.headline()).isEqualTo("claimed success");
        assertThat(report.explicitHeader()).isTrue();
    }

    @Test
    void nonZeroExitPreservesBlockedQuestionAndFailedHeaders() {
        assertStatus("BLOCKED: stuck\n", 2, WorkerReport.Status.BLOCKED, "stuck", true);
        assertStatus("QUESTION: which?\n", 3, WorkerReport.Status.QUESTION, "which?", true);
        assertStatus("FAILED: boom\n", 4, WorkerReport.Status.FAILED, "boom", true);
    }

    @Test
    void prefersLastStatusLineWhenFirstLineHasNoHeader() {
        WorkerReport report = WorkerReport.parse(
                "working...\nnotes\n\nREADY: done after notes\n", 0);
        assertThat(report.status()).isEqualTo(WorkerReport.Status.READY);
        assertThat(report.headline()).isEqualTo("done after notes");
        assertThat(report.explicitHeader()).isTrue();
    }

    @Test
    void ignoresInteriorStatusNoiseBetweenFirstAndLastLines() {
        WorkerReport report = WorkerReport.parse("""
                building...
                READY: fake mid-log success
                FAILED: fake mid-log failure
                more compiler noise
                """, 0);
        assertThat(report.status()).isEqualTo(WorkerReport.Status.READY);
        assertThat(report.explicitHeader()).isFalse();
        assertThat(report.headline()).isEqualTo("building...");
    }

    @Test
    void boundForPromptTruncatesHugeBodiesWithNotice() {
        String huge = "x".repeat(WorkerReport.MAX_PROMPT_BODY_CHARS + 500);
        String bounded = WorkerReport.boundForPrompt(huge);
        assertThat(bounded.length()).isLessThan(huge.length());
        assertThat(bounded).startsWith("x".repeat(32));
        assertThat(bounded).contains("...[truncated,");
        assertThat(bounded).contains((WorkerReport.MAX_PROMPT_BODY_CHARS + 500) + " chars total");

        WorkerReport report = WorkerReport.parse("BLOCKED: stuck\n" + huge, 0);
        assertThat(report.boundedBody()).contains("...[truncated,");
        assertThat(report.boundedBody().length()).isLessThanOrEqualTo(
                WorkerReport.MAX_PROMPT_BODY_CHARS + 80);
    }

    @Test
    void reportFileTakesPrecedenceOverStdout() throws Exception {
        Path report = tempDir.resolve("task.last.md");
        Files.writeString(report, "QUESTION: use postgres or sqlite?\n", StandardCharsets.UTF_8);

        WorkerReport parsed = WorkerReport.parse(report, "READY: ignore stdout\n", 0);
        assertThat(parsed.status()).isEqualTo(WorkerReport.Status.QUESTION);
        assertThat(parsed.headline()).isEqualTo("use postgres or sqlite?");
        assertThat(parsed.explicitHeader()).isTrue();
    }

    @Test
    void oversizedReportTrustsLastNonBlankStatusHeader() throws Exception {
        Path report = tempDir.resolve("large.last.md");
        Files.writeString(report, "build output\n".repeat(6_000) + "BLOCKED: need schema\n \n");

        WorkerReport parsed = WorkerReport.parse(report, "READY: ignore stdout\n", 0);
        assertThat(parsed.status()).isEqualTo(WorkerReport.Status.BLOCKED);
        assertThat(parsed.headline()).isEqualTo("need schema");
        assertThat(parsed.explicitHeader()).isTrue();
        assertThat(parsed.body().length()).isLessThan(WorkerReport.MAX_REPORT_BYTES + 64);
    }

    @Test
    void oversizedReportWithoutExplicitEdgeHeaderFailsClosed() throws Exception {
        Path report = tempDir.resolve("large.last.md");
        Files.writeString(report, "build output\n".repeat(3_000) + "READY: interior log line\n"
                + "build output\n".repeat(3_000));

        WorkerReport parsed = WorkerReport.parse(report, "READY: ignore stdout\n", 0);
        assertThat(parsed.status()).isEqualTo(WorkerReport.Status.FAILED);
        assertThat(parsed.headline()).contains("exceeded 64 KiB", "no explicit status header");
        assertThat(parsed.explicitHeader()).isFalse();
    }

    @Test
    void oversizedReportStillPrefersFirstStatusHeader() throws Exception {
        Path report = tempDir.resolve("large.last.md");
        Files.writeString(report, "\nQUESTION: which schema?\n" + "x".repeat(70_000) + "\nREADY: done\n");

        WorkerReport parsed = WorkerReport.parse(report, "", 0);
        assertThat(parsed.status()).isEqualTo(WorkerReport.Status.QUESTION);
        assertThat(parsed.headline()).isEqualTo("which schema?");
    }

    @Test
    void oversizedReportDoesNotTrustStatusLikeSuffixOfCutLine() throws Exception {
        Path report = tempDir.resolve("large.last.md");
        // The retained tail starts at READY, but there is no line break before it.
        Files.writeString(report, "x".repeat(70_000)
                + "READY:" + " ".repeat(WorkerReport.MAX_REPORT_BYTES / 2 - 3));

        WorkerReport parsed = WorkerReport.parse(report, "", 0);
        assertThat(parsed.status()).isEqualTo(WorkerReport.Status.FAILED);
        assertThat(parsed.explicitHeader()).isFalse();
    }

    @Test
    void missingOrEmptyReportFileFallsBackToStdout() throws Exception {
        Path missing = tempDir.resolve("missing.last.md");
        WorkerReport fromMissing = WorkerReport.parse(missing, "READY: from stdout\n", 0);
        assertThat(fromMissing.status()).isEqualTo(WorkerReport.Status.READY);
        assertThat(fromMissing.headline()).isEqualTo("from stdout");

        Path empty = tempDir.resolve("empty.last.md");
        Files.writeString(empty, "   \n", StandardCharsets.UTF_8);
        WorkerReport fromEmpty = WorkerReport.parse(empty, "BLOCKED: still stuck\n", 0);
        assertThat(fromEmpty.status()).isEqualTo(WorkerReport.Status.BLOCKED);
        assertThat(fromEmpty.headline()).isEqualTo("still stuck");
    }

    @Test
    void legacyExitZeroWithoutHeaderIsReady() {
        WorkerReport report = WorkerReport.parse("implemented cleanly\nall good\n", 0);
        assertThat(report.status()).isEqualTo(WorkerReport.Status.READY);
        assertThat(report.headline()).isEqualTo("implemented cleanly");
        assertThat(report.explicitHeader()).isFalse();
        assertThat(report.body()).contains("all good");
    }

    @Test
    void legacyNonZeroWithoutHeaderIsFailed() {
        WorkerReport report = WorkerReport.parse("boom\nstack\n", 7);
        assertThat(report.status()).isEqualTo(WorkerReport.Status.FAILED);
        assertThat(report.headline()).isEqualTo("boom");
        assertThat(report.explicitHeader()).isFalse();
    }

    @Test
    void sanitizesControlSequencesInHeadlineAndBody() {
        WorkerReport report = WorkerReport.parse("READY: ok\u001b[31mred\u001b[0m\n", 0);
        assertThat(report.headline()).doesNotContain("\u001b");
        assertThat(report.body()).doesNotContain("\u001b");
        assertThat(report.headline()).contains("ok");
    }

    @Test
    void stdoutFallbackIgnoresUnmarkedTrailingStatusLikeLegacyOutput() {
        WorkerReport failedTail = WorkerReport.parseStdoutFallback(
                "ran all suites\nFAILED: 2 tests (fixed in a1b2c3d)\n", 0);
        assertThat(failedTail.status()).isEqualTo(WorkerReport.Status.READY);
        assertThat(failedTail.headline()).isEqualTo("ran all suites");
        assertThat(failedTail.explicitHeader()).isFalse();

        WorkerReport questionTail = WorkerReport.parseStdoutFallback(
                "ran all suites\nQuestion: did it pass?\n", 0);
        assertThat(questionTail.status()).isEqualTo(WorkerReport.Status.READY);
        assertThat(questionTail.explicitHeader()).isFalse();
    }

    @Test
    void stdoutFallbackTrustsFirstLineHeaderOrExplicitProtocolMarker() {
        WorkerReport firstLine = WorkerReport.parseStdoutFallback(
                "QUESTION: which API?\nmore log\n", 0);
        assertThat(firstLine.status()).isEqualTo(WorkerReport.Status.QUESTION);
        assertThat(firstLine.headline()).isEqualTo("which API?");
        assertThat(firstLine.explicitHeader()).isTrue();

        WorkerReport markedTail = WorkerReport.parseStdoutFallback(
                "working...\nSTEAM_STATUS: BLOCKED: need a fixture\n", 0);
        assertThat(markedTail.status()).isEqualTo(WorkerReport.Status.BLOCKED);
        assertThat(markedTail.headline()).isEqualTo("need a fixture");
        assertThat(markedTail.explicitHeader()).isTrue();
    }

    @Test
    void reportFileStillTrustsTrailingStatusHeaders() {
        WorkerReport question = WorkerReport.parseReportFile(
                "notes from implementation\nQUESTION: which API?\n", 0);
        assertThat(question.status()).isEqualTo(WorkerReport.Status.QUESTION);
        assertThat(question.headline()).isEqualTo("which API?");
        assertThat(question.explicitHeader()).isTrue();

        WorkerReport blocked = WorkerReport.parseReportFile("BLOCKED: stuck\n", 0);
        assertThat(blocked.status()).isEqualTo(WorkerReport.Status.BLOCKED);

        WorkerReport failed = WorkerReport.parseReportFile("FAILED: cannot compile\n", 0);
        assertThat(failed.status()).isEqualTo(WorkerReport.Status.FAILED);
    }

    @Test
    void legacyStdoutTailIsIgnoredWhenNoReportFileExists() {
        Path missing = tempDir.resolve("missing-tail.last.md");
        WorkerReport report = WorkerReport.parse(
                missing, "tests ran\nFAILED: 2 tests (fixed in a1b2c3d)\n", 0);
        assertThat(report.status()).isEqualTo(WorkerReport.Status.READY);
        assertThat(report.headline()).isEqualTo("tests ran");
        assertThat(report.explicitHeader()).isFalse();
    }

    @Test
    void reportPathUsesSanitizedSegmentsUnderWorkspaceStateDir() {
        Path path = WorkerReport.reportPath(tempDir, "run/../x", "task id!");
        assertThat(path.getFileName().toString()).isEqualTo("task-id-.last.md");
        assertThat(path.toString().replace('\\', '/'))
                .endsWith(".steam/runs/run-..-x/task-id-.last.md");
        assertThat(path.startsWith(tempDir.toAbsolutePath().normalize())
                || path.startsWith(tempDir)).isTrue();
    }

    @Test
    void reportPathIncludesAttemptNonceWhenProvided() {
        Path path = WorkerReport.reportPath(tempDir, "run1", "t1", "a1b2c3d4e5f60708");
        assertThat(path.getFileName().toString()).isEqualTo("t1.a1b2c3d4e5f60708.last.md");
        assertThat(path.toString().replace('\\', '/'))
                .endsWith(".steam/runs/run1/t1.a1b2c3d4e5f60708.last.md");
    }

    private static void assertStatus(
            String text, int exitCode, WorkerReport.Status status, String headline, boolean explicit
    ) {
        WorkerReport report = WorkerReport.parse(text, exitCode);
        assertThat(report.status()).isEqualTo(status);
        assertThat(report.headline()).isEqualTo(headline);
        assertThat(report.explicitHeader()).isEqualTo(explicit);
    }
}

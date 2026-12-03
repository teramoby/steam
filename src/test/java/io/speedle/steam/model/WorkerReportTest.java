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
        assertStatus("READY: ship it", 1, WorkerReport.Status.READY, "ship it", true);
        assertStatus("question: which API?", 0, WorkerReport.Status.QUESTION, "which API?", true);
        assertStatus("Blocked: same NPE again - need fixture", 0,
                WorkerReport.Status.BLOCKED, "same NPE again - need fixture", true);
        assertStatus("failed: cannot compile", 0, WorkerReport.Status.FAILED, "cannot compile", true);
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
    void reportFileTakesPrecedenceOverStdout() throws Exception {
        Path report = tempDir.resolve("task.last.md");
        Files.writeString(report, "QUESTION: use postgres or sqlite?\n", StandardCharsets.UTF_8);

        WorkerReport parsed = WorkerReport.parse(report, "READY: ignore stdout\n", 0);
        assertThat(parsed.status()).isEqualTo(WorkerReport.Status.QUESTION);
        assertThat(parsed.headline()).isEqualTo("use postgres or sqlite?");
        assertThat(parsed.explicitHeader()).isTrue();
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
    void reportPathUsesSanitizedSegments() {
        Path path = WorkerReport.reportPath(tempDir, "run/../x", "task id!");
        assertThat(path.getFileName().toString()).isEqualTo("task-id-.last.md");
        assertThat(path.toString().replace('\\', '/'))
                .endsWith(".steam/runs/run-..-x/task-id-.last.md");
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

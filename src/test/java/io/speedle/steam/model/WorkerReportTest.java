package io.speedle.steam.model;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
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
    void stdoutFallbackHonorsLastSteamStatusMarkerEvenWithTrailingLogs() {
        WorkerReport question = WorkerReport.parseStdoutFallback("""
                working...
                STEAM_STATUS: QUESTION: need DB schema
                cleanup: removing temp files
                Exception in thread "main" java.lang.RuntimeException: noisy stack
                \tat demo.Main.main(Main.java:1)
                """, 0);
        assertThat(question.status()).isEqualTo(WorkerReport.Status.QUESTION);
        assertThat(question.headline()).isEqualTo("need DB schema");
        assertThat(question.explicitHeader()).isTrue();

        WorkerReport blocked = WorkerReport.parseStdoutFallback("""
                ran suites
                STEAM_STATUS: BLOCKED: missing fixture
                more compiler noise
                DONE
                """, 0);
        assertThat(blocked.status()).isEqualTo(WorkerReport.Status.BLOCKED);
        assertThat(blocked.headline()).isEqualTo("missing fixture");
        assertThat(blocked.explicitHeader()).isTrue();

        // Last explicit marker wins; unmarked trailing FAILED: prose still ignored.
        WorkerReport lastWins = WorkerReport.parseStdoutFallback("""
                STEAM_STATUS: READY: almost
                STEAM_STATUS: QUESTION: pick a store
                FAILED: 2 tests (fixed in a1b2c3d)
                """, 0);
        assertThat(lastWins.status()).isEqualTo(WorkerReport.Status.QUESTION);
        assertThat(lastWins.headline()).isEqualTo("pick a store");
    }

    @Test
    void finalSteamStatusMarkerOverridesEarlierBareFirstLineHeader() {
        WorkerReport question = WorkerReport.parseStdoutFallback("""
                READY: drafted the change
                ran the suite
                STEAM_STATUS: QUESTION: which schema version?
                """, 0);
        assertThat(question.status()).isEqualTo(WorkerReport.Status.QUESTION);
        assertThat(question.headline()).isEqualTo("which schema version?");
        assertThat(question.explicitHeader()).isTrue();

        WorkerReport ready = WorkerReport.parseStdoutFallback("""
                FAILED: 2 tests on first attempt
                fixed them
                STEAM_STATUS: READY: all green
                """, 0);
        assertThat(ready.status()).isEqualTo(WorkerReport.Status.READY);
        assertThat(ready.headline()).isEqualTo("all green");

        WorkerReport nonZero = WorkerReport.parseStdoutFallback("STEAM_STATUS: READY: claimed\n", 3);
        assertThat(nonZero.status()).isEqualTo(WorkerReport.Status.FAILED);
    }

    @Test
    void stdoutFallbackTreatsMalformedSteamStatusMarkerAsExplicitFailure() {
        WorkerReport template = WorkerReport.parseStdoutFallback(
                "did the work\nSTEAM_STATUS: <STATUS>: summary\n", 0);
        assertThat(template.status()).isEqualTo(WorkerReport.Status.FAILED);
        assertThat(template.explicitHeader()).isTrue();
        assertThat(template.headline())
                .startsWith("Malformed STEAM_STATUS marker")
                .contains("STEAM_STATUS: <STATUS>: summary");

        WorkerReport missingColon = WorkerReport.parseStdoutFallback(
                "did the work\n  steam_status: ready all green  \n", 0);
        assertThat(missingColon.status()).isEqualTo(WorkerReport.Status.FAILED);
        assertThat(missingColon.explicitHeader()).isTrue();
        assertThat(missingColon.headline()).endsWith("steam_status: ready all green");

        WorkerReport huge = WorkerReport.parseStdoutFallback(
                "STEAM_STATUS: DONE " + "x".repeat(10_000) + "\n", 0);
        assertThat(huge.status()).isEqualTo(WorkerReport.Status.FAILED);
        assertThat(huge.headline().length()).isLessThan(300);
        assertThat(huge.headline()).endsWith("...");
    }

    @Test
    void stdoutFallbackMalformedMarkerFollowsLastMarkerOrdering() {
        WorkerReport superseded = WorkerReport.parseStdoutFallback("""
                STEAM_STATUS: <STATUS>: summary
                fixed my report
                STEAM_STATUS: Ready: all green
                """, 0);
        assertThat(superseded.status()).isEqualTo(WorkerReport.Status.READY);
        assertThat(superseded.headline()).isEqualTo("all green");

        WorkerReport malformedLast = WorkerReport.parseStdoutFallback("""
                READY: drafted
                STEAM_STATUS: READY: early
                STEAM_STATUS: READY done
                trailing log
                """, 0);
        assertThat(malformedLast.status()).isEqualTo(WorkerReport.Status.FAILED);
        assertThat(malformedLast.explicitHeader()).isTrue();
        assertThat(malformedLast.headline()).contains("STEAM_STATUS: READY done");
    }

    @Test
    void stdoutFallbackKeepsIncidentalSteamStatusMentionsLegacy() {
        WorkerReport mention = WorkerReport.parseStdoutFallback(
                "implemented\nremember to print STEAM_STATUS: <STATUS>: summary\n", 0);
        assertThat(mention.status()).isEqualTo(WorkerReport.Status.READY);
        assertThat(mention.headline()).isEqualTo("implemented");
        assertThat(mention.explicitHeader()).isFalse();

        WorkerReport longer = WorkerReport.parseStdoutFallback(
                "implemented\nSTEAM_STATUS_CODE: 42\nSTEAM_STATUSES: none\n", 0);
        assertThat(longer.status()).isEqualTo(WorkerReport.Status.READY);
        assertThat(longer.explicitHeader()).isFalse();

        WorkerReport reportFile = WorkerReport.parseReportFile(
                "notes\nSTEAM_STATUS: <STATUS>: summary\n", 0);
        assertThat(reportFile.status()).isEqualTo(WorkerReport.Status.READY);
        assertThat(reportFile.explicitHeader()).isFalse();
    }

    @Test
    void capsOversizedHeadlineFromSingleLineStatus() {
        String huge = "x".repeat(10_000);
        WorkerReport question = WorkerReport.parse("QUESTION: " + huge + "\n", 0);
        assertThat(question.status()).isEqualTo(WorkerReport.Status.QUESTION);
        assertThat(question.headline().length()).isLessThanOrEqualTo(WorkerReport.MAX_HEADLINE_CHARS);
        assertThat(question.headline()).endsWith("...");

        WorkerReport blocked = WorkerReport.parseStdoutFallback(
                "STEAM_STATUS: BLOCKED: " + huge + "\n", 0);
        assertThat(blocked.status()).isEqualTo(WorkerReport.Status.BLOCKED);
        assertThat(blocked.headline().length()).isLessThanOrEqualTo(WorkerReport.MAX_HEADLINE_CHARS);
        assertThat(blocked.headline()).endsWith("...");
    }

    @Test
    void rejectsSymlinkedReportFileWithoutReadingTarget() throws Exception {
        Path secret = tempDir.resolve("host-secret.env");
        Files.writeString(secret, "DEEPSEEK_API_KEY=should-never-leak\nREADY: forged\n",
                StandardCharsets.UTF_8);

        Path report = WorkerReport.reportPath(tempDir, "run1", "task-a");
        Files.createDirectories(report.getParent());
        try {
            Files.createSymbolicLink(report, secret);
        } catch (UnsupportedOperationException | SecurityException | IOException ex) {
            assumeTrue(false, "symlinks unsupported: " + ex);
        }

        WorkerReport parsed = WorkerReport.parse(report, "READY: from stdout fallback\n", 0);
        assertThat(parsed.status()).isEqualTo(WorkerReport.Status.FAILED);
        assertThat(parsed.headline()).containsIgnoringCase("symlink");
        assertThat(parsed.body()).doesNotContain("DEEPSEEK_API_KEY");
        assertThat(parsed.body()).doesNotContain("should-never-leak");
        assertThat(parsed.headline()).doesNotContain("DEEPSEEK_API_KEY");
    }

    @Test
    void rejectsSymlinkedRunsAncestorWithoutReadingOutside() throws Exception {
        Path outsideRuns = tempDir.resolve("outside-runs");
        Path planted = outsideRuns.resolve("run1").resolve("task-b.last.md");
        Files.createDirectories(planted.getParent());
        Files.writeString(planted, "READY: planted outside runs\nSECRET=exfil\n",
                StandardCharsets.UTF_8);

        Path workspace = tempDir.resolve("ws");
        Path steam = workspace.resolve(".steam");
        Files.createDirectories(steam);
        Path runsLink = steam.resolve("runs");
        try {
            Files.createSymbolicLink(runsLink, outsideRuns);
        } catch (UnsupportedOperationException | SecurityException | IOException ex) {
            assumeTrue(false, "symlinks unsupported: " + ex);
        }

        Path report = WorkerReport.reportPath(workspace, "run1", "task-b");
        WorkerReport parsed = WorkerReport.parse(report, "READY: from stdout fallback\n", 0);
        assertThat(parsed.status()).isEqualTo(WorkerReport.Status.FAILED);
        assertThat(parsed.headline()).containsIgnoringCase("symlink");
        assertThat(parsed.body()).doesNotContain("SECRET=exfil");
        assertThat(parsed.body()).doesNotContain("planted outside");
        assertThat(parsed.headline()).doesNotContain("planted outside");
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

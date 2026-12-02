package io.speedle.steam.util;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

class RagExtractorTest {
    @TempDir
    Path workspace;

    @Test
    void returnsEmptyForNullWorkspace() {
        assertThat(RagExtractor.extract(null)).isEmpty();
    }

    @Test
    void returnsEmptyForNonPositiveBudgets() throws IOException {
        write("docs/guide.md", "Guide");

        assertThat(RagExtractor.extract(workspace, 0)).isEmpty();
        assertThat(RagExtractor.extract(workspace, -1)).isEmpty();
    }

    @Test
    void returnsEmptyWhenDocsIsMissing() throws IOException {
        write("README.md", "Outside docs");

        assertThat(RagExtractor.extract(workspace)).isEmpty();
    }

    @Test
    void returnsEmptyWhenDocsIsAFile() throws IOException {
        write("docs", "Guide");

        assertThat(RagExtractor.extract(workspace)).isEmpty();
    }

    @Test
    void returnsEmptyForEmptyDocsDirectory() throws IOException {
        Files.createDirectory(workspace.resolve("docs"));

        assertThat(RagExtractor.extract(workspace)).isEmpty();
    }

    @Test
    void includesCaseInsensitiveMarkdownExtensionsAndIgnoresOtherFiles() throws IOException {
        write("docs/guide.MD", "Guide");
        write("docs/notes.txt", "Plain text");
        write("docs/backup.md.bak", "Backup");

        assertThat(RagExtractor.extract(workspace)).isEqualTo("### File: docs/guide.MD\n\nGuide");
    }

    @Test
    void skipsBlankAndUnreadableMarkdown() throws IOException {
        write("docs/empty.md", "");
        write("docs/whitespace.md", " \t\n\u2003".repeat(2_000));
        Files.write(workspace.resolve("docs/invalid.md"), new byte[]{(byte) 0xff});

        assertThat(RagExtractor.extract(workspace)).isEmpty();

        write("docs/z-guide.md", "Guide");
        assertThat(RagExtractor.extract(workspace)).isEqualTo("### File: docs/z-guide.md\n\nGuide");
    }

    @Test
    void formatsTrimmedSectionsInLexicographicalPathOrder() throws IOException {
        write("docs/router.md", "Router\n");
        write("docs/architecture/design.md", "  # Design\n\nBuild and test.\n\n");
        write("docs/architecture.md", "Architecture");
        write("docs/architecture/api/v1.md", "  Public API  ");
        write("docs/agents.md", "Agents");

        assertThat(RagExtractor.extract(workspace)).isEqualTo("""
                ### File: docs/agents.md

                Agents

                ### File: docs/architecture.md

                Architecture

                ### File: docs/architecture/api/v1.md

                Public API

                ### File: docs/architecture/design.md

                # Design

                Build and test.

                ### File: docs/router.md

                Router""");
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    void skipsSymlinkedFilesAndDirectories(@TempDir Path external) throws IOException {
        Path outside = Files.writeString(external.resolve("outside.md"), "External content");
        Files.createSymbolicLink(workspace.resolve("docs"), external);
        assertThat(RagExtractor.extract(workspace)).isEmpty();

        Files.delete(workspace.resolve("docs"));
        write("docs/guide.md", "Guide");
        Files.createSymbolicLink(workspace.resolve("docs/alias.md"), outside);
        Files.createSymbolicLink(workspace.resolve("docs/external"), external);

        assertThat(RagExtractor.extract(workspace)).isEqualTo("### File: docs/guide.md\n\nGuide");
    }

    @Test
    void preservesOutputThatExactlyFitsIncludingWhenFilesHaveTrailingWhitespace() throws IOException {
        write("docs/a.md", " ".repeat(5_000) + "First" + " ".repeat(5_000));
        write("docs/b.md", "Second");
        write("docs/c.md", "\n\t");
        String expected = "### File: docs/a.md\n\nFirst\n\n### File: docs/b.md\n\nSecond";

        assertThat(RagExtractor.extract(workspace, expected.length())).isEqualTo(expected);
    }

    @Test
    void accountsForLaterSectionsWhenAnEarlierSectionExactlyFits() throws IOException {
        write("docs/a.md", "a".repeat(100));
        write("docs/b.md", "Second");
        int limit = "### File: docs/a.md\n\n".length() + 100;

        assertThat(RagExtractor.extract(workspace, limit))
                .hasSize(limit)
                .startsWith("### File: docs/a.md\n\n")
                .endsWith("\n... (truncated)");
    }

    @Test
    void enforcesDefaultAndSmallBudgetsWhenTruncating() throws IOException {
        write("docs/a.md", "a".repeat(40_000));

        assertThat(RagExtractor.DEFAULT_MAX_CHARS).isEqualTo(32_000);
        assertThat(RagExtractor.extract(workspace))
                .isEqualTo(RagExtractor.extract(workspace, RagExtractor.DEFAULT_MAX_CHARS))
                .hasSize(32_000)
                .endsWith("\n... (truncated)");
        assertThat(RagExtractor.extract(workspace, 80))
                .hasSize(80)
                .startsWith("### File: docs/a.md\n\n")
                .endsWith("\n... (truncated)");

        for (int limit = 1; limit <= 40; limit++) {
            String result = RagExtractor.extract(workspace, limit);
            assertThat(result).isNotEmpty().hasSizeLessThanOrEqualTo(limit);
        }
    }

    @Test
    void detectsOverflowWhenContentContinuesAfterALongWhitespaceRun() throws IOException {
        write("docs/a.md", "First" + " ".repeat(5_000) + "last");

        assertThat(RagExtractor.extract(workspace, 80))
                .isEqualTo("### File: docs/a.md\n\nFirst\n... (truncated)");
    }

    @Test
    void truncatesWithoutSplittingAUnicodeSurrogatePair() throws IOException {
        String header = "### File: docs/a.md\n\n";
        write("docs/a.md", "A🎉" + "b".repeat(100));
        int limit = header.length() + "A".length() + 1 + "\n... (truncated)".length();

        assertThat(RagExtractor.extract(workspace, limit)).isEqualTo(header + "A\n... (truncated)");
    }

    private void write(String relativePath, String content) throws IOException {
        Path file = workspace.resolve(relativePath);
        Files.createDirectories(file.getParent());
        Files.writeString(file, content);
    }
}

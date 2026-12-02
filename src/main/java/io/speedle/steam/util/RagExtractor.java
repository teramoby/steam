package io.speedle.steam.util;

import java.io.IOException;
import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

/** Extracts workspace documentation as a Markdown knowledge base. */
public final class RagExtractor {
    public static final int DEFAULT_MAX_CHARS = 32_000;

    private static final String TRUNCATION_MARKER = "... (truncated)";

    private RagExtractor() {}

    public static String extract(Path workspace) {
        return extract(workspace, DEFAULT_MAX_CHARS);
    }

    public static String extract(Path workspace, int maxTotalChars) {
        if (workspace == null || maxTotalChars <= 0) {
            return "";
        }
        Path docs = workspace.resolve("docs");
        if (!Files.isDirectory(docs, LinkOption.NOFOLLOW_LINKS)) {
            return "";
        }

        StringBuilder result = new StringBuilder();
        for (var entry : findMarkdownFiles(workspace, docs).entrySet()) {
            int remaining = maxTotalChars - result.length();
            String content;
            try {
                // The header takes part of the remaining budget, so this prefix
                // is long enough to detect overflow even when more text follows.
                content = readTrimmedPrefix(entry.getValue(), Math.max(1, remaining));
            } catch (IOException | SecurityException ignored) {
                continue;
            }
            if (content.isEmpty()) {
                continue;
            }

            String separator = result.isEmpty() ? "" : "\n\n";
            String header = separator + "### File: " + entry.getKey() + "\n\n";
            int contentBudget = remaining - header.length();
            result.append(header);
            if (content.length() > contentBudget) {
                result.append(content, 0, Math.max(0, contentBudget));
                return truncate(result, maxTotalChars);
            }
            result.append(content);
        }
        return result.toString();
    }

    private static Map<String, Path> findMarkdownFiles(Path workspace, Path docs) {
        Map<String, Path> files = new TreeMap<>();
        try {
            Files.walkFileTree(docs, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                    if (attrs.isRegularFile() && file.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".md")) {
                        String relative = workspace.relativize(file).toString()
                                .replace(file.getFileSystem().getSeparator(), "/");
                        files.put(relative, file);
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFileFailed(Path file, IOException failure) {
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult postVisitDirectory(Path dir, IOException failure) {
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException ignored) {
            // Keep any files discovered before a traversal failure.
        }
        return files;
    }

    private static String readTrimmedPrefix(Path file, int maxChars) throws IOException {
        try (Reader reader = new InputStreamReader(Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS),
                StandardCharsets.UTF_8.newDecoder())) {
            StringBuilder content = new StringBuilder();
            int trimmedLength = 0;
            char[] buffer = new char[4096];
            int count;
            while ((count = reader.read(buffer)) != -1) {
                for (int i = 0; i < count; i++) {
                    char ch = buffer[i];
                    boolean whitespace = Character.isWhitespace(ch);
                    if (content.isEmpty() && whitespace) {
                        continue;
                    }
                    if (content.length() < maxChars) {
                        content.append(ch);
                    }
                    if (!whitespace) {
                        trimmedLength = content.length();
                        if (trimmedLength == maxChars) {
                            return content.toString();
                        }
                    }
                }
            }
            return content.substring(0, trimmedLength);
        }
    }

    private static String truncate(StringBuilder result, int maxTotalChars) {
        int prefixLength = maxTotalChars - TRUNCATION_MARKER.length() - 1;
        if (prefixLength <= 0) {
            return maxTotalChars >= TRUNCATION_MARKER.length()
                    ? TRUNCATION_MARKER
                    : "...".substring(0, Math.min(3, maxTotalChars));
        }
        if (Character.isHighSurrogate(result.charAt(prefixLength - 1))) {
            prefixLength--;
        }
        String prefix = result.substring(0, prefixLength).stripTrailing();
        return prefix.isEmpty() ? TRUNCATION_MARKER : prefix + "\n" + TRUNCATION_MARKER;
    }
}

package io.speedle.steam.history;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import io.speedle.steam.model.RunRecord;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Persists and queries {@link RunRecord} entries as JSON Lines under
 * {@code <workspace>/.steam/history.jsonl}.
 */
public final class RunHistoryStore {
    private static final ObjectMapper MAPPER = new ObjectMapper()
            .registerModule(new JavaTimeModule())
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);

    private final Path historyFile;

    public static RunHistoryStore forWorkspace(Path workspace) {
        if (workspace == null) {
            throw new IllegalArgumentException("workspace is required");
        }
        return new RunHistoryStore(workspace.resolve(".steam").resolve("history.jsonl"));
    }

    public RunHistoryStore(Path historyFile) {
        if (historyFile == null) {
            throw new IllegalArgumentException("historyFile is required");
        }
        this.historyFile = historyFile;
    }

    public Path historyFile() {
        return historyFile;
    }

    /**
     * Appends one record as a single JSON line. Creates parent directories as needed.
     */
    public synchronized void append(RunRecord record) throws IOException {
        if (record == null) {
            throw new IllegalArgumentException("record is required");
        }
        Path parent = historyFile.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        String line = MAPPER.writeValueAsString(record) + "\n";
        Files.writeString(
                historyFile,
                line,
                StandardCharsets.UTF_8,
                StandardOpenOption.CREATE,
                StandardOpenOption.APPEND
        );
    }

    /**
     * Returns up to {@code limit} newest records (append order reversed). Blank and
     * corrupted lines are skipped gracefully.
     */
    public synchronized List<RunRecord> recent(int limit) {
        if (limit <= 0 || !Files.isRegularFile(historyFile)) {
            return List.of();
        }
        List<String> lines;
        try {
            lines = Files.readAllLines(historyFile, StandardCharsets.UTF_8);
        } catch (IOException e) {
            return List.of();
        }

        List<RunRecord> parsed = new ArrayList<>();
        for (String line : lines) {
            if (line == null || line.isBlank()) {
                continue;
            }
            try {
                RunRecord record = MAPPER.readValue(line, RunRecord.class);
                if (record != null) {
                    parsed.add(record);
                }
            } catch (IOException ignored) {
                // Skip corrupted lines without losing valid neighbors.
            }
        }

        Collections.reverse(parsed);
        if (parsed.size() > limit) {
            return List.copyOf(parsed.subList(0, limit));
        }
        return List.copyOf(parsed);
    }

    /**
     * Removes the history file if present.
     */
    public synchronized void clear() throws IOException {
        Files.deleteIfExists(historyFile);
    }
}

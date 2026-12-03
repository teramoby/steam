package io.speedle.steam.merge;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.UnaryOperator;

/** Persistent FIFO order, with a stable lock file separate from the atomically replaced data. */
public final class MergeQueueStore {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final ConcurrentHashMap<Path, Object> JVM_LOCKS = new ConcurrentHashMap<>();
    private final Path directory;

    public MergeQueueStore(Path repoRoot) {
        directory = repoRoot.toAbsolutePath().normalize().resolve(".steam");
    }

    public List<MergeQueueItem> list() throws IOException {
        return locked(List::copyOf);
    }

    /** Read one atomically published snapshot without creating directories or acquiring a file lock. */
    public List<MergeQueueItem> snapshot() throws IOException {
        return List.copyOf(read(directory.resolve("merge-queue.json")));
    }

    public void add(MergeQueueItem item) throws IOException {
        locked(items -> {
            if (items.stream().anyMatch(i -> i.id().equals(item.id()) || i.branch().equals(item.branch()))) {
                throw new IllegalArgumentException("Branch or item already queued: " + item.id());
            }
            items.add(item);
            write(items);
            return null;
        });
    }

    public MergeQueueItem setPriority(String id, boolean priority) throws IOException {
        return update(id, item -> item.withPriority(priority));
    }

    public MergeQueueItem hold(String id, String reason) throws IOException {
        return update(id, item -> item.withHold(true, reason));
    }

    public MergeQueueItem release(String id) throws IOException {
        return update(id, item -> item.withHold(false, null));
    }

    public MergeQueueItem remove(String id) throws IOException {
        return locked(items -> {
            MergeQueueItem removed = items.remove(indexOf(items, id));
            write(items);
            return removed;
        });
    }

    public Optional<MergeQueueItem> nextReady() throws IOException {
        return locked(items -> Optional.ofNullable(nextReady(items)));
    }

    // Keep selection, checks, integration and the resulting state change in one lock scope.
    MergeTrainExecutor.Result processNext(ItemProcessor processor) throws IOException {
        return locked(items -> {
            MergeQueueItem item = nextReady(items);
            if (item == null) {
                return MergeTrainExecutor.Result.empty();
            }
            MergeTrainExecutor.Result result = processor.process(item);
            int index = indexOf(items, item.id());
            if (result.status() == MergeTrainExecutor.Status.MERGED) {
                items.remove(index);
            } else {
                items.set(index, item.withHold(true, result.message()));
            }
            write(items);
            return result;
        });
    }

    public static MergeQueueItem nextReady(List<MergeQueueItem> items) {
        MergeQueueItem first = null;
        for (MergeQueueItem item : items) {
            if (item.held()) continue;
            if (item.priority()) return item;
            if (first == null) first = item;
        }
        return first;
    }

    private MergeQueueItem update(String id, UnaryOperator<MergeQueueItem> change) throws IOException {
        return locked(items -> {
            int index = indexOf(items, id);
            MergeQueueItem updated = change.apply(items.get(index));
            items.set(index, updated);
            write(items);
            return updated;
        });
    }

    private static int indexOf(List<MergeQueueItem> items, String id) {
        for (int i = 0; i < items.size(); i++) {
            if (items.get(i).id().equals(id)) return i;
        }
        throw new IllegalArgumentException("Unknown queue item: " + id);
    }

    private <T> T locked(QueueOperation<T> operation) throws IOException {
        Files.createDirectories(directory);
        Path dir = directory.toRealPath();
        Path lock = dir.resolve("merge-queue.json.lock");
        synchronized (JVM_LOCKS.computeIfAbsent(lock, ignored -> new Object())) {
            try (FileChannel channel = FileChannel.open(lock, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                 FileLock ignored = channel.lock()) {
                return operation.apply(read(dir.resolve("merge-queue.json")));
            }
        }
    }

    private static List<MergeQueueItem> read(Path file) throws IOException {
        try (var input = Files.newInputStream(file)) {
            List<MergeQueueItem> items = JSON.readValue(input, new TypeReference<ArrayList<MergeQueueItem>>() {});
            if (items == null || items.stream().anyMatch(item -> item == null || item.id() == null
                    || item.branch() == null || item.baseBranch() == null || item.reviewedHeadSha() == null)) {
                throw new IOException("Invalid merge queue: " + file);
            }
            return items;
        } catch (java.nio.file.NoSuchFileException e) {
            return new ArrayList<>();
        }
    }

    private void write(List<MergeQueueItem> items) throws IOException {
        Path tmp = Files.createTempFile(directory, ".merge-queue-", ".tmp");
        try {
            JSON.writerWithDefaultPrettyPrinter().writeValue(tmp.toFile(), items);
            Path file = directory.resolve("merge-queue.json");
            try {
                Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    @FunctionalInterface
    interface ItemProcessor {
        MergeTrainExecutor.Result process(MergeQueueItem item) throws IOException;
    }

    @FunctionalInterface
    private interface QueueOperation<T> {
        T apply(List<MergeQueueItem> items) throws IOException;
    }
}

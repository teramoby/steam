package io.speedle.steam.merge;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class MergeQueueStoreTest {
    @TempDir Path repo;

    @Test
    void priorityAndHoldDoNotReorderPersistedFifo() throws Exception {
        var store = new MergeQueueStore(repo);
        store.add(item("first", "worker/1"));
        store.add(item("second", "worker/2"));
        store.add(item("third", "worker/3"));
        assertEquals("first", store.nextReady().orElseThrow().id());
        store.setPriority("third", true);
        store.setPriority("second", true);
        assertEquals("second", store.nextReady().orElseThrow().id());
        store.hold("second", "waiting for review");
        assertEquals("third", store.nextReady().orElseThrow().id());
        store.release("second");
        assertEquals("second", store.nextReady().orElseThrow().id());
        store.setPriority("second", false);
        store.remove("third");
        var reopened = new MergeQueueStore(repo);
        assertEquals(List.of("first", "second"), reopened.list().stream().map(MergeQueueItem::id).toList());
        assertNull(reopened.list().getLast().holdReason());
        assertEquals("first", reopened.nextReady().orElseThrow().id());
    }

    @Test
    void duplicateIdAndBranchDoNotChangeQueue() throws Exception {
        var store = new MergeQueueStore(repo);
        var item = item("id", "branch");
        store.add(item);
        assertThrows(IllegalArgumentException.class, () -> store.add(item("id", "other")));
        assertThrows(IllegalArgumentException.class, () -> store.add(item("other", "branch")));
        assertEquals(List.of(item), store.list());
    }

    @Test
    void independentStoresSerializeWritesWithoutLosingItemsOrLeavingTempFiles() throws Exception {
        try (var pool = Executors.newFixedThreadPool(8)) {
            List<Callable<Void>> writes = IntStream.range(0, 40).mapToObj(i -> (Callable<Void>) () -> {
                new MergeQueueStore(repo).add(item("id-" + i, "branch-" + i));
                return null;
            }).toList();
            for (var result : pool.invokeAll(writes)) result.get();
        }
        assertEquals(40, new MergeQueueStore(repo).list().size());
        try (var files = Files.list(repo.resolve(".steam"))) {
            assertEquals(List.of("merge-queue.json", "merge-queue.json.lock"),
                    files.map(p -> p.getFileName().toString()).sorted().toList());
        }
    }

    private static MergeQueueItem item(String id, String branch) {
        return new MergeQueueItem(id, branch, "main", "reviewed", null, false, false, null, 0, null);
    }
}

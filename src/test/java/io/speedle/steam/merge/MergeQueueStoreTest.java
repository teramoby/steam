package io.speedle.steam.merge;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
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

    @Test
    void addWaitsForLockHeldByAnotherJvm() throws Exception {
        var store = new MergeQueueStore(repo);
        var first = item("first", "worker/1");
        var second = item("second", "worker/2");
        store.add(first);
        String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        String classpath = System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));
        try (var tasks = Executors.newVirtualThreadPerTaskExecutor()) {
            var child = new ProcessBuilder(java, "-cp", classpath, LockHolder.class.getName(),
                    repo.resolve(".steam/merge-queue.json.lock").toString())
                    .redirectError(ProcessBuilder.Redirect.INHERIT)
                    .start();
            try (var output = child.inputReader(); var input = child.getOutputStream()) {
                assertEquals("locked", tasks.submit(output::readLine).get(10, TimeUnit.SECONDS));
                var add = tasks.submit(() -> {
                    store.add(second);
                    return null;
                });
                assertThrows(TimeoutException.class, () -> add.get(300, TimeUnit.MILLISECONDS));
                input.write(1);
                input.flush();
                assertTrue(child.waitFor(10, TimeUnit.SECONDS), "Lock holder did not exit");
                assertEquals(0, child.exitValue());
                add.get(10, TimeUnit.SECONDS);
                assertEquals(List.of(first, second), new MergeQueueStore(repo).list());
            } finally {
                if (child.isAlive()) child.destroyForcibly();
            }
        }
    }

    public static class LockHolder {
        public static void main(String[] args) throws Exception {
            try (var channel = FileChannel.open(Path.of(args[0]), StandardOpenOption.WRITE);
                 var lock = channel.lock()) {
                System.out.println("locked");
                System.out.flush();
                System.in.read();
            }
        }
    }

    private static MergeQueueItem item(String id, String branch) {
        return new MergeQueueItem(id, branch, "main", "reviewed", null, false, false, null, 0, null);
    }
}

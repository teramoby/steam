package io.speedle.steam.cli;

import io.speedle.steam.git.WorktreeManager;
import io.speedle.steam.merge.MergeQueueItem;
import io.speedle.steam.merge.MergeQueueStore;
import io.speedle.steam.merge.MergeTrainExecutor;
import io.speedle.steam.merge.MergeTrainExecutor.Result;
import io.speedle.steam.merge.MergeTrainExecutor.Status;
import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.Callable;
import picocli.CommandLine.Command;
import picocli.CommandLine.Model.CommandSpec;
import picocli.CommandLine.Option;
import picocli.CommandLine.Parameters;
import picocli.CommandLine.ParentCommand;
import picocli.CommandLine.ScopeType;
import picocli.CommandLine.Spec;

@Command(name = "queue", description = "Manage the local serial merge queue.",
        mixinStandardHelpOptions = true, subcommands = {QueueCommand.ListItems.class, QueueCommand.Add.class,
                QueueCommand.Hold.class, QueueCommand.Release.class, QueueCommand.Priority.class,
                QueueCommand.Remove.class, QueueCommand.Run.class})
public final class QueueCommand implements Callable<Integer> {
    @Spec CommandSpec spec;
    @Option(names = "--json", scope = ScopeType.INHERIT, description = "Print JSON.")
    boolean json;
    private final Path workspace;

    public QueueCommand() {
        this(Path.of(""));
    }

    QueueCommand(Path workspace) {
        this.workspace = workspace.toAbsolutePath().normalize();
    }

    @Override
    public Integer call() {
        spec.commandLine().usage(spec.commandLine().getOut());
        return 0;
    }

    private record Services(MergeQueueStore store, MergeTrainExecutor train) {}

    private Services services() {
        WorktreeManager git = new WorktreeManager();
        var context = git.detectContext(workspace)
                .orElseThrow(() -> new IllegalArgumentException("Queue requires a Git repository with a commit"));
        MergeQueueStore store = new MergeQueueStore(context.repoRoot());
        return new Services(store, new MergeTrainExecutor(context, git, store));
    }

    @Command
    abstract static class Action implements Callable<Integer> {
        @ParentCommand QueueCommand queue;
        @Spec CommandSpec spec;

        @Override
        public final Integer call() {
            try {
                return execute(queue.services());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                spec.commandLine().getErr().println("Queue command interrupted");
                return 1;
            } catch (IOException | IllegalArgumentException e) {
                spec.commandLine().getErr().println(e.getMessage());
                return 1;
            }
        }

        abstract int execute(Services services) throws IOException, InterruptedException;

        void print(Object value, List<String> lines) throws IOException {
            var out = spec.commandLine().getOut();
            if (queue.json) out.println(SteamCommand.JSON.writeValueAsString(value));
            else lines.forEach(out::println);
        }

        int printItem(MergeQueueItem item) throws IOException {
            print(item, List.of(describe(item)));
            return 0;
        }

        static String describe(MergeQueueItem item) {
            return item.id() + " -> " + item.baseBranch()
                    + (item.priority() ? " [priority]" : "")
                    + (item.held() ? " [held]" + (item.holdReason() == null ? "" : " " + item.holdReason()) : "")
                    + (item.summary() == null ? "" : " — " + item.summary());
        }
    }

    @Command(name = "list", description = "List items in arrival order.", mixinStandardHelpOptions = true)
    static final class ListItems extends Action {
        @Override
        int execute(Services services) throws IOException {
            var items = services.store().list();
            print(items, items.isEmpty() ? List.of("Queue is empty") : items.stream().map(Action::describe).toList());
            return 0;
        }
    }

    @Command(name = "add", description = "Enqueue the current reviewed head of a local branch.",
            mixinStandardHelpOptions = true)
    static final class Add extends Action {
        @Parameters(index = "0", paramLabel = "<branch>") String branch;
        @Option(names = "--base", defaultValue = "main") String base;
        @Option(names = "--priority") boolean priority;
        @Option(names = "--summary") String summary;

        @Override
        int execute(Services services) throws IOException, InterruptedException {
            return printItem(services.train().enqueue(branch, base, priority, summary));
        }
    }

    @Command
    abstract static class ItemAction extends Action {
        @Parameters(index = "0", paramLabel = "<id>") String id;
    }

    @Command(name = "hold", description = "Hold an item without changing its position.", mixinStandardHelpOptions = true)
    static final class Hold extends ItemAction {
        @Option(names = "--reason") String reason;

        @Override
        int execute(Services services) throws IOException {
            return printItem(services.store().hold(id, reason));
        }
    }

    @Command(name = "release", description = "Make a held item ready again.", mixinStandardHelpOptions = true)
    static final class Release extends ItemAction {
        @Override
        int execute(Services services) throws IOException {
            return printItem(services.store().release(id));
        }
    }

    @Command(name = "priority", description = "Set or clear an item's priority.", mixinStandardHelpOptions = true)
    static final class Priority extends ItemAction {
        @Option(names = "--clear") boolean clear;

        @Override
        int execute(Services services) throws IOException {
            return printItem(services.store().setPriority(id, !clear));
        }
    }

    @Command(name = "remove", description = "Remove an item without changing Git refs.", mixinStandardHelpOptions = true)
    static final class Remove extends ItemAction {
        @Override
        int execute(Services services) throws IOException {
            return printItem(services.store().remove(id));
        }
    }

    @Command(name = "run", description = "Verify and merge the next ready item.", mixinStandardHelpOptions = true)
    static final class Run extends Action {
        @Option(names = "--all", description = "Continue until no ready items remain.") boolean all;

        @Override
        int execute(Services services) throws IOException {
            List<Result> results = all ? services.train().runAll() : List.of(services.train().runNext());
            print(all ? results : results.getFirst(), results.isEmpty() ? List.of("No ready queue items")
                    : results.stream().map(r -> r.status() + ": " + r.message()).toList());
            return results.stream().anyMatch(r -> r.status() != Status.EMPTY && r.status() != Status.MERGED) ? 1 : 0;
        }
    }
}

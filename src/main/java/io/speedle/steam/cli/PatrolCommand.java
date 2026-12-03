package io.speedle.steam.cli;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import io.speedle.steam.agent.CooldownStore;
import io.speedle.steam.agent.TerminalText;
import io.speedle.steam.patrol.PatrolFinding.Severity;
import io.speedle.steam.patrol.PatrolInspector;
import io.speedle.steam.patrol.PatrolReport;
import io.speedle.steam.patrol.PatrolSummarizer;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.concurrent.Callable;
import picocli.CommandLine.Command;
import picocli.CommandLine.Model.CommandSpec;
import picocli.CommandLine.Option;
import picocli.CommandLine.ParameterException;
import picocli.CommandLine.ParentCommand;
import picocli.CommandLine.Spec;

@Command(name = "patrol", description = "Inspect orchestration health without changing repository state.",
        mixinStandardHelpOptions = true)
public final class PatrolCommand implements Callable<Integer> {
    private static final ObjectMapper JSON = new ObjectMapper().registerModule(new JavaTimeModule())
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);

    @Spec CommandSpec spec;
    @ParentCommand SteamCommand parent;
    @Option(names = {"-C", "--cwd"}, description = "Workspace to inspect.") Path workspace;
    @Option(names = "--github", description = "Include open PR conflicts and failing checks.") boolean github;
    @Option(names = "--stale-minutes", defaultValue = "60", description = "Age threshold in minutes.") int staleMinutes;
    @Option(names = "--max-lines", defaultValue = "15", description = "Maximum text report lines per snapshot.")
    int maxLines;
    @Option(names = "--watch", paramLabel = "<seconds>", description = "Repeat after this many seconds.") Integer watch;
    @Option(names = "--max-iterations", description = "Stop watch mode after this many snapshots.")
    Integer maxIterations;
    @Option(names = "--summarize", description = "Ask a tool-free Haiku agent for triage (on stderr).")
    boolean summarize;
    @Option(names = "--json", description = "Print one JSON report per snapshot.") boolean json;

    private final CooldownStore cooldowns;
    private final Clock clock;

    public PatrolCommand() {
        this(new CooldownStore(), Clock.systemUTC());
    }

    PatrolCommand(CooldownStore cooldowns, Clock clock) {
        this.cooldowns = cooldowns;
        this.clock = clock;
    }

    @Override
    public Integer call() throws Exception {
        if (staleMinutes < 0 || maxLines < 1 || (watch != null && watch < 1)
                || (maxIterations != null && (watch == null || maxIterations < 1))) {
            throw new ParameterException(spec.commandLine(), "Require nonnegative --stale-minutes, positive "
                    + "--max-lines and --watch, and positive --max-iterations only with --watch.");
        }
        Path cwd = workspace != null ? workspace : parent != null ? parent.common.resolvedWorkspace() : Path.of("");
        var inspector = new PatrolInspector(cwd, cooldowns, Duration.ofMinutes(staleMinutes), clock);
        var out = spec.commandLine().getOut();
        var err = spec.commandLine().getErr();
        try {
            for (long iteration = 1; !Thread.currentThread().isInterrupted(); iteration++) {
                PatrolReport report = inspector.inspect(github);
                boolean actionable = report.findings().stream().anyMatch(f -> f.severity() != Severity.INFO);
                if (json) {
                    out.println(TerminalText.sanitize(JSON.writeValueAsString(report)));
                } else {
                    String prefix = watch == null ? "" : "[" + report.checkedAtUtc() + "] ";
                    if (!actionable) {
                        out.println(prefix + "patrol: nothing to do");
                    } else {
                        var top = report.findings().stream().limit(maxLines).toList();
                        for (int i = 0; i < top.size(); i++) {
                            var f = top.get(i);
                            out.println(TerminalText.sanitize((i == 0 ? prefix : "") + f.severity() + " ["
                                    + f.category() + "] " + f.subject() + ": " + f.message()
                                    + " — " + f.suggestedAction()));
                        }
                    }
                }
                out.flush();
                if (summarize && actionable) {
                    String advice = TerminalText.sanitize(new PatrolSummarizer().summarize(report));
                    if (Thread.currentThread().isInterrupted()) return 130;
                    advice.lines().limit(3).forEach(line -> err.println("patrol triage: " + line));
                    err.flush();
                }
                if (watch == null || (maxIterations != null && iteration >= maxIterations)) return 0;
                Thread.sleep(Duration.ofSeconds(watch));
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return 130;
    }
}

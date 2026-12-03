package io.speedle.steam.orchestrator;

import static org.assertj.core.api.Assertions.assertThat;

import io.speedle.steam.agent.AgentRegistry;
import io.speedle.steam.agent.CliRunner;
import io.speedle.steam.agent.CooldownStore;
import io.speedle.steam.model.AgentSpec;
import io.speedle.steam.model.ExecutionResult;
import io.speedle.steam.model.FailureKind;
import io.speedle.steam.model.ModelOptions;
import io.speedle.steam.model.TaskPhase;
import io.speedle.steam.util.ConsoleUi;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Drives the real engine (planning, failover, worktrees, wave integration) through a deterministic
 * {@link CliRunner} so per-task exceptions and late interrupts can be reproduced exactly.
 */
class WaveTaskIsolationTest {
    private static final Pattern TASK_ID = Pattern.compile("(?m)^TASK ID: (\\S+)$");
    private static final String SECRET = "sk-test-SECRET-0123456789";

    @TempDir
    Path tempDir;

    @Test
    void throwingTaskKeepsItsWorktreeWhileIndependentSiblingMergesAndDependentIsSkipped() throws Exception {
        Path repo = Files.createDirectories(tempDir.resolve("throw-repo"));
        initRepo(repo);
        String plan = "{\"mode\":\"EXECUTE\",\"summary\":\"three tasks\",\"directResponse\":null,\"tasks\":["
                + "{\"id\":\"t1\",\"title\":\"Throws\",\"description\":\"Create a.txt\",\"acceptance\":\"a.txt\","
                + "\"dependsOn\":[],\"targetFiles\":[\"a.txt\"],\"preferredSpecialty\":\"modules\"},"
                + "{\"id\":\"t2\",\"title\":\"Sibling\",\"description\":\"Create b.txt\",\"acceptance\":\"b.txt\","
                + "\"dependsOn\":[],\"targetFiles\":[\"b.txt\"],\"preferredSpecialty\":\"modules\"},"
                + "{\"id\":\"t3\",\"title\":\"Dependent\",\"description\":\"Create c.txt\",\"acceptance\":\"c.txt\","
                + "\"dependsOn\":[\"t1\"],\"targetFiles\":[\"c.txt\"],\"preferredSpecialty\":\"modules\"}]}";
        List<String> codeCalls = new CopyOnWriteArrayList<>();
        List<TaskPhase> otherCalls = new CopyOnWriteArrayList<>();

        Fixture fx = fixture(repo, "throw", (spec, phase, prompt, dir) -> {
            if (phase == TaskPhase.PLAN) {
                return ok(spec, phase, plan);
            }
            if (phase != TaskPhase.CODE) {
                otherCalls.add(phase);
                return ok(spec, phase, "ok");
            }
            String task = taskId(prompt);
            codeCalls.add(task);
            switch (task) {
                case "t1" -> {
                    write(dir.resolve("a.txt"), "partial\n");
                    throw new IllegalStateException("provider crashed, token=" + SECRET + " at " + dir);
                }
                case "t2" -> {
                    write(dir.resolve("b.txt"), "sibling\n");
                    return ok(spec, phase, "STEAM_STATUS: READY: wrote b");
                }
                default -> {
                    return ok(spec, phase, "STEAM_STATUS: READY: unexpected " + task);
                }
            }
        });

        OrchestratorEngine.RunOutcome outcome = fx.engine().run("Implement", List.of(), noReviewOptions());

        assertThat(outcome.taskRecords()).hasSize(3);
        assertThat(outcome.allSucceeded()).isFalse();
        assertThat(codeCalls).containsExactlyInAnyOrder("t1", "t2");
        assertThat(otherCalls).isEmpty();

        OrchestratorEngine.TaskExecutionRecord t2 = record(outcome, "t2");
        assertThat(t2.approved()).isTrue();
        assertThat(t2.merged()).isTrue();
        assertThat(repo.resolve("b.txt")).content(StandardCharsets.UTF_8).isEqualTo("sibling\n");

        OrchestratorEngine.TaskExecutionRecord t1 = record(outcome, "t1");
        String t1Branch = branch(repo, "/t1");
        assertThat(t1.approved()).isFalse();
        assertThat(t1.merged()).isFalse();
        assertThat(t1.preserveWorktree()).isTrue();
        assertThat(t1.summary()).contains("IllegalStateException").contains(t1Branch).contains("已保留");
        assertThat(t1.summary()).doesNotContain(SECRET).doesNotContain("provider crashed");
        assertThat(outcome.finalAnswer()).doesNotContain(SECRET);
        Path t1Worktree = worktreeFor(repo, t1Branch);
        assertThat(t1Worktree.resolve("a.txt")).content(StandardCharsets.UTF_8).isEqualTo("partial\n");
        assertThat(repo.resolve("a.txt")).doesNotExist();

        OrchestratorEngine.TaskExecutionRecord t3 = record(outcome, "t3");
        assertThat(t3.authorAgentId()).isEqualTo("skipped");
        assertThat(t3.approved()).isFalse();
        assertThat(repo.resolve("c.txt")).doesNotExist();
        assertThat(git(repo, "branch", "--list", "steam/*")).doesNotContain("/t2").doesNotContain("/t3");
    }

    @Test
    void lateInterruptWithRateLimitedResultRecordsCooldownThenStopsBeforeRecoveryOrCommit() throws Exception {
        Path repo = Files.createDirectories(tempDir.resolve("interrupt-repo"));
        initRepo(repo);
        String baseSha = git(repo, "rev-parse", "HEAD").trim();
        String plan = "{\"mode\":\"EXECUTE\",\"summary\":\"one task\",\"directResponse\":null,\"tasks\":["
                + "{\"id\":\"t1\",\"title\":\"Throttled\",\"description\":\"Create x.txt\",\"acceptance\":\"x.txt\","
                + "\"dependsOn\":[],\"targetFiles\":[\"x.txt\"],\"preferredSpecialty\":\"modules\"}]}";
        List<String> calls = new CopyOnWriteArrayList<>();

        Fixture fx = fixture(repo, "interrupt", (spec, phase, prompt, dir) -> {
            if (phase == TaskPhase.PLAN) {
                return ok(spec, phase, plan);
            }
            calls.add(phase + ":" + spec.id());
            if (phase != TaskPhase.CODE) {
                return ok(spec, phase, "Recovery guidance that must never be requested.");
            }
            write(dir.resolve("x.txt"), "partial\n");
            // The interrupt lands after the provider exited with a cooldown-eligible error.
            Thread.currentThread().interrupt();
            return new ExecutionResult(spec.id(), spec.vendor(), phase, 1,
                    "STEAM_STATUS: BLOCKED: provider throttled - need recovery",
                    "rate limit exceeded, too many requests",
                    5L, FailureKind.RATE_LIMITED, FailureKind.RATE_LIMITED.defaultCooldownSeconds(), List.of());
        });

        OrchestratorEngine.RunOutcome outcome = fx.engine().run("Implement", List.of(), reviewOptions());

        assertThat(Thread.currentThread().isInterrupted()).isFalse();
        assertThat(calls).hasSize(1);
        assertThat(calls.getFirst()).startsWith("CODE:");
        String author = calls.getFirst().substring("CODE:".length());
        assertThat(fx.store().activeFor(author, Instant.now().getEpochSecond()).orElseThrow().kind())
                .isEqualTo(FailureKind.RATE_LIMITED);

        OrchestratorEngine.TaskExecutionRecord t1 = record(outcome, "t1");
        assertThat(t1.approved()).isFalse();
        assertThat(t1.merged()).isFalse();
        assertThat(t1.preserveWorktree()).isTrue();
        assertThat(t1.summary()).contains("已取消").contains("RATE_LIMITED")
                .doesNotContain("rate limit exceeded");

        String t1Branch = branch(repo, "/t1");
        assertThat(git(repo, "rev-parse", t1Branch).trim()).isEqualTo(baseSha);
        assertThat(git(repo, "rev-parse", "HEAD").trim()).isEqualTo(baseSha);
        Path worktree = worktreeFor(repo, t1Branch);
        assertThat(worktree.resolve("x.txt")).content(StandardCharsets.UTF_8).isEqualTo("partial\n");
        assertThat(git(worktree, "status", "--porcelain")).contains("?? x.txt");
        assertThat(repo.resolve("x.txt")).doesNotExist();
    }

    @FunctionalInterface
    private interface Script {
        ExecutionResult run(AgentSpec spec, TaskPhase phase, String prompt, Path dir) throws Exception;
    }

    private record Fixture(OrchestratorEngine engine, CooldownStore store) {}

    private Fixture fixture(Path repo, String prefix, Script script) throws Exception {
        Path bin = tempDir.resolve(prefix + "-bin");
        Files.writeString(bin, "#!/bin/sh\nexit 0\n");
        Files.setPosixFilePermissions(bin, PosixFilePermissions.fromString("rwxr-xr-x"));
        CooldownStore store = new CooldownStore(tempDir.resolve(prefix + "-cooldowns.json"));
        AgentRegistry registry = new AgentRegistry(store,
                List.of(agent("alpha", "vendor-a", bin), agent("beta", "vendor-b", bin)),
                List.of(repo.getParent()));
        CliRunner runner = new CliRunner(registry) {
            @Override
            public ExecutionResult executeConfigured(
                    AgentSpec spec, TaskPhase phase, String prompt, Path workingDir, boolean allowWrite,
                    ModelOptions options, Duration timeout, Duration stallTimeout,
                    Consumer<String> liveLineListener
            ) {
                try {
                    return script.run(spec, phase, prompt, workingDir);
                } catch (RuntimeException e) {
                    throw e;
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            }
        };
        ConsoleUi ui = new ConsoleUi(new PrintStream(OutputStream.nullOutputStream()), false, true, false);
        return new Fixture(new OrchestratorEngine(repo, registry, store, ui, runner), store);
    }

    private static ExecutionResult ok(AgentSpec spec, TaskPhase phase, String stdout) {
        return new ExecutionResult(spec.id(), spec.vendor(), phase, 0, stdout, "", 1L,
                FailureKind.NONE, 0L, List.of());
    }

    private static String taskId(String prompt) {
        Matcher m = TASK_ID.matcher(prompt);
        if (!m.find()) {
            throw new AssertionError("CODE prompt without TASK ID");
        }
        return m.group(1);
    }

    private static void write(Path file, String text) throws Exception {
        Files.writeString(file, text, StandardCharsets.UTF_8);
    }

    private static OrchestratorEngine.OrchestrationOptions noReviewOptions() {
        return new OrchestratorEngine.OrchestrationOptions(
                Set.of(), null, false, true, false, 3, 2, 2, true, Duration.ofSeconds(30));
    }

    private static OrchestratorEngine.OrchestrationOptions reviewOptions() {
        return new OrchestratorEngine.OrchestrationOptions(
                Set.of(), null, true, true, false, 3, 2, 2, true, Duration.ofSeconds(30));
    }

    private static AgentSpec agent(String id, String vendor, Path executable) {
        Map<TaskPhase, Integer> strengths = Map.of(
                TaskPhase.PLAN, 90, TaskPhase.CODE, 90, TaskPhase.REVIEW, 80,
                TaskPhase.EXPLORE, 85, TaskPhase.JUDGE, 40);
        return new AgentSpec(
                id, id, vendor, executable.toAbsolutePath().toString(),
                List.of(), List.of(), List.of("--version"), null, null, strengths, List.of("modules"), true);
    }

    private static OrchestratorEngine.TaskExecutionRecord record(OrchestratorEngine.RunOutcome outcome, String id) {
        return outcome.taskRecords().stream()
                .filter(r -> id.equals(r.taskId()))
                .findFirst()
                .orElseThrow();
    }

    private static String branch(Path repo, String suffix) throws Exception {
        return git(repo, "branch", "--list", "--format=%(refname:short)", "steam/*").lines()
                .map(String::strip)
                .filter(b -> b.endsWith(suffix))
                .findFirst()
                .orElseThrow(() -> new AssertionError("No preserved branch ending in " + suffix));
    }

    private static Path worktreeFor(Path repo, String branch) throws Exception {
        for (String entry : git(repo, "worktree", "list", "--porcelain").split("\n\n")) {
            if (entry.lines().anyMatch(("branch refs/heads/" + branch)::equals)) {
                Path worktree = Path.of(entry.lines().findFirst().orElseThrow().substring("worktree ".length()));
                assertThat(worktree).isDirectory();
                return worktree;
            }
        }
        throw new AssertionError("No worktree registered for " + branch);
    }

    private static void initRepo(Path repo) throws Exception {
        git(repo, "init", "-b", "main");
        git(repo, "config", "user.email", "steam@localhost");
        git(repo, "config", "user.name", "steam");
        git(repo, "config", "commit.gpgsign", "false");
        git(repo, "config", "core.autocrlf", "false");
        Path noHooks = Files.createDirectories(repo.resolve("no-hooks"));
        git(repo, "config", "core.hooksPath", noHooks.toAbsolutePath().toString());
        Files.writeString(repo.resolve("README.md"), "init\n");
        git(repo, "add", "README.md");
        git(repo, "commit", "-m", "init");
    }

    private static String git(Path cwd, String... args) throws Exception {
        List<String> command = new ArrayList<>();
        command.add("git");
        command.addAll(List.of(args));
        ProcessBuilder pb = new ProcessBuilder(command);
        pb.directory(cwd.toFile());
        pb.environment().put("GIT_CONFIG_GLOBAL", "/dev/null");
        pb.environment().put("GIT_CONFIG_SYSTEM", "/dev/null");
        pb.environment().put("GIT_TERMINAL_PROMPT", "0");
        Process process = pb.start();
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<String> outF = pool.submit(() -> new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8));
            Future<String> errF = pool.submit(() -> new String(process.getErrorStream().readAllBytes(), StandardCharsets.UTF_8));
            if (!process.waitFor(30, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                throw new IllegalStateException("git timed out: " + command);
            }
            String out = outF.get(5, TimeUnit.SECONDS);
            String err = errF.get(5, TimeUnit.SECONDS);
            if (process.exitValue() != 0) {
                throw new IllegalStateException("git " + List.of(args) + " failed (" + process.exitValue() + "): " + err + out);
            }
            return out;
        }
    }
}

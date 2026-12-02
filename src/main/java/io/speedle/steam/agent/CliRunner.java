package io.speedle.steam.agent;

import io.speedle.steam.model.AgentSpec;
import io.speedle.steam.model.ExecutionResult;
import io.speedle.steam.model.FailureKind;
import io.speedle.steam.model.TaskPhase;
import java.io.BufferedReader;
import java.io.File;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Executes LLM CLI subprocesses using Java 21 Virtual Threads for non-blocking concurrent
 * stdin/stdout/stderr streaming, strict timeout enforcement, and descendant cleanup.
 */
public final class CliRunner {
    private static final Pattern ANSI_CSI = Pattern.compile("\\u001B\\[[0-?]*[ -/]*[@-~]");
    private static final String PROMPT_TOKEN = "{prompt}";

    private final AgentRegistry registry;

    public CliRunner(AgentRegistry registry) {
        this.registry = registry;
    }

    public ExecutionResult execute(
            AgentSpec spec,
            TaskPhase phase,
            String prompt,
            Path workingDirectory,
            boolean allowWrite,
            String modelOverride,
            Duration timeout,
            Consumer<String> liveLineListener
    ) {
        Optional<Path> resolved = registry.resolveExecutable(spec);
        if (resolved.isEmpty()) {
            return new ExecutionResult(
                    spec.id(), spec.vendor(), phase, 127, "",
                    "Executable not found: " + spec.executable(),
                    0L, FailureKind.UNAVAILABLE,
                    FailureKind.UNAVAILABLE.defaultCooldownSeconds(),
                    List.of()
            );
        }

        List<String> template = allowWrite ? spec.writeArgs() : spec.readOnlyArgs();
        boolean usesPromptArg = template.contains(PROMPT_TOKEN);
        List<String> cmd = new ArrayList<>();
        cmd.add(resolved.get().toString());

        String effectiveModel = (modelOverride != null && !modelOverride.isBlank())
                ? modelOverride.trim()
                : spec.defaultModel();

        if (effectiveModel != null && !effectiveModel.isBlank()
                && spec.modelFlag() != null && !spec.modelFlag().isBlank()) {
            // Insert model flag right after subcommand if first arg is a subcommand like `chat` or `exec`
            int insertPos = 1;
            if (!template.isEmpty() && !template.getFirst().startsWith("-")) {
                cmd.add(template.getFirst());
                for (int i = 1; i < template.size(); i++) {
                    String arg = template.get(i);
                    if (insertPos == 1 && (arg.equals("-") || arg.equals(PROMPT_TOKEN) || arg.equals("-p") || arg.equals("--print"))) {
                        cmd.add(spec.modelFlag());
                        cmd.add(effectiveModel);
                        insertPos = -1;
                    }
                    cmd.add(arg.equals(PROMPT_TOKEN) ? prompt : arg);
                }
                if (insertPos != -1) {
                    cmd.add(spec.modelFlag());
                    cmd.add(effectiveModel);
                }
            } else {
                cmd.add(spec.modelFlag());
                cmd.add(effectiveModel);
                for (String arg : template) {
                    cmd.add(arg.equals(PROMPT_TOKEN) ? prompt : arg);
                }
            }
        } else {
            for (String arg : template) {
                cmd.add(arg.equals(PROMPT_TOKEN) ? prompt : arg);
            }
        }

        long startNanos = System.nanoTime();
        Process process = null;
        ExecutorService ioPool = Executors.newVirtualThreadPerTaskExecutor();
        Future<?> stdinWriter = null;
        try {
            ProcessBuilder pb = new ProcessBuilder(cmd);
            if (workingDirectory != null) {
                pb.directory(workingDirectory.toFile());
            }
            prepareEnvironment(pb.environment());

            process = pb.start();
            final Process procRef = process;

            stdinWriter = ioPool.submit(() -> {
                try (OutputStream os = procRef.getOutputStream()) {
                    if (!usesPromptArg && prompt != null) {
                        os.write(prompt.getBytes(StandardCharsets.UTF_8));
                        os.flush();
                    }
                } catch (Exception ignored) {
                }
            });

            Future<String> stdoutReader = ioPool.submit(() ->
                    streamLines(procRef.getInputStream(), line -> {
                        if (liveLineListener != null) {
                            liveLineListener.accept("[" + spec.id() + "] " + stripAnsi(line));
                        }
                    }));

            Future<String> stderrReader = ioPool.submit(() ->
                    streamLines(procRef.getErrorStream(), null));

            long timeoutMillis = timeout != null ? Math.max(1000L, timeout.toMillis()) : 300_000L;
            boolean finished = process.waitFor(timeoutMillis, TimeUnit.MILLISECONDS);
            if (!finished) {
                killProcessTree(process);
                process.waitFor(3, TimeUnit.SECONDS);
            }

            // Readers run alongside the process, so the pipe cannot fill and deadlock waitFor.
            // Bound the join so a descendant that inherited a pipe cannot hang the caller forever.
            String rawOut = stripAnsi(awaitReader(stdoutReader, 15));
            String rawErr = stripAnsi(awaitReader(stderrReader, 15));
            int exitCode = finished ? process.exitValue() : 124;
            long durationMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);

            FailureClassifier.Classification cls = FailureClassifier.classify(exitCode, rawOut, rawErr, !finished);
            return new ExecutionResult(
                    spec.id(),
                    spec.vendor(),
                    phase,
                    exitCode,
                    rawOut,
                    rawErr,
                    durationMs,
                    cls.kind(),
                    cls.cooldownSeconds(),
                    List.of()
            );
        } catch (Exception e) {
            if (process != null) {
                killProcessTree(process);
            }
            long durationMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
            return new ExecutionResult(
                    spec.id(), spec.vendor(), phase, 126, "",
                    e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage(),
                    durationMs, FailureKind.UNAVAILABLE,
                    FailureKind.UNAVAILABLE.defaultCooldownSeconds(),
                    List.of()
            );
        } finally {
            if (stdinWriter != null) {
                stdinWriter.cancel(true);
            }
            if (process != null) {
                try {
                    process.getOutputStream().close();
                } catch (Exception ignored) {
                }
                if (process.isAlive()) {
                    killProcessTree(process);
                }
            }
            ioPool.shutdownNow();
            try {
                ioPool.awaitTermination(3, TimeUnit.SECONDS);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private static void prepareEnvironment(Map<String, String> env) {
        env.put("GIT_TERMINAL_PROMPT", "0");
        env.put("NO_COLOR", "1");
        env.remove("CLAUDECODE"); // Prevent nested Claude Code refusal when steam is invoked inside Claude Code
        String extraPath = AgentRegistry.defaultSearchDirs().stream()
                .map(Path::toString)
                .collect(Collectors.joining(File.pathSeparator));
        env.put("PATH", extraPath);
    }

    private static String streamLines(InputStream in, Consumer<String> listener) {
        StringBuilder sb = new StringBuilder();
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                sb.append(line).append('\n');
                if (listener != null) {
                    listener.accept(line);
                }
            }
        } catch (Exception ignored) {
        }
        return sb.toString();
    }

    private static String awaitReader(Future<String> future, int seconds) {
        if (future == null) {
            return "";
        }
        try {
            String value = future.get(seconds, TimeUnit.SECONDS);
            return value == null ? "" : value;
        } catch (Exception e) {
            future.cancel(true);
            return "";
        }
    }

    private static void killProcessTree(Process process) {
        try {
            ProcessHandle handle = process.toHandle();
            handle.descendants().forEach(ProcessHandle::destroyForcibly);
            handle.destroyForcibly();
        } catch (Exception ignored) {
            process.destroyForcibly();
        }
    }

    public static String stripAnsi(String input) {
        if (input == null || input.isEmpty()) {
            return "";
        }
        return ANSI_CSI.matcher(input).replaceAll("");
    }
}

package io.speedle.steam.agent;

import io.speedle.steam.model.AgentSpec;
import io.speedle.steam.util.ChildEnvironment;
import io.speedle.steam.model.ExecutionResult;
import io.speedle.steam.model.FailureKind;
import io.speedle.steam.model.ModelOptions;
import io.speedle.steam.model.TaskPhase;
import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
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
        ModelOptions options = modelOverride == null || modelOverride.isBlank()
                ? ModelOptions.EMPTY : new ModelOptions(modelOverride, null);
        return executeConfigured(spec, phase, prompt, workingDirectory, allowWrite, options, timeout, liveLineListener);
    }

    public static void validateOptions(AgentSpec spec, ModelOptions options) {
        ProviderArguments.forOptions(spec, options);
        ProviderArguments.forTemplate(spec, spec.readOnlyArgs(), options);
        ProviderArguments.forTemplate(spec, spec.writeArgs(), options);
    }

    public ExecutionResult executeConfigured(
            AgentSpec spec, TaskPhase phase, String prompt, Path workingDirectory, boolean allowWrite,
            ModelOptions options, Duration timeout, Consumer<String> liveLineListener
    ) {
        ProviderArguments selection = ProviderArguments.forOptions(spec, options);
        List<String> template = ProviderArguments.forTemplate(spec,
                allowWrite ? spec.writeArgs() : spec.readOnlyArgs(), options);
        int dshInsertAt = selection.dshConfig().isEmpty() ? 0 : 1 + DshOverlay.insertionPoint(template);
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

        boolean usesPromptArg = template.contains(PROMPT_TOKEN);
        List<String> cmd = new ArrayList<>();
        cmd.add(resolved.get().toString());

        int firstOption = 0;
        if (!template.isEmpty() && !template.getFirst().startsWith("-") && !PROMPT_TOKEN.equals(template.getFirst())) {
            cmd.add(template.getFirst()); // e.g. codex exec or kiro chat
            firstOption = 1;
        }
        cmd.addAll(selection.tokens());
        for (String arg : template.subList(firstOption, template.size())) {
            cmd.add(PROMPT_TOKEN.equals(arg) ? prompt : arg);
        }

        long startNanos = System.nanoTime();
        Process process = null;
        Path dshPatch = null;
        ExecutorService ioPool = Executors.newVirtualThreadPerTaskExecutor();
        Future<?> stdinWriter = null;
        try {
            if (!selection.dshConfig().isEmpty()) {
                dshPatch = Files.createTempFile("steam-dsh-", ".patch.yml");
                DshOverlay.write(dshPatch, selection.dshConfig());
                cmd.addAll(dshInsertAt, List.of("--patch", dshPatch.toString()));
            }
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
            boolean modelUnavailable = cls.kind() == FailureKind.MODEL_UNAVAILABLE;
            String publicOut = modelUnavailable ? "" : rawOut;
            String publicErr = modelUnavailable ? modelUnavailableMessage(spec, options) : rawErr;
            return new ExecutionResult(
                    spec.id(),
                    spec.vendor(),
                    phase,
                    exitCode,
                    publicOut,
                    publicErr,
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
            if (dshPatch != null) {
                try {
                    Files.deleteIfExists(dshPatch);
                } catch (IOException e) {
                    dshPatch.toFile().deleteOnExit();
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

    private static String modelUnavailableMessage(AgentSpec spec, ModelOptions options) {
        String model = firstNonBlank(
                options == null ? null : options.model(),
                spec.defaultModel(),
                "provider default"
        );
        String effort = firstNonBlank(
                options == null ? null : options.effort(),
                "provider default"
        );
        return "远端拒绝了 " + spec.id()
                + " 当前的模型或推理配置（model=" + model + ", effort=" + effort
                + "），请运行 steam team 调整角色配置后重试。";
    }

    private static String firstNonBlank(String... values) {
        for (String value : values) {
            if (value != null && !value.isBlank()) {
                return value.trim();
            }
        }
        return "provider default";
    }

    static void prepareEnvironment(Map<String, String> env) {
        env.put("GIT_TERMINAL_PROMPT", "0");
        env.put("NO_COLOR", "1");
        ChildEnvironment.scrub(env);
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

package io.speedle.steam.agent;

import io.speedle.steam.agent.IsolationPolicy.CredentialScope;
import io.speedle.steam.model.AgentSpec;
import io.speedle.steam.util.ChildEnvironment;
import io.speedle.steam.util.CredentialRedaction;
import io.speedle.steam.model.ExecutionResult;
import io.speedle.steam.model.FailureKind;
import io.speedle.steam.model.ModelOptions;
import io.speedle.steam.model.TaskPhase;
import java.io.BufferedReader;
import java.io.File;
import java.io.FilterInputStream;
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
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Executes LLM CLI subprocesses using Java 21 Virtual Threads for non-blocking concurrent
 * stdin/stdout/stderr streaming, strict timeout enforcement, and descendant cleanup.
 */
public class CliRunner {
    private static final Pattern ANSI_CSI = Pattern.compile("\\u001B\\[[0-?]*[ -/]*[@-~]");
    private static final Pattern OPENAI_MODEL = Pattern.compile("openai/[^\\s\\p{Cntrl}]+",
            Pattern.UNICODE_CHARACTER_CLASS);
    // Only options with known arity that preserve the local run and message semantics.
    // In particular, --attach and --command are not ordinary options for this invocation.
    private static final Set<String> OPENCODE_RUN_SWITCHES = Set.of("--archived", "--continue", "-c",
            "--fork", "--thinking", "--share", "--print-logs", "--standalone");
    private static final Set<String> OPENCODE_RUN_VALUES = Set.of("--agent", "--format", "--variant",
            "--title", "--dir", "--session", "-s", "--file", "-f", "--log-level");
    private static final String PROMPT_TOKEN = "{prompt}";
    private static final ThreadLocal<InboxAccess> PENDING_INBOX = new ThreadLocal<>();

    private final AgentRegistry registry;
    private final Map<String, String> extraBaseEnv;

    public CliRunner(AgentRegistry registry) {
        this(registry, Map.of());
    }

    /**
     * Seeds synthetic base environment variables before {@link #prepareEnvironment} scrubbing, so
     * isolation behavior can be exercised without mutating the JVM process environment.
     */
    CliRunner(AgentRegistry registry, Map<String, String> extraBaseEnv) {
        this.registry = registry;
        this.extraBaseEnv = extraBaseEnv == null || extraBaseEnv.isEmpty()
                ? Map.of() : Map.copyOf(extraBaseEnv);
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
        return execute(spec, phase, prompt, workingDirectory, allowWrite, modelOverride, timeout, null,
                liveLineListener);
    }

    public ExecutionResult execute(
            AgentSpec spec, TaskPhase phase, String prompt, Path workingDirectory, boolean allowWrite,
            String modelOverride, Duration timeout, Duration stallTimeout, Consumer<String> liveLineListener
    ) {
        ModelOptions options = modelOverride == null || modelOverride.isBlank()
                ? ModelOptions.EMPTY : new ModelOptions(modelOverride, null);
        return executeConfigured(spec, phase, prompt, workingDirectory, allowWrite, options, timeout,
                stallTimeout, liveLineListener);
    }

    public static void validateOptions(AgentSpec spec, ModelOptions options) {
        ProviderArguments.forOptions(spec, options);
        ProviderArguments.forTemplate(spec, spec.readOnlyArgs(), options);
        ProviderArguments.forTemplate(spec, spec.writeArgs(), options);
        if (options != null) {
            for (String fallback : options.fallbackModels()) {
                ModelOptions single = options.forModel(fallback);
                ProviderArguments.forOptions(spec, single);
                ProviderArguments.forTemplate(spec, spec.readOnlyArgs(), single);
                ProviderArguments.forTemplate(spec, spec.writeArgs(), single);
            }
        }
    }

    public ExecutionResult executeConfigured(
            AgentSpec spec, TaskPhase phase, String prompt, Path workingDirectory, boolean allowWrite,
            ModelOptions options, Duration timeout, Consumer<String> liveLineListener
    ) {
        return executeConfigured(spec, phase, prompt, workingDirectory, allowWrite, options, timeout, null,
                liveLineListener);
    }

    /**
     * Task inbox access for one CODE worker. The {@code ackSecret} is the task-specific ACK capability;
     * it is delivered only through the reserved {@link ChildEnvironment#INBOX_ACK_SECRET} variable of
     * the owning task's CODE worker and never appears in argv, prompts, logs or {@link #toString()}.
     */
    public record InboxAccess(Path inboxPath, Path ackPath, String ackSecret) {
        public InboxAccess(Path inboxPath, Path ackPath) {
            this(inboxPath, ackPath, null);
        }

        @Override
        public String toString() {
            return "InboxAccess[inboxPath=" + inboxPath + ", ackPath=" + ackPath + "]";
        }
    }

    public ExecutionResult executeConfigured(
            AgentSpec spec, TaskPhase phase, String prompt, Path workingDirectory, boolean allowWrite,
            ModelOptions options, Duration timeout, Duration stallTimeout, Consumer<String> liveLineListener
    ) {
        // Consume (never inherit) inbox access handed over by the overload below.
        InboxAccess inbox = PENDING_INBOX.get();
        PENDING_INBOX.remove();
        return executeResolved(spec, phase, prompt, workingDirectory, allowWrite, options, timeout,
                stallTimeout, liveLineListener, inbox);
    }

    /**
     * Same as above with task inbox access. Dispatches through the overridable overload above so
     * deterministic test runners keep intercepting every execution.
     */
    public ExecutionResult executeConfigured(
            AgentSpec spec, TaskPhase phase, String prompt, Path workingDirectory, boolean allowWrite,
            ModelOptions options, Duration timeout, Duration stallTimeout, Consumer<String> liveLineListener,
            InboxAccess inbox
    ) {
        if (inbox == null) {
            return executeConfigured(spec, phase, prompt, workingDirectory, allowWrite, options, timeout,
                    stallTimeout, liveLineListener);
        }
        PENDING_INBOX.set(inbox);
        try {
            return executeConfigured(spec, phase, prompt, workingDirectory, allowWrite, options, timeout,
                    stallTimeout, liveLineListener);
        } finally {
            PENDING_INBOX.remove();
        }
    }

    private ExecutionResult executeResolved(
            AgentSpec spec, TaskPhase phase, String prompt, Path workingDirectory, boolean allowWrite,
            ModelOptions options, Duration timeout, Duration stallTimeout, Consumer<String> liveLineListener,
            InboxAccess inbox
    ) {
        CredentialScope scope = CredentialScope.resolve(spec, null);
        if (scope == CredentialScope.MISMATCH) {
            return configurationError(spec, phase, CredentialScope.mismatchMessage(spec, null));
        }
        String configuredModel = options != null && options.model() != null ? options.model() : spec.defaultModel();
        ProviderArguments selection;
        List<String> template;
        try {
            selection = ProviderArguments.forOptions(spec, options);
            template = ProviderArguments.forTemplate(spec,
                    allowWrite ? spec.writeArgs() : spec.readOnlyArgs(), options);
        } catch (IllegalArgumentException e) {
            if (scope == CredentialScope.OPENCODE && hasOpenAiPrefix(configuredModel)) {
                return configurationError(spec, phase, e.getMessage());
            }
            throw e;
        }
        String home = System.getProperty("user.home");
        List<String> extraArgs = expandExtraArgs(spec, home);
        int dshPoint = selection.dshConfig().isEmpty() ? 0 : DshOverlay.insertionPoint(template);
        int dshInsertAt = selection.dshConfig().isEmpty() ? 0
                : 1 + dshPoint + (dshPoint > firstOptionIndex(template) ? extraArgs.size() : 0);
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

        scope = CredentialScope.resolve(spec, resolved.get());
        if (scope == CredentialScope.MISMATCH) {
            return configurationError(spec, phase, CredentialScope.mismatchMessage(spec, resolved.get()));
        }
        boolean worker = IsolationPolicy.isWorker(phase, allowWrite);
        // The ACK capability belongs only to the owning task's writeable CODE worker.
        InboxAccess taskInbox = worker && allowWrite && phase == TaskPhase.CODE ? inbox : null;
        String effectivePrompt = prompt;
        if (worker && prompt != null) {
            effectivePrompt = IsolationPolicy.guardrailPreamble(spec, taskInbox) + prompt;
        }
        // Same resolver as TaskInboxStore (steam.config.home, then XDG_CONFIG_HOME, then ~/.config).
        String xdg = IsolationPolicy.trustedConfigHome();
        List<String> nativeDeny = worker ? nativeDenyArguments(spec, home, xdg) : List.of();
        boolean geminiPolicy = worker && "gemini".equals(IsolationPolicy.key(spec));
        String policyToml = geminiPolicy ? IsolationPolicy.geminiPolicyToml(
                IsolationPolicy.effectiveDenyCommands(spec), IsolationPolicy.effectiveDeniedTools(spec),
                home, xdg) : null;

        boolean usesPromptArg = template.contains(PROMPT_TOKEN);
        // Keep the prompt slot out of option parsing, even if the prompt itself looks like a flag.
        List<String> cmd = buildCommand(resolved.get(), template, extraArgs, selection.tokens(), nativeDeny, null);
        int denyInsertAt = 1 + firstOptionIndex(template) + extraArgs.size() + selection.tokens().size()
                + nativeDeny.size();
        final String stdinPrompt = effectivePrompt;

        long startNanos = System.nanoTime();
        Process process = null;
        Path dshPatch = null;
        Path policyFile = null;
        ExecutorService ioPool = Executors.newVirtualThreadPerTaskExecutor();
        Future<?> stdinWriter = null;
        List<String> providerSecrets = List.of();
        try {
            if (!selection.dshConfig().isEmpty()) {
                dshPatch = Files.createTempFile("steam-dsh-", ".patch.yml");
                DshOverlay.write(dshPatch, selection.dshConfig());
                cmd.addAll(dshInsertAt, List.of("--patch", dshPatch.toString()));
            }
            if (policyToml != null) {
                policyFile = Files.createTempFile("steam-gemini-", ".policy.toml"); // owner-only, outside the worktree
                Files.writeString(policyFile, policyToml, StandardCharsets.UTF_8);
                cmd.addAll(denyInsertAt, List.of("--policy", policyFile.toString()));
            }
            boolean openAiSelected = false;
            if (scope == CredentialScope.OPENCODE) {
                int promptAt = cmd.indexOf(null);
                // End OpenCode's option parsing before substituting the literal prompt.
                if (promptAt >= 0 && !cmd.subList(1, promptAt).contains("--")) {
                    cmd.add(promptAt, "--");
                }
                normalizeOpenCodeShortOptions(cmd);
                // Steam does not add native policy flags to OpenCode. Validate all option
                // tokens rather than bypassing any span of the assembled argv.
                OpenCodeModel model = openCodeModel(cmd, configuredModel);
                if (model.error() != null) {
                    return configurationError(spec, phase, "Agent '" + spec.id() + "': " + model.error());
                }
                openAiSelected = model.passKey();
            }
            if (usesPromptArg) {
                cmd.replaceAll(arg -> arg == null ? stdinPrompt : arg);
            }
            ProcessBuilder pb = new ProcessBuilder(cmd);
            if (workingDirectory != null) {
                pb.directory(workingDirectory.toFile());
            }
            if (!extraBaseEnv.isEmpty()) {
                pb.environment().putAll(extraBaseEnv);
            }
            prepareEnvironment(pb.environment(), worker ? spec : null, spec, home, scope, openAiSelected);
            String ackSecret = taskInbox == null ? null : taskInbox.ackSecret();
            List<String> candidates = new ArrayList<>(scope.keys().stream().map(pb.environment()::get).toList());
            // Every credential-shaped value that survived scrubbing, including profile-injected ones.
            candidates.addAll(ChildEnvironment.secretValues(pb.environment()));
            candidates.add(ackSecret);
            List<String> secrets = candidates.stream()
                    .filter(value -> value != null && !value.isBlank())
                    .flatMap(value -> java.util.stream.Stream.of(value, stripAnsi(value)))
                    .filter(value -> !value.isBlank()).distinct().toList();
            providerSecrets = secrets;
            if (ackSecret != null && !ackSecret.isBlank()) {
                // Set last, after scrubbing and profile injection removed every reserved name.
                pb.environment().put(ChildEnvironment.INBOX_ACK_SECRET, ackSecret);
            }
            process = pb.start();
            final Process procRef = process;
            AtomicLong lastActivityNanos = stallTimeout == null || stallTimeout.isZero() || stallTimeout.isNegative()
                    ? null : new AtomicLong(System.nanoTime());

            stdinWriter = ioPool.submit(() -> {
                try (OutputStream os = procRef.getOutputStream()) {
                    if (!usesPromptArg && stdinPrompt != null) {
                        os.write(stdinPrompt.getBytes(StandardCharsets.UTF_8));
                        os.flush();
                    }
                } catch (Exception ignored) {
                }
            });

            // Captures are shared with the readers so lines already read stay available for
            // classification even if a join is interrupted or times out before EOF.
            StreamCapture stdoutCapture = new StreamCapture();
            StreamCapture stderrCapture = new StreamCapture();
            Future<String> stdoutReader = ioPool.submit(() ->
                    streamLines(procRef.getInputStream(), lastActivityNanos, stdoutCapture, secrets, line -> {
                        if (liveLineListener != null) {
                            liveLineListener.accept("[" + spec.id() + "] " + stripAnsi(line));
                        }
                    }));

            Future<String> stderrReader = ioPool.submit(() ->
                    streamLines(procRef.getErrorStream(), lastActivityNanos, stderrCapture, secrets, null));

            long timeoutMillis = timeout != null ? Math.max(1000L, timeout.toMillis()) : 300_000L;
            WaitOutcome outcome = waitForExit(process, timeoutMillis, stallTimeout, lastActivityNanos);
            boolean finished = outcome == WaitOutcome.EXITED;
            if (!finished) {
                killProcessTree(process);
                process.waitFor(3, TimeUnit.SECONDS);
            }

            // Readers run alongside the process, so the pipe cannot fill and deadlock waitFor.
            // Bound the join so a descendant that inherited a pipe cannot hang the caller forever.
            // After an interrupt the second join returns its capture at once instead of waiting.
            String safeOut = stripAnsi(awaitReader(stdoutReader, stdoutCapture, 15));
            String safeErr = stripAnsi(awaitReader(stderrReader, stderrCapture, 15));
            boolean interrupted = Thread.currentThread().isInterrupted();
            if (!finished && interrupted) {
                return cancelled(spec, phase, startNanos, "Interrupted");
            }
            if (outcome == WaitOutcome.STALLED) {
                safeErr += "Subprocess stalled (no output for " + stallTimeout.toMillis() + " ms)\n";
            }
            int exitCode = finished ? process.exitValue() : 124;
            long durationMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);

            FailureClassifier.Classification cls = FailureClassifier.classify(exitCode, safeOut, safeErr, !finished);
            // An interrupt during post-exit pipe drain cancels the run, except when the exited
            // process reported a cooldown-eligible provider error: that result is kept (with the
            // interrupt flag still set) so the caller can record the cooldown before stopping.
            if (interrupted && !cls.kind().isCooldownEligible()) {
                return cancelled(spec, phase, startNanos, "Interrupted");
            }
            if (phase == TaskPhase.REVIEW && exitCode == 0 && cls.kind() == FailureKind.NONE
                    && (stdoutCapture.wasMasked() || stderrCapture.wasMasked())) {
                return new ExecutionResult(spec.id(), spec.vendor(), phase, exitCode, "",
                        "Review output was discarded because the CLI echoed a provider credential. "
                                + "Disable credential logging in the reviewer CLI or select another reviewer, then retry.",
                        durationMs, FailureKind.REVIEW_OUTPUT_REDACTED, 0L, List.of());
            }
            boolean modelUnavailable = cls.kind() == FailureKind.MODEL_UNAVAILABLE;
            String publicOut = modelUnavailable ? "" : safeOut;
            String publicErr = modelUnavailable ? CredentialRedaction.mask(modelUnavailableMessage(spec, options), secrets)
                    : safeErr;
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
            if (e instanceof InterruptedException) {
                // Cancellation is not a provider outage: it must never enter failover or
                // write a cooldown for an agent that was interrupted before it could run.
                Thread.currentThread().interrupt();
                return cancelled(spec, phase, startNanos, "Interrupted");
            }
            long durationMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
            return new ExecutionResult(
                    spec.id(), spec.vendor(), phase, 126, "",
                    CredentialRedaction.mask(e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage(),
                            providerSecrets),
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
            if (policyFile != null) {
                try {
                    Files.deleteIfExists(policyFile);
                } catch (IOException e) {
                    policyFile.toFile().deleteOnExit();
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

    private static int firstOptionIndex(List<String> template) {
        // OpenCode V2 permits global options before `run`, but run-specific flags must follow it.
        int run = openCodeRunIndex(template, 0, template.size());
        if (run >= 0) return run + 1;
        return !template.isEmpty() && !template.getFirst().startsWith("-")
                && !PROMPT_TOKEN.equals(template.getFirst()) ? 1 : 0;
    }

    private static int openCodeRunIndex(List<String> argv, int start, int end) {
        for (int i = start; i < end; i++) {
            String arg = argv.get(i);
            if ("run".equals(arg)) return i;
            OpenCodeOption option = openCodeOption(arg);
            if ("--standalone".equals(arg) || ("--print-logs".equals(option.flag()) && option.isSwitch())) {
                continue;
            }
            if (!"--log-level".equals(option.flag())) return -1;
            if (option.inline() == null) {
                if (++i == end || !isUsableSeparatedValue(argv.get(i))) return -1;
            } else if (option.inline().isBlank()) {
                return -1;
            }
        }
        return -1;
    }

    /** Native deny-list tokens for CLIs that accept them inline (claude, agy). */
    static List<String> nativeDenyArguments(AgentSpec spec, String home, String xdgConfigHome) {
        List<String> commands = IsolationPolicy.effectiveDenyCommands(spec);
        List<String> tools = IsolationPolicy.effectiveDeniedTools(spec);
        switch (IsolationPolicy.key(spec)) {
            case "claude" -> {
                String token = IsolationPolicy.claudeDisallowedTools(commands, tools, xdgConfigHome);
                return token == null ? List.of() : List.of(token);
            }
            case "agy" -> {
                String json = IsolationPolicy.agySettingsJson(commands, tools, home, xdgConfigHome);
                return json == null ? List.of() : List.of("--settings", json);
            }
            default -> {
                return List.of();
            }
        }
    }

    static List<String> buildCommand(Path executable, List<String> template, List<String> providerTokens,
                                     List<String> denyTokens, String prompt) {
        return buildCommand(executable, template, List.of(), providerTokens, denyTokens, prompt);
    }

    /**
     * Assembles argv: executable, optional subcommand prefix, profile extra args, provider tokens, deny
     * tokens, template.
     */
    static List<String> buildCommand(Path executable, List<String> template, List<String> extraArgs,
                                     List<String> providerTokens, List<String> denyTokens, String prompt) {
        List<String> cmd = new ArrayList<>();
        cmd.add(executable.toString());
        int firstOption = firstOptionIndex(template);
        cmd.addAll(template.subList(0, firstOption));
        cmd.addAll(extraArgs);
        cmd.addAll(providerTokens);
        cmd.addAll(denyTokens);
        for (String arg : template.subList(firstOption, template.size())) {
            cmd.add(PROMPT_TOKEN.equals(arg) ? prompt : arg);
        }
        return cmd;
    }

    private record OpenCodeModel(boolean passKey, String error) {}

    /**
     * Static check of a saved OpenCode profile's argv, using the same parser as execution (default
     * model, no override). Returns an error message, or null when usable or not an OpenCode agent.
     */
    static String openCodeConfigurationError(AgentSpec spec, Path binary) {
        if (CredentialScope.resolve(spec, binary) != CredentialScope.OPENCODE) return null;
        try {
            ProviderArguments selection = ProviderArguments.forOptions(spec, ModelOptions.EMPTY);
            for (List<String> raw : List.of(spec.readOnlyArgs(), spec.writeArgs())) {
                // An unused template may be absent; a role override can still supply a run.
                if (raw == null || raw.isEmpty()) continue;
                List<String> template = ProviderArguments.forTemplate(spec, raw, ModelOptions.EMPTY);
                List<String> cmd = buildCommand(Path.of(spec.executable() == null ? "opencode" : spec.executable()),
                        template, expandExtraArgs(spec, System.getProperty("user.home")),
                        selection.tokens(), List.of(), null);
                int promptAt = cmd.indexOf(null);
                if (promptAt >= 0 && !cmd.subList(1, promptAt).contains("--")) {
                    cmd.add(promptAt, "--");
                }
                normalizeOpenCodeShortOptions(cmd);
                // Model-specific outcomes (missing, invalid or duplicate selectors) depend on the
                // default model or a role override, so even with an OpenAI selector only the
                // structure no override can repair is checked: prompt position, run delimiting,
                // option arity and unknown flags.
                String error = openCodeModel(cmd, null, false).error();
                if (error != null) return "Agent '" + spec.id() + "': " + error;
            }
        } catch (IllegalArgumentException e) {
            return "Agent '" + spec.id() + "': " + e.getMessage();
        }
        return null;
    }

    /**
     * OpenCode's parser rejects attached short values (-fvalue, -mvalue, -svalue). Split them into
     * the separated form before validation so the child receives valid argv.
     */
    static void normalizeOpenCodeShortOptions(List<String> cmd) {
        int end = cmd.indexOf(null);
        // Only managed (prompt-marked) invocations are canonicalized.
        if (end < 0) return;
        int run = openCodeRunIndex(cmd, 1, end);
        if (run < 0) return;
        for (int i = run + 1; i < end; i++) {
            String arg = cmd.get(i);
            // Stop at the separator, the first positional, or any option of unknown arity.
            if (!arg.startsWith("-") || "-".equals(arg) || "--".equals(arg)) return;
            if (arg.length() > 2 && arg.charAt(2) != '='
                    && (arg.charAt(1) == 'f' || arg.charAt(1) == 'm' || arg.charAt(1) == 's')) {
                cmd.set(i, arg.substring(0, 2));
                cmd.add(i + 1, arg.substring(2));
                end++;
                i++; // the split value is data
                continue;
            }
            OpenCodeOption option = openCodeOption(arg);
            String flag = option.flag();
            if (option.isRunSwitch()) continue;
            if ("--worktree".equals(flag) || "-w".equals(flag)) {
                if (option.inline() == null && i + 1 < end && isUsableSeparatedValue(cmd.get(i + 1))) i++;
                continue;
            }
            if (OPENCODE_RUN_VALUES.contains(flag) || isModelFlag(flag)) {
                if (option.inline() == null) {
                    if (i + 1 >= end) return;
                    i++; // the separated value is data, never an option to rewrite
                }
                continue;
            }
            return; // unknown option: its arity is unknown, so nothing after it is touched
        }
    }

    /** Validate the assembled argv with the literal prompt still represented by its null slot. */
    private static OpenCodeModel openCodeModel(List<String> cmd, String configuredModel) {
        return openCodeModel(cmd, configuredModel, true);
    }

    /**
     * With {@code detectOpenAi} false, an OpenAI selector is treated like any other model, so only
     * structural checks that do not depend on the selected model apply.
     */
    private static OpenCodeModel openCodeModel(List<String> cmd, String configuredModel, boolean detectOpenAi) {
        int promptAt = cmd.indexOf(null);
        boolean configuredOpenAi = hasOpenAiPrefix(configuredModel);
        boolean explicitOpenAi = configuredOpenAi || (detectOpenAi && hasOpenAiSelector(cmd, promptAt));
        boolean requireBoundary = promptAt >= 0;
        if (requireBoundary && promptAt != cmd.size() - 1) {
            boolean modelAfterPrompt = cmd.subList(promptAt + 1, cmd.size()).stream()
                    .anyMatch(arg -> arg != null && isModelFlag(openCodeOption(arg).flag()));
            return invalidOpenCodeModel(modelAfterPrompt
                    ? "move the OpenCode model selector before the prompt."
                    : "keep the OpenCode prompt last, after all run options such as --format=json.");
        }
        if (!requireBoundary && !explicitOpenAi) {
            return new OpenCodeModel(false, null);
        }
        int end = requireBoundary ? promptAt : cmd.size();
        int run = openCodeRunIndex(cmd, 1, end);
        if (run < 0) {
            return invalidOpenCodeModel(explicitOpenAi
                    ? "use the OpenCode run command for an explicit OpenAI model."
                    : "use the OpenCode run command to delimit the prompt.");
        }
        String model = null;
        boolean separator = false;
        for (int i = run + 1; i < end; i++) {
            String arg = cmd.get(i);
            if ("--".equals(arg) && (!explicitOpenAi || i == end - 1)) {
                separator = true;
                break;
            }
            // Fixed positional text does not affect the delimiter. The credential check remains stricter.
            if (!explicitOpenAi && (!arg.startsWith("-") || "-".equals(arg))) continue;
            OpenCodeOption option = openCodeOption(arg);
            String flag = option.flag();
            String inline = option.inline();
            if (option.isRunSwitch()) {
                continue;
            }
            // An optional worktree name is consumed only when it is a plain value, never a flag,
            // separator or placeholder.
            if ("--worktree".equals(flag) || "-w".equals(flag)) {
                if (inline != null) {
                    if (!inline.isBlank()) continue;
                } else {
                    if (i + 1 < end && isUsableSeparatedValue(cmd.get(i + 1))) i++;
                    continue;
                }
            }
            boolean modelFlag = isModelFlag(flag);
            if (!modelFlag && !OPENCODE_RUN_VALUES.contains(flag)) {
                return invalidOpenCodeModel(
                        "ambiguous OpenCode run arguments; use supported run flags followed by the prompt.");
            }
            String value = inline != null ? inline : ++i < end ? cmd.get(i) : "";
            // An equals-attached non-model value cannot be a separate flag.
            if (value.isBlank() || ((modelFlag || inline == null) && !isUsableSeparatedValue(value))) {
                return invalidOpenCodeModel("an OpenCode run option is missing a usable value.");
            }
            if (modelFlag) {
                if (model != null && explicitOpenAi) {
                    return invalidOpenCodeModel(
                            "duplicate OpenCode model selectors; keep exactly one -m or --model.");
                }
                model = value;
            }
        }
        if (requireBoundary && !separator) {
            return invalidOpenCodeModel("separate the OpenCode prompt from run flags with --.");
        }
        if (!explicitOpenAi) {
            return new OpenCodeModel(false, null);
        }
        if (configuredOpenAi && !configuredModel.strip().equals(model)) {
            return invalidOpenCodeModel("the configured OpenAI model is missing from OpenCode argv; "
                    + "set modelFlag to -m or --model, or correct the fixed model selector.");
        }
        boolean passKey = model != null && OPENAI_MODEL.matcher(model).matches();
        if (!passKey) {
            return invalidOpenCodeModel("use one explicit -m or --model with a valid openai/<model> value.");
        }
        return new OpenCodeModel(passKey, null);
    }

    // This loose scan only detects configuration intent; it never authorizes credential passthrough.
    private static boolean hasOpenAiSelector(List<String> cmd, int promptAt) {
        boolean positional = false;
        for (int i = 1; i < cmd.size(); i++) {
            String arg = cmd.get(i);
            if (arg == null) continue;
            if ("--".equals(arg)) positional = true;
            if (positional && (promptAt < 0 || i < promptAt)) continue;
            OpenCodeOption option = openCodeOption(arg);
            if (isModelFlag(option.flag())) {
                String value = option.inline() != null ? option.inline()
                        : (i + 1 < cmd.size() ? cmd.get(i + 1) : null);
                if (hasOpenAiPrefix(value)) return true;
            }
        }
        return false;
    }

    private record OpenCodeOption(String flag, String inline) {
        boolean isSwitch() {
            return inline == null || "true".equals(inline) || "false".equals(inline);
        }

        /** A known run switch; --standalone is accepted only bare, matching the pre-run handling. */
        boolean isRunSwitch() {
            if (!OPENCODE_RUN_SWITCHES.contains(flag)) return false;
            return "--standalone".equals(flag) ? inline == null : isSwitch();
        }
    }

    private static OpenCodeOption openCodeOption(String arg) {
        if (arg.startsWith("-m") && arg.length() > 2 && arg.charAt(2) != '=') {
            return new OpenCodeOption("-m", arg.substring(2));
        }
        int equals = arg.indexOf('=');
        return equals < 0 ? new OpenCodeOption(arg, null)
                : new OpenCodeOption(arg.substring(0, equals), arg.substring(equals + 1));
    }

    private static boolean isUsableSeparatedValue(String value) {
        return !value.isBlank() && !value.startsWith("-") && !PROMPT_TOKEN.equals(value);
    }

    private static boolean isModelFlag(String flag) {
        return "-m".equals(flag) || "--model".equals(flag);
    }

    private static boolean hasOpenAiPrefix(String model) {
        return model != null && model.strip().startsWith("openai/");
    }

    private static OpenCodeModel invalidOpenCodeModel(String reason) {
        return new OpenCodeModel(false, reason);
    }

    private static ExecutionResult configurationError(AgentSpec spec, TaskPhase phase, String message) {
        return new ExecutionResult(spec.id(), spec.vendor(), phase, 2, "", message, 0L,
                FailureKind.CONFIGURATION_ERROR, 0L, List.of());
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
        prepareEnvironment(env, null);
    }

    static void prepareEnvironment(Map<String, String> env, AgentSpec workerSpec) {
        prepareEnvironment(env, workerSpec, null, System.getProperty("user.home"));
    }

    private static final List<String> CLAUDE_PARENT_AUTH_MARKERS = List.of(
            "ANTHROPIC_API_KEY", "ANTHROPIC_AUTH_TOKEN", "CLAUDE_CODE_OAUTH_TOKEN", "CLAUDECODE",
            "CLAUDE_CODE_SESSION_ID");

    /** Expands a leading {@code ~/} (or a bare {@code ~}) to {@code home}; other text is unchanged. */
    static String expandHome(String value, String home) {
        if (value == null || home == null || home.isBlank()) {
            return value;
        }
        if (value.equals("~")) {
            return home;
        }
        if (value.startsWith("~/")) {
            return (home.endsWith("/") ? home.substring(0, home.length() - 1) : home) + value.substring(1);
        }
        return value;
    }

    static List<String> expandExtraArgs(AgentSpec spec, String home) {
        List<String> out = new ArrayList<>();
        for (String arg : spec.extraArgs()) {
            out.add(expandHome(arg, home));
        }
        return out;
    }

    /**
     * {@code workerSpec} non-null applies worker-mode credential scrubbing for that agent;
     * {@code profileSpec} non-null applies its per-profile {@code env} after scrubbing.
     * Only provider mode flags from the profile affect generic worker scrubbing. Neither path can
     * re-introduce {@code DEEPSEEK_API_KEY}.
     */
    static void prepareEnvironment(Map<String, String> env, AgentSpec workerSpec, AgentSpec profileSpec,
                                   String home) {
        AgentSpec spec = profileSpec == null ? workerSpec : profileSpec;
        prepareEnvironment(env, workerSpec, profileSpec, home, CredentialScope.resolve(spec, null), false);
    }

    static void prepareEnvironment(Map<String, String> env, AgentSpec workerSpec, AgentSpec profileSpec,
                                   String home, CredentialScope scope, boolean openAiSelected) {
        env.put("GIT_TERMINAL_PROMPT", "0");
        env.put("NO_COLOR", "1");
        // The fixed provider scrub below supersedes the generic worker pass list for scoped CLIs.
        if (workerSpec == null || scope != CredentialScope.UNSCOPED) {
            ChildEnvironment.scrub(env);
        } else {
            IsolationPolicy.scrubWorkerEnvironment(workerSpec, env,
                    IsolationPolicy.withProfileProviderMode(profileSpec, env));
        }
        env.remove("CLAUDECODE"); // Prevent nested Claude Code refusal when steam is invoked inside Claude Code
        String extraPath = AgentRegistry.defaultSearchDirs().stream()
                .map(Path::toString)
                .collect(Collectors.joining(File.pathSeparator));
        env.put("PATH", extraPath);
        if (profileSpec != null && !profileSpec.env().isEmpty()) {
            boolean switchesClaudeProfile = profileSpec.env().keySet().stream()
                    .anyMatch(k -> k.equalsIgnoreCase("CLAUDE_CONFIG_DIR"));
            if (switchesClaudeProfile) {
                // The target profile must use its own login, not credentials inherited from the parent.
                env.keySet().removeIf(k -> CLAUDE_PARENT_AUTH_MARKERS.stream().anyMatch(k::equalsIgnoreCase));
            }
            for (Map.Entry<String, String> e : profileSpec.env().entrySet()) {
                if (ChildEnvironment.isReserved(e.getKey())) {
                    // Profiles cannot supply or spoof the intake key or Steam's inbox credentials.
                    continue;
                }
                if ("PATH".equalsIgnoreCase(e.getKey())) {
                    List<String> dirs = absolutePathEntries(e.getValue(), home);
                    if (!dirs.isEmpty()) {
                        String joined = String.join(File.pathSeparator, dirs);
                        env.keySet().removeIf(k -> k.equalsIgnoreCase("PATH"));
                        env.put("PATH", extraPath.isEmpty() ? joined : joined + File.pathSeparator + extraPath);
                    }
                    continue;
                }
                env.keySet().removeIf(k -> k.equalsIgnoreCase(e.getKey()));
                env.put(e.getKey(), expandHome(e.getValue(), home));
            }
        }
        // Unconditional: no pass-through rule, envScrub=OFF or profile entry keeps a reserved name.
        env.keySet().removeIf(ChildEnvironment::isReserved);
        AgentSpec spec = profileSpec == null ? workerSpec : profileSpec;
        if (scope != CredentialScope.UNSCOPED) {
            List<String> allowed = scope == CredentialScope.OPENCODE && !openAiSelected ? List.of() : scope.keys();
            if (spec.passEnv() != null) {
                allowed = allowed.stream().filter(name -> spec.passEnv().stream()
                        .anyMatch(rule -> ChildEnvironment.matches(rule, name))).toList();
            }
            IsolationPolicy.scrubScopedCredentials(env, allowed);
        }
    }

    /**
     * Absolute, de-duplicated entries of a profile {@code PATH}. Blank, relative and malformed
     * entries are dropped so a profile cannot put the worker's working directory on the search path.
     */
    static List<String> absolutePathEntries(String value, String home) {
        if (value == null || value.isBlank()) {
            return List.of();
        }
        java.util.LinkedHashSet<String> dirs = new java.util.LinkedHashSet<>();
        for (String segment : value.split(Pattern.quote(File.pathSeparator), -1)) {
            String entry = expandHome(segment.trim(), home);
            if (entry == null || entry.isBlank()) {
                continue;
            }
            try {
                if (Path.of(entry).isAbsolute()) {
                    dirs.add(entry);
                }
            } catch (java.nio.file.InvalidPathException ignored) {
                // Malformed entries are dropped.
            }
        }
        return List.copyOf(dirs);
    }

    private enum WaitOutcome { EXITED, TIMEOUT, STALLED }

    private static WaitOutcome waitForExit(Process process, long timeoutMillis, Duration stallTimeout,
                                          AtomicLong lastActivityNanos) throws InterruptedException {
        if (lastActivityNanos == null) {
            return process.waitFor(timeoutMillis, TimeUnit.MILLISECONDS) ? WaitOutcome.EXITED : WaitOutcome.TIMEOUT;
        }
        long startedWaiting = System.nanoTime();
        long hardLimit = TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
        long stallLimit = stallTimeout.compareTo(Duration.ofNanos(Long.MAX_VALUE)) >= 0
                ? Long.MAX_VALUE : stallTimeout.toNanos();
        while (process.isAlive()) {
            long now = System.nanoTime();
            long hardRemaining = hardLimit - (now - startedWaiting);
            if (hardRemaining <= 0) return WaitOutcome.TIMEOUT;
            long idleRemaining = stallLimit - Math.max(0, now - lastActivityNanos.get());
            if (idleRemaining <= 0) return WaitOutcome.STALLED;
            if (process.waitFor(Math.min(hardRemaining, idleRemaining), TimeUnit.NANOSECONDS)) {
                return WaitOutcome.EXITED;
            }
        }
        return WaitOutcome.EXITED;
    }

    /** Lines read so far from one subprocess stream, shared by its reader task and the joining caller. */
    static final class StreamCapture {
        private final StringBuilder text = new StringBuilder();
        private boolean masked;

        synchronized void appendLine(String line) {
            appendLine(line, false);
        }

        synchronized void appendLine(String line, boolean maskedLine) {
            text.append(line).append('\n');
            masked |= maskedLine;
        }

        synchronized boolean wasMasked() {
            return masked;
        }

        synchronized String snapshot() {
            return text.toString();
        }
    }

    private static String streamLines(InputStream in, AtomicLong lastActivityNanos, StreamCapture capture,
                                      List<String> providerSecrets, Consumer<String> listener) {
        // Count bytes as they arrive, even when a provider streams tokens without a newline.
        InputStream source = lastActivityNanos == null ? in : new FilterInputStream(in) {
            @Override
            public int read(byte[] bytes, int offset, int length) throws IOException {
                int count = in.read(bytes, offset, length);
                if (count > 0) lastActivityNanos.accumulateAndGet(System.nanoTime(), Math::max);
                return count;
            }
        };
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(source, StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (providerSecrets.isEmpty()) {
                    capture.appendLine(line);
                } else {
                    var redacted = CredentialRedaction.redact(stripAnsi(line), providerSecrets);
                    line = redacted.text();
                    capture.appendLine(line, redacted.masked());
                }
                if (listener != null) {
                    listener.accept(line);
                }
            }
        } catch (Exception ignored) {
        }
        return capture.snapshot();
    }

    /**
     * Joins a reader for at most {@code seconds}. If the join is interrupted, times out or fails,
     * the reader is cancelled and the lines it has captured so far are returned, so diagnostics
     * already read (for example a provider rate-limit message) survive a pending EOF.
     */
    static String awaitReader(Future<String> future, StreamCapture capture, int seconds) {
        if (future == null) {
            return capture == null ? "" : capture.snapshot();
        }
        try {
            String value = future.get(seconds, TimeUnit.SECONDS);
            return value == null ? "" : value;
        } catch (Exception e) {
            if (e instanceof InterruptedException) {
                // Future.get clears the flag; restore it so the caller still sees the cancellation.
                Thread.currentThread().interrupt();
            }
            future.cancel(true);
            return capture == null ? "" : capture.snapshot();
        }
    }

    /** Result for a caller-driven cancellation; never failover- or cooldown-eligible. */
    private static ExecutionResult cancelled(AgentSpec spec, TaskPhase phase, long startNanos, String message) {
        return new ExecutionResult(
                spec.id(), spec.vendor(), phase, 130, "", message,
                TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos),
                FailureKind.CANCELLED, 0L, List.of()
        );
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

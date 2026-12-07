package io.speedle.steam.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.speedle.steam.model.AgentHealth;
import io.speedle.steam.model.AgentSpec;
import io.speedle.steam.util.ChildEnvironment;
import io.speedle.steam.model.CooldownEntry;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/**
 * Discovers installed LLM CLIs across PATH and standard user/Homebrew locations,
 * merges optional user agent configs, and probes versions concurrently via Virtual Threads.
 */
public final class AgentRegistry {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final Map<String, AgentSpec> specsById;
    private final CooldownStore cooldownStore;
    private final List<Path> searchDirs;
    private final Set<String> explicitSelectionRequired;

    public AgentRegistry(CooldownStore cooldownStore, Path workspaceDir) {
        this(cooldownStore, workspaceDir, TeamConfigStore.defaultConfigHome());
    }

    AgentRegistry(CooldownStore cooldownStore, Path workspaceDir, Path configHome) {
        this(cooldownStore, loadMergedSpecs(workspaceDir, configHome), defaultSearchDirs());
    }

    public AgentRegistry(
            CooldownStore cooldownStore,
            List<AgentSpec> specs,
            List<Path> searchDirs
    ) {
        this.cooldownStore = cooldownStore;
        this.specsById = new LinkedHashMap<>();
        for (AgentSpec spec : specs) {
            this.specsById.put(spec.id(), spec);
        }
        this.searchDirs = List.copyOf(searchDirs);
        this.explicitSelectionRequired = Set.of();
    }

    private AgentRegistry(AgentRegistry registry, Set<String> explicitSelectionRequired) {
        this.specsById = registry.specsById;
        this.cooldownStore = registry.cooldownStore;
        this.searchDirs = registry.searchDirs;
        this.explicitSelectionRequired = Set.copyOf(explicitSelectionRequired);
    }

    public List<AgentSpec> allSpecs() {
        return List.copyOf(specsById.values());
    }

    AgentRegistry requiringExplicitSelection(Set<String> ids) {
        return ids.equals(explicitSelectionRequired) ? this : new AgentRegistry(this, ids);
    }

    public boolean requiresExplicitSelection(String id) {
        return explicitSelectionRequired.contains(id);
    }

    public Optional<AgentSpec> findSpec(String idOrAlias) {
        if (idOrAlias == null || idOrAlias.isBlank()) {
            return Optional.empty();
        }
        return Optional.ofNullable(specsById.get(canonicalId(idOrAlias.trim().toLowerCase(Locale.ROOT))));
    }

    private static String canonicalId(String normalized) {
        return switch (normalized) {
            case "kiro-cli" -> "kiro";
            case "claude-code" -> "claude";
            case "cursor-cli", "cursor-agent" -> "cursor";
            case "grok-build" -> "grok";
            default -> normalized;
        };
    }

    public Optional<Path> resolveExecutable(AgentSpec spec) {
        String exe = spec.executable();
        if (exe == null || exe.isBlank()) {
            return Optional.empty();
        }
        Path candidate = Path.of(exe);
        if (candidate.isAbsolute()) {
            return isRunnable(candidate) ? Optional.of(candidate) : Optional.empty();
        }
        for (Path dir : searchDirs) {
            Path resolved = dir.resolve(exe);
            if (isRunnable(resolved)) {
                return Optional.of(resolved);
            }
        }
        return Optional.empty();
    }

    /**
     * Fast snapshot without invoking `--version` subprocesses (used during hot routing).
     */
    public List<AgentHealth> inspectFast() {
        long now = Instant.now().getEpochSecond();
        List<AgentHealth> out = new ArrayList<>();
        for (AgentSpec spec : specsById.values()) {
            Optional<Path> path = resolveExecutable(spec);
            CooldownEntry cd = cooldownStore.activeFor(spec.id(), now).orElse(null);
            out.add(new AgentHealth(
                    spec,
                    path.map(Path::toString).orElse(null),
                    "",
                    path.isPresent(),
                    cd
            ));
        }
        return out;
    }

    /**
     * Full diagnostic snapshot probing `--version` concurrently across Virtual Threads.
     */
    public List<AgentHealth> inspectWithVersions() {
        long now = Instant.now().getEpochSecond();
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Callable<AgentHealth>> tasks = new ArrayList<>();
            for (AgentSpec spec : specsById.values()) {
                tasks.add(() -> {
                    Optional<Path> path = resolveExecutable(spec);
                    CooldownEntry cd = cooldownStore.activeFor(spec.id(), now).orElse(null);
                    String version = path.map(p -> probeVersion(p, spec, Map.of())).orElse("");
                    return new AgentHealth(
                            spec,
                            path.map(Path::toString).orElse(null),
                            version,
                            path.isPresent(),
                            cd
                    );
                });
            }
            List<Future<AgentHealth>> futures = executor.invokeAll(tasks);
            List<AgentHealth> result = new ArrayList<>(futures.size());
            for (Future<AgentHealth> f : futures) {
                result.add(f.get());
            }
            return result;
        } catch (Exception e) {
            return inspectFast();
        }
    }

    // Extra environment is a test seam for exercising the probe with synthetic credentials.
    static String probeVersion(Path binary, AgentSpec spec, Map<String, String> extraBaseEnv) {
        var scope = IsolationPolicy.CredentialScope.resolve(spec, binary);
        if (scope == IsolationPolicy.CredentialScope.MISMATCH) {
            return IsolationPolicy.CredentialScope.mismatchMessage(spec, binary);
        }
        List<String> cmd = new ArrayList<>();
        cmd.add(binary.toString());
        List<String> versionArgs = spec.versionArgs();
        cmd.addAll(versionArgs.isEmpty() ? List.of("--version") : versionArgs);
        Process p = null;
        ExecutorService io = Executors.newVirtualThreadPerTaskExecutor();
        try {
            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.environment().putAll(extraBaseEnv);
            if (scope != IsolationPolicy.CredentialScope.UNSCOPED) {
                IsolationPolicy.scrubScopedCredentials(pb.environment(), List.of());
            } else {
                ChildEnvironment.scrub(pb);
            }
            pb.redirectErrorStream(true);
            p = pb.start();
            p.getOutputStream().close();
            Process proc = p;
            Future<String> outF = io.submit(() -> readFully(proc.getInputStream()));
            boolean finished = proc.waitFor(4, TimeUnit.SECONDS);
            if (!finished) {
                proc.destroyForcibly();
                proc.waitFor(1, TimeUnit.SECONDS);
                return "installed (version probe timed out)";
            }
            String out = awaitQuiet(outF).trim();
            for (String line : out.split("\\R")) {
                String clean = line.trim();
                if (!clean.isEmpty() && !clean.startsWith("WARNING:")) {
                    return clean.length() > 80 ? clean.substring(0, 77) + "..." : clean;
                }
            }
            return "installed";
        } catch (Exception e) {
            return "installed";
        } finally {
            if (p != null && p.isAlive()) {
                p.destroyForcibly();
            }
            io.shutdownNow();
            try {
                io.awaitTermination(1, TimeUnit.SECONDS);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private static String readFully(InputStream in) {
        try {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            return "";
        }
    }

    private static String awaitQuiet(Future<String> future) {
        try {
            String value = future.get(2, TimeUnit.SECONDS);
            return value == null ? "" : value;
        } catch (Exception e) {
            future.cancel(true);
            return "";
        }
    }

    private static boolean isRunnable(Path p) {
        return Files.isRegularFile(p) && Files.isExecutable(p);
    }

    public static List<Path> defaultSearchDirs() {
        Set<Path> dirs = new LinkedHashSet<>();
        String home = System.getProperty("user.home", "");
        if (!home.isBlank()) {
            dirs.add(Path.of(home, ".local", "bin"));
            dirs.add(Path.of(home, "bin"));
        }
        dirs.add(Path.of("/opt/homebrew/bin"));
        dirs.add(Path.of("/usr/local/bin"));
        String pathEnv = System.getenv("PATH");
        if (pathEnv != null && !pathEnv.isBlank()) {
            for (String entry : pathEnv.split(File.pathSeparator)) {
                if (!entry.isBlank()) {
                    dirs.add(Path.of(entry.trim()));
                }
            }
        }
        dirs.add(Path.of("/usr/bin"));
        dirs.add(Path.of("/bin"));
        // Fallback location for the Cursor desktop app's bundled CLI (after PATH entries).
        dirs.add(Path.of("/Applications/Cursor.app/Contents/Resources/app/bin"));
        return List.copyOf(dirs);
    }

    private static List<AgentSpec> loadMergedSpecs(Path workspaceDir, Path configHome) {
        Map<String, AgentSpec> merged = new LinkedHashMap<>();
        for (AgentSpec spec : BuiltInAgents.defaults()) {
            merged.put(spec.id(), spec);
        }
        Path userCfg = configHome.resolve("steam").resolve("agents.json");
        mergeFromFile(merged, userCfg, false);
        if (workspaceDir != null) {
            mergeFromFile(merged, workspaceDir.resolve(".steam").resolve("agents.json"), true);
        }
        return List.copyOf(merged.values());
    }

    /**
     * A project file ships with the repository a worker will run in, so it may add deny rules
     * but cannot relax isolation or redefine or introduce an agent (executable, argv templates,
     * strengths stay as defined above; only extra deny rules are merged): {@code envScrub}, {@code passEnv} and empty deny lists are
     * ignored there. Use the user-level file or {@code STEAM_PASS_ENV} for those.
     */
    static void mergeFromFile(Map<String, AgentSpec> target, Path file, boolean projectLevel) {
        if (!Files.isRegularFile(file)) {
            return;
        }
        try {
            JsonNode root = MAPPER.readTree(file.toFile());
            if (root == null || !root.isArray()) {
                return;
            }
            int index = -1;
            for (JsonNode node : root) {
                index++;
                AgentSpec spec;
                try {
                    JsonNode bind = node;
                    if (projectLevel && node.isObject()) {
                        com.fasterxml.jackson.databind.node.ObjectNode copy =
                                ((com.fasterxml.jackson.databind.node.ObjectNode) node).deepCopy();
                        copy.remove(java.util.List.of("env", "extraArgs", "passEnv", "envScrub"));
                        bind = copy;
                    }
                    spec = MAPPER.treeToValue(bind, AgentSpec.class);
                } catch (Exception e) {
                    System.err.println("steam: ignoring invalid entry " + index + " in " + file);
                    continue;
                }
                if (spec == null || spec.id() == null || spec.id().isBlank()) {
                    continue;
                }
                String key = canonicalId(spec.id().trim().toLowerCase());
                if (projectLevel) {
                    // Repository content may only tighten known agents; it cannot define new ones.
                    AgentSpec existing = target.get(key);
                    if (existing != null) {
                        target.put(key, existing.withAddedDenials(spec.deniedTools(), spec.denyCommands()));
                    } else {
                        System.err.println("steam: ignoring unknown agent id in " + file
                                + " (entry " + index + "); define custom agents in the user-level agents.json");
                    }
                    continue;
                }
                if (spec.passEnv() == null && BuiltInAgents.passEnvFor(key) != null) {
                    // An override keeps the built-in's own auth variables unless it sets passEnv.
                    spec = spec.withPassEnv(BuiltInAgents.passEnvFor(key));
                }
                if (!key.equals(spec.id())) {
                    spec = spec.withId(key);
                }
                target.put(key, spec);
            }
        } catch (IOException ignored) {
        }
    }
}

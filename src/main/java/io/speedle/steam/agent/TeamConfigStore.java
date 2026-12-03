package io.speedle.steam.agent;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import io.speedle.steam.model.AgentSpec;
import io.speedle.steam.model.ModelOptions;
import io.speedle.steam.model.TeamConfig;
import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Loads and stores Coordinator-Worker team settings.
 *
 * <p>Precedence for {@link #loadEffective}: CLI flags override {@code <workspace>/.steam/team.json},
 * which overrides {@code $XDG_CONFIG_HOME/steam/team.json}, which overrides
 * {@link TeamConfig#autoDefaults()}. Per-role {@link ModelOptions} maps merge field-by-field per
 * canonical agent id: global &lt; project &lt; CLI overrides.
 */
public final class TeamConfigStore {
    private static final ObjectMapper MAPPER = new ObjectMapper()
            .enable(SerializationFeature.INDENT_OUTPUT)
            .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION);

    private final Path configHome;
    private final Map<String, String> parentEnv;

    public TeamConfigStore() {
        this(defaultConfigHome());
    }

    public TeamConfigStore(Path configHome) {
        this(configHome, System.getenv());
    }

    TeamConfigStore(Path configHome, Map<String, String> parentEnv) {
        this.configHome = configHome == null ? defaultConfigHome() : configHome;
        this.parentEnv = parentEnv;
    }

    public static Path defaultConfigHome() {
        String xdg = System.getenv("XDG_CONFIG_HOME");
        if (xdg != null && !xdg.isBlank()) {
            return Path.of(xdg);
        }
        return Path.of(System.getProperty("user.home", ""), ".config");
    }

    public Path globalFile() {
        return configHome.resolve("steam").resolve("team.json");
    }

    public Path projectFile(Path workspace) {
        return workspace.resolve(".steam").resolve("team.json");
    }

    public Optional<TeamConfig> loadGlobal() {
        return Optional.ofNullable(readStrict(globalFile()));
    }

    public Optional<TeamConfig> loadProject(Path workspace) {
        return workspace == null ? Optional.empty() : Optional.ofNullable(readStrict(projectFile(workspace)));
    }

    /**
     * Returns the config a project-level edit should start from. An existing project file wins as a
     * unit. Otherwise the user-level roster and concurrency settings (coordinator, backups, workers,
     * maxParallelWorkers, workerLimits) seed the new project file so an edit to one field does not
     * reset the inherited roster or limits. Model options are never copied from the user level;
     * they keep inheriting at load time.
     */
    public TeamConfig loadProjectEditBase(Path workspace) {
        TeamConfig project = loadProject(workspace).orElse(null);
        if (project != null) {
            return project;
        }
        TeamConfig global = loadGlobal().orElse(null);
        if (global == null) {
            return TeamConfig.autoDefaults();
        }
        return new TeamConfig(global.coordinator(), global.backupCoordinators(), global.workers(),
                global.maxParallelWorkers(), Map.of(), Map.of(), global.workerLimits());
    }

    public TeamConfig loadEffective(
            Path workspace,
            String cliCoordinator,
            List<String> cliWorkers,
            Integer cliMaxParallel
    ) {
        return loadEffective(workspace, cliCoordinator, cliWorkers, cliMaxParallel, null, null, null);
    }

    public TeamConfig loadEffective(
            Path workspace,
            String cliCoordinator,
            List<String> cliWorkers,
            Integer cliMaxParallel,
            Map<String, ModelOptions> coordinatorOverrides,
            Map<String, ModelOptions> workerOverrides,
            AgentRegistry registry
    ) {
        return loadForRouting(workspace, cliCoordinator, cliWorkers, cliMaxParallel, coordinatorOverrides,
                workerOverrides, registry, Set.of()).config();
    }

    public record EffectiveTeam(TeamConfig config, AgentRegistry registry) {}

    /** Resolves the roster and marks profiles that require explicit selection to route. */
    public EffectiveTeam loadForRouting(
            Path workspace,
            String cliCoordinator,
            List<String> cliWorkers,
            Integer cliMaxParallel,
            Map<String, ModelOptions> coordinatorOverrides,
            Map<String, ModelOptions> workerOverrides,
            AgentRegistry registry,
            Set<String> otherCliSelections
    ) {
        AgentRegistry reg = registry != null ? registry : new AgentRegistry(
                new CooldownStore(configHome.resolve("steam/cooldowns.json")), workspace, configHome);
        Path globalPath = globalFile();
        TeamConfig global = readStrict(globalPath);
        TeamConfig project = workspace == null ? null : readStrict(projectFile(workspace));
        Map<String, ModelOptions> coordOpts = Map.of();
        Map<String, ModelOptions> workerOpts = Map.of();
        Map<String, Integer> limits = Map.of();
        if (global != null) {
            limits = canonicalizeLimits(reg, global.workerLimits(), globalPath + " workerLimits");
            coordOpts = canonicalizeLayer(reg, global.coordinatorOptions(), globalPath + " coordinatorOptions");
            workerOpts = canonicalizeLayer(reg, global.workerOptions(), globalPath + " workerOptions");
        }
        if (project != null) {
            Path projectPath = projectFile(workspace);
            limits = mergeLimits(limits,
                    canonicalizeLimits(reg, project.workerLimits(), projectPath + " workerLimits"));
            coordOpts = mergeCanonical(coordOpts,
                    canonicalizeLayer(reg, project.coordinatorOptions(), projectPath + " coordinatorOptions"));
            workerOpts = mergeCanonical(workerOpts,
                    canonicalizeLayer(reg, project.workerOptions(), projectPath + " workerOptions"));
        }
        coordOpts = mergeCanonical(coordOpts,
                canonicalizeLayer(reg, coordinatorOverrides, "CLI coordinatorOptions"));
        workerOpts = mergeCanonical(workerOpts,
                canonicalizeLayer(reg, workerOverrides, "CLI workerOptions"));

        validateOptions(reg, coordOpts, "effective coordinatorOptions");
        validateOptions(reg, workerOpts, "effective workerOptions");

        TeamConfig user = global == null ? TeamConfig.autoDefaults() : global;
        TeamConfig base = project == null ? user : project;
        boolean overrideWorkers = cliWorkers != null && !cliWorkers.isEmpty();
        boolean autoWorkers = overrideWorkers && cliWorkers.stream()
                .filter(TeamConfigStore::hasText)
                .anyMatch(id -> "auto".equalsIgnoreCase(id.trim()));
        List<String> selectedWorkers = overrideWorkers && !autoWorkers ? cliWorkers : List.of();
        List<String> trustedSelections = new ArrayList<>(otherCliSelections);
        trustedSelections.add(cliCoordinator);
        trustedSelections.addAll(selectedWorkers);
        trustedSelections.add(user.coordinator());
        trustedSelections.addAll(user.backupCoordinators());
        trustedSelections.addAll(user.workers());
        Set<String> trustedIds = new LinkedHashSet<>();
        for (String id : trustedSelections) {
            if (hasText(id) && !"auto".equalsIgnoreCase(id.trim())) {
                reg.findSpec(id).ifPresent(spec -> trustedIds.add(spec.id()));
            }
        }
        Set<String> explicitSelectionRequired = new LinkedHashSet<>();
        for (AgentSpec spec : reg.allSpecs()) {
            if (!trustedIds.contains(spec.id()) && IsolationPolicy.broadensWorkerCredentials(spec, parentEnv)) {
                explicitSelectionRequired.add(spec.id());
            }
        }

        Set<String> rejected = new LinkedHashSet<>();
        List<String> workers = overrideWorkers ? selectedWorkers : base.workers().stream()
                .filter(id -> !rejectProjectSelection(reg, explicitSelectionRequired, rejected, id)).toList();
        if (!overrideWorkers && !base.workers().isEmpty() && workers.isEmpty()) {
            workers = user.workers();
        }
        String coordinator = hasText(cliCoordinator) ? cliCoordinator : base.coordinator();
        if (rejectProjectSelection(reg, explicitSelectionRequired, rejected, coordinator)) {
            coordinator = user.coordinator();
        }
        List<String> backups = base.backupCoordinators().stream()
                .filter(id -> !rejectProjectSelection(reg, explicitSelectionRequired, rejected, id)).toList();
        for (String id : rejected) {
            System.err.println("steam: ignoring project team selection '" + id
                    + "' because its profile widens worker credential passthrough. Select it in the user team config, on the command line, or in the REPL.");
        }
        int maxParallel = (cliMaxParallel != null && cliMaxParallel > 0)
                ? cliMaxParallel
                : base.maxParallelWorkers();

        TeamConfig config = new TeamConfig(
                canonicalizeId(reg, coordinator),
                backups.stream().map(id -> canonicalizeId(reg, id)).toList(),
                workers.stream().map(id -> canonicalizeId(reg, id)).toList(),
                maxParallel, coordOpts, workerOpts, limits);
        return new EffectiveTeam(config, reg.requiringExplicitSelection(explicitSelectionRequired));
    }

    private static String canonicalizeId(AgentRegistry reg, String id) {
        return reg.findSpec(id).map(AgentSpec::id).orElse(id);
    }

    private static boolean rejectProjectSelection(AgentRegistry registry, Set<String> excluded,
                                                  Set<String> rejected, String id) {
        String canonical = registry.findSpec(id).map(AgentSpec::id).orElse(null);
        if (!excluded.contains(canonical)) {
            return false;
        }
        rejected.add(canonical);
        return true;
    }

    /**
     * Canonicalizes per-worker concurrency caps: known agent ids only, values must be at least 1.
     */
    public static Map<String, Integer> canonicalizeLimits(
            AgentRegistry registry,
            Map<String, Integer> raw,
            String context
    ) {
        if (raw == null || raw.isEmpty()) {
            return Map.of();
        }
        Map<String, Integer> out = new LinkedHashMap<>();
        for (Map.Entry<String, Integer> entry : raw.entrySet()) {
            String rawKey = entry.getKey();
            if (!hasText(rawKey) || "auto".equalsIgnoreCase(rawKey.trim())) {
                throw new IllegalArgumentException(context + ": invalid agent id '" + rawKey + "'");
            }
            AgentSpec spec = registry.findSpec(rawKey.trim())
                    .orElseThrow(() -> new IllegalArgumentException(
                            context + ": unknown agent id '" + rawKey.trim() + "'"));
            Integer value = entry.getValue();
            if (value == null || value < 1) {
                throw new IllegalArgumentException(
                        context + ": limit for agent '" + spec.id() + "' must be a positive integer (>= 1)");
            }
            if (out.putIfAbsent(spec.id().toLowerCase(Locale.ROOT), value) != null) {
                throw new IllegalArgumentException(
                        context + ": duplicate/conflicting agent entries resolve to '" + spec.id() + "'");
            }
        }
        return out.isEmpty() ? Map.of() : Collections.unmodifiableMap(out);
    }

    /** Overlays {@code upper} per-worker caps onto {@code lower}. */
    public static Map<String, Integer> mergeLimits(Map<String, Integer> lower, Map<String, Integer> upper) {
        if (lower == null || lower.isEmpty()) {
            return upper == null ? Map.of() : upper;
        }
        if (upper == null || upper.isEmpty()) {
            return lower;
        }
        Map<String, Integer> merged = new LinkedHashMap<>(lower);
        merged.putAll(upper);
        return Collections.unmodifiableMap(merged);
    }

    /**
     * Looks up the cap for one worker by canonical id. Limit keys are stored as lower-cased canonical
     * agent ids, so a profile id with upper-case letters or an alias still finds its cap.
     */
    public static Integer workerLimitFor(AgentRegistry registry, Map<String, Integer> limits, String agentId) {
        if (limits == null || limits.isEmpty() || !hasText(agentId)) {
            return null;
        }
        String id = agentId.trim();
        if (registry != null) {
            id = registry.findSpec(id).map(AgentSpec::id).orElse(id);
        }
        Integer exact = limits.get(id.toLowerCase(Locale.ROOT));
        if (exact != null) {
            return exact;
        }
        for (Map.Entry<String, Integer> entry : limits.entrySet()) {
            if (entry.getKey() != null && entry.getKey().trim().equalsIgnoreCase(id)) {
                return entry.getValue();
            }
        }
        return null;
    }

    /**
     * Canonicalizes and merges two per-agent {@link ModelOptions} layers field-by-field.
     *
     * <p>Each layer is canonicalized via {@link AgentRegistry#findSpec(String)}, rejecting
     * unknown ids, {@code auto}, {@code null} entries, and alias conflicts within the same layer.
     * Model/effort combination validation is intentionally deferred until all layers are merged.
     */
    public static Map<String, ModelOptions> mergeOptions(
            AgentRegistry registry,
            Map<String, ModelOptions> lower,
            Map<String, ModelOptions> upper
    ) {
        if (registry == null) {
            throw new IllegalArgumentException("registry must not be null");
        }
        return mergeCanonical(
                canonicalizeLayer(registry, lower, "lower options"),
                canonicalizeLayer(registry, upper, "upper options")
        );
    }

    public String describeSource(Path workspace, boolean cliOverride) {
        if (cliOverride) {
            return "cli";
        }
        if (workspace != null && Files.isRegularFile(projectFile(workspace))) {
            return "project";
        }
        return Files.isRegularFile(globalFile()) ? "global" : "auto";
    }

    public void saveProject(Path workspace, TeamConfig cfg) throws IOException {
        if (workspace == null) {
            throw new IOException("workspace is required to save a project team config");
        }
        AgentRegistry reg = new AgentRegistry(null, workspace, configHome);
        TeamConfig local = canonicalizeConfig(cfg, reg, "project");
        Path globalPath = globalFile();
        TeamConfig global = readStrict(globalPath);
        Map<String, ModelOptions> effectiveCoord = global == null
                ? local.coordinatorOptions()
                : mergeCanonical(
                        canonicalizeLayer(reg, global.coordinatorOptions(), globalPath + " coordinatorOptions"),
                        local.coordinatorOptions());
        Map<String, ModelOptions> effectiveWorker = global == null
                ? local.workerOptions()
                : mergeCanonical(
                        canonicalizeLayer(reg, global.workerOptions(), globalPath + " workerOptions"),
                        local.workerOptions());
        validateOptions(reg, effectiveCoord, "project effective coordinatorOptions");
        validateOptions(reg, effectiveWorker, "project effective workerOptions");
        write(projectFile(workspace), local);
    }

    public void saveGlobal(TeamConfig cfg) throws IOException {
        AgentRegistry reg = new AgentRegistry(null, null, configHome);
        TeamConfig local = canonicalizeConfig(cfg, reg, "global");
        validateOptions(reg, local.coordinatorOptions(), "global coordinatorOptions");
        validateOptions(reg, local.workerOptions(), "global workerOptions");
        write(globalFile(), local);
    }

    public void clearProject(Path workspace) throws IOException {
        if (workspace != null) {
            Files.deleteIfExists(projectFile(workspace));
        }
    }

    public void clearGlobal() throws IOException {
        Files.deleteIfExists(globalFile());
    }

    private static TeamConfig canonicalizeConfig(TeamConfig cfg, AgentRegistry reg, String scope) {
        TeamConfig base = cfg == null ? TeamConfig.autoDefaults() : cfg;
        return new TeamConfig(
                base.coordinator(),
                base.backupCoordinators(),
                base.workers(),
                base.maxParallelWorkers(),
                canonicalizeLayer(reg, base.coordinatorOptions(), scope + " coordinatorOptions"),
                canonicalizeLayer(reg, base.workerOptions(), scope + " workerOptions"),
                canonicalizeLimits(reg, base.workerLimits(), scope + " workerLimits")
        );
    }

    private static Map<String, ModelOptions> mergeCanonical(
            Map<String, ModelOptions> lower,
            Map<String, ModelOptions> upper
    ) {
        if (lower.isEmpty()) {
            return upper;
        }
        if (upper.isEmpty()) {
            return lower;
        }
        Map<String, ModelOptions> merged = new LinkedHashMap<>(lower);
        upper.forEach((id, opts) -> merged.merge(id, opts, ModelOptions::merge));
        return Collections.unmodifiableMap(merged);
    }

    private static void validateOptions(
            AgentRegistry registry,
            Map<String, ModelOptions> options,
            String context
    ) {
        for (Map.Entry<String, ModelOptions> entry : options.entrySet()) {
            AgentSpec spec = registry.findSpec(entry.getKey())
                    .orElseThrow(() -> new IllegalArgumentException(
                            context + ": unknown agent id '" + entry.getKey() + "'"));
            try {
                CliRunner.validateOptions(spec, entry.getValue());
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException(context + ": " + e.getMessage(), e);
            }
        }
    }

    private static Map<String, ModelOptions> canonicalizeLayer(
            AgentRegistry registry,
            Map<String, ModelOptions> raw,
            String context
    ) {
        if (raw == null || raw.isEmpty()) {
            return Map.of();
        }
        Map<String, ModelOptions> out = new LinkedHashMap<>();
        Map<String, String> seen = new LinkedHashMap<>();
        for (Map.Entry<String, ModelOptions> entry : raw.entrySet()) {
            String rawKey = entry.getKey();
            if (!hasText(rawKey)) {
                throw new IllegalArgumentException(context + ": agent id must not be null or blank");
            }
            String trimmedKey = rawKey.trim();
            if ("auto".equalsIgnoreCase(trimmedKey)) {
                throw new IllegalArgumentException(context + ": 'auto' is not a valid agent id for model options");
            }
            ModelOptions opts = entry.getValue();
            if (opts == null) {
                throw new IllegalArgumentException(
                        context + ": model options for agent '" + trimmedKey + "' must not be null");
            }
            AgentSpec spec = registry.findSpec(trimmedKey)
                    .orElseThrow(() -> new IllegalArgumentException(
                            context + ": unknown agent id '" + trimmedKey + "'"));
            String canonicalId = spec.id().toLowerCase(Locale.ROOT);
            String prev = seen.putIfAbsent(canonicalId, trimmedKey);
            if (prev != null) {
                throw new IllegalArgumentException(
                        context + ": duplicate/conflicting agent entries '" + prev + "' and '"
                                + trimmedKey + "' both resolve to '" + canonicalId + "'");
            }
            if (!opts.isEmpty()) {
                out.put(canonicalId, opts);
            }
        }
        return out.isEmpty() ? Map.of() : Collections.unmodifiableMap(out);
    }

    private static boolean hasText(String raw) {
        return raw != null && !raw.isBlank();
    }

    private TeamConfig readStrict(Path file) {
        if (file == null || !Files.isRegularFile(file)) {
            return null;
        }
        try {
            TeamConfig cfg = MAPPER.readValue(file.toFile(), TeamConfig.class);
            if (cfg == null) {
                throw new IllegalArgumentException(
                        "Malformed team config file " + file + ": top-level value must be a JSON object");
            }
            return cfg;
        } catch (IOException e) {
            throw new IllegalArgumentException(
                    "Malformed team config file " + file + ": " + e.getMessage(), e);
        }
    }

    private void write(Path file, TeamConfig cfg) throws IOException {
        TeamConfig normalized = cfg == null ? TeamConfig.autoDefaults() : cfg;
        Path parent = file.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        Path tmp = file.resolveSibling(file.getFileName() + ".tmp." + ProcessHandle.current().pid());
        try {
            MAPPER.writeValue(tmp.toFile(), normalized);
            try {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException ex) {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException e) {
            try {
                Files.deleteIfExists(tmp);
            } catch (IOException ignored) {
                // Keep the original failure.
            }
            throw e;
        }
    }
}

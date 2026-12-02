package io.speedle.steam.agent;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import io.speedle.steam.model.TeamConfig;
import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.List;
import java.util.Optional;

/**
 * Loads and stores Coordinator-Worker team settings.
 *
 * <p>Precedence for {@link #loadEffective}: CLI flags ({@code --coordinator} / {@code --workers}
 * / max-parallel) override {@code <workspace>/.steam/team.json}, which overrides
 * {@code $XDG_CONFIG_HOME/steam/team.json} (or {@code ~/.config/steam/team.json}), which
 * overrides {@link TeamConfig#autoDefaults()}. A present file replaces the lower file entirely.
 * CLI flags overlay only the fields that were actually supplied. Backup coordinators always
 * come from the winning file.
 */
public final class TeamConfigStore {
    private static final ObjectMapper MAPPER = new ObjectMapper()
            .enable(SerializationFeature.INDENT_OUTPUT);

    private final Path configHome;

    public TeamConfigStore() {
        this(defaultConfigHome());
    }

    /**
     * @param configHome directory that contains {@code steam/team.json}
     *                   (the XDG config home, not the {@code steam} subdirectory)
     */
    public TeamConfigStore(Path configHome) {
        this.configHome = configHome == null ? defaultConfigHome() : configHome;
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
        return Optional.ofNullable(readQuiet(globalFile()));
    }

    public Optional<TeamConfig> loadProject(Path workspace) {
        if (workspace == null) {
            return Optional.empty();
        }
        return Optional.ofNullable(readQuiet(projectFile(workspace)));
    }

    public TeamConfig loadEffective(
            Path workspace,
            String cliCoordinator,
            List<String> cliWorkers,
            Integer cliMaxParallel
    ) {
        TeamConfig base = TeamConfig.autoDefaults();
        TeamConfig global = readQuiet(globalFile());
        if (global != null) {
            base = global;
        }
        if (workspace != null) {
            TeamConfig project = readQuiet(projectFile(workspace));
            if (project != null) {
                base = project;
            }
        }

        String coordinator = hasText(cliCoordinator) ? cliCoordinator : base.coordinator();
        List<String> workers = base.workers();
        int maxParallel = base.maxParallelWorkers();
        if (cliWorkers != null && !cliWorkers.isEmpty()) {
            boolean autoWorkers = cliWorkers.stream()
                    .filter(id -> id != null && !id.isBlank())
                    .anyMatch(id -> "auto".equalsIgnoreCase(id.trim()));
            workers = autoWorkers ? List.of() : cliWorkers;
        }
        if (cliMaxParallel != null && cliMaxParallel > 0) {
            maxParallel = cliMaxParallel;
        }
        return new TeamConfig(coordinator, base.backupCoordinators(), workers, maxParallel);
    }

    public String describeSource(Path workspace, boolean cliOverride) {
        if (cliOverride) {
            return "cli";
        }
        if (workspace != null && Files.isRegularFile(projectFile(workspace))) {
            return "project";
        }
        if (Files.isRegularFile(globalFile())) {
            return "global";
        }
        return "auto";
    }

    public void saveProject(Path workspace, TeamConfig cfg) throws IOException {
        if (workspace == null) {
            throw new IOException("workspace is required to save a project team config");
        }
        write(projectFile(workspace), cfg);
    }

    public void saveGlobal(TeamConfig cfg) throws IOException {
        write(globalFile(), cfg);
    }

    public void clearProject(Path workspace) throws IOException {
        if (workspace == null) {
            return;
        }
        Files.deleteIfExists(projectFile(workspace));
    }

    public void clearGlobal() throws IOException {
        Files.deleteIfExists(globalFile());
    }

    private static boolean hasText(String raw) {
        return raw != null && !raw.isBlank();
    }

    private TeamConfig readQuiet(Path file) {
        if (file == null || !Files.isRegularFile(file)) {
            return null;
        }
        try {
            TeamConfig cfg = MAPPER.readValue(file.toFile(), TeamConfig.class);
            return cfg == null ? TeamConfig.autoDefaults() : cfg;
        } catch (IOException ignored) {
            return null;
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

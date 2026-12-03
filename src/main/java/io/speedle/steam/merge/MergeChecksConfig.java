package io.speedle.steam.merge;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/** Reads the local operator's checks, never a config supplied by the queue-head checkout. */
public final class MergeChecksConfig {
    private static final ObjectMapper JSON = new ObjectMapper()
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private static final Set<String> SHELLS = Set.of(
            "sh", "bash", "dash", "zsh", "ksh", "fish", "csh", "tcsh", "cmd", "powershell", "pwsh");

    private MergeChecksConfig() {}

    public static List<List<String>> load(Path repoRoot) throws IOException {
        Path file = repoRoot.resolve(".steam/checks.json");
        if (Files.notExists(file, LinkOption.NOFOLLOW_LINKS)) return List.of();
        JsonNode root = JSON.readTree(file.toFile());
        JsonNode checks = root != null && root.isObject() ? root.get("checks") : root;
        if (checks == null || !checks.isArray()) throw invalid(file, "expected an array of argv arrays");
        List<List<String>> commands = new ArrayList<>();
        for (JsonNode command : checks) {
            if (!command.isArray() || command.isEmpty()) throw invalid(file, "expected a nonempty argv array");
            List<String> argv = new ArrayList<>();
            for (JsonNode arg : command) {
                if (!arg.isTextual() || arg.textValue().indexOf('\0') >= 0) {
                    throw invalid(file, "argv entries must be strings without NUL characters");
                }
                argv.add(arg.textValue());
            }
            if (argv.getFirst().isBlank()) throw invalid(file, "blank executable");
            String executable = argv.getFirst().replace('\\', '/');
            String name = executable.substring(executable.lastIndexOf('/') + 1).toLowerCase(Locale.ROOT)
                    .replaceFirst("\\.exe$", "");
            if (SHELLS.contains(name)) throw invalid(file, "use a check executable, not a shell");
            commands.add(List.copyOf(argv));
        }
        return List.copyOf(commands);
    }

    private static IOException invalid(Path file, String reason) {
        return new IOException("Invalid " + file + ": " + reason);
    }
}

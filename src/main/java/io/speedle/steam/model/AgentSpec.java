package io.speedle.steam.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import java.util.List;
import java.util.Map;

/**
 * Declarative specification of a local LLM CLI tool (built-in or user-registered).
 *
 * <p>Command templates use {@code "{prompt}"} when the CLI expects the prompt as a positional
 * argument; otherwise {@code steam} pipes the UTF-8 prompt via standard input.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record AgentSpec(
        String id,
        String displayName,
        String vendor,
        String executable,
        List<String> readOnlyArgs,
        List<String> writeArgs,
        List<String> versionArgs,
        String modelFlag,
        String defaultModel,
        Map<TaskPhase, Integer> strengths,
        List<String> specialties,
        boolean enabled,
        EffortSpec effort
) {
    public AgentSpec {
        readOnlyArgs = readOnlyArgs == null ? List.of() : List.copyOf(readOnlyArgs);
        writeArgs = writeArgs == null ? List.of() : List.copyOf(writeArgs);
        versionArgs = versionArgs == null ? List.of("--version") : List.copyOf(versionArgs);
        strengths = strengths == null ? Map.of() : Map.copyOf(strengths);
        specialties = specialties == null ? List.of() : List.copyOf(specialties);
    }

    public AgentSpec(String id, String displayName, String vendor, String executable,
                     List<String> readOnlyArgs, List<String> writeArgs, List<String> versionArgs,
                     String modelFlag, String defaultModel, Map<TaskPhase, Integer> strengths,
                     List<String> specialties, boolean enabled) {
        this(id, displayName, vendor, executable, readOnlyArgs, writeArgs, versionArgs, modelFlag,
                defaultModel, strengths, specialties, enabled, null);
    }

    /** Empty values defer validation to the provider's model catalog. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record EffortSpec(Syntax syntax, String flag, List<String> values) {
        public enum Syntax { FLAG, CODEX_CONFIG, MODEL_PARAMETER, DSH_PATCH }

        public EffortSpec {
            syntax = syntax == null ? Syntax.FLAG : syntax;
            values = values == null ? List.of() : List.copyOf(values);
        }
    }

    public int strengthFor(TaskPhase phase) {
        return strengths.getOrDefault(phase, 70);
    }
}

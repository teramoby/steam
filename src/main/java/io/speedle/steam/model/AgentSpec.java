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
        EffortSpec effort,
        List<String> deniedTools,
        List<String> denyCommands,
        List<String> passEnv,
        EnvScrub envScrub
) {
    public AgentSpec {
        readOnlyArgs = readOnlyArgs == null ? List.of() : List.copyOf(readOnlyArgs);
        writeArgs = writeArgs == null ? List.of() : List.copyOf(writeArgs);
        versionArgs = versionArgs == null ? List.of("--version") : List.copyOf(versionArgs);
        strengths = strengths == null ? Map.of() : Map.copyOf(strengths);
        specialties = specialties == null ? List.of() : List.copyOf(specialties);
        // null means "use the global default policy"; an explicit empty list means "none".
        deniedTools = cleanRules("deniedTools", deniedTools);
        denyCommands = cleanRules("denyCommands", denyCommands);
        passEnv = cleanRules("passEnv", passEnv);
        envScrub = envScrub == null ? EnvScrub.DEFAULT : envScrub;
    }

    /** Whether worker subprocesses of this agent get credential-scrubbed environments. */
    public enum EnvScrub { DEFAULT, OFF }

    private static List<String> cleanRules(String field, List<String> values) {
        if (values == null) {
            return null;
        }
        for (String v : values) {
            if (v == null || v.isBlank()) {
                throw new IllegalArgumentException(field + " must not contain blank entries");
            }
            for (int i = 0; i < v.length(); i++) {
                if (Character.isISOControl(v.charAt(i))) {
                    throw new IllegalArgumentException(field + " must not contain control characters");
                }
            }
        }
        return List.copyOf(values);
    }

    public AgentSpec(String id, String displayName, String vendor, String executable,
                     List<String> readOnlyArgs, List<String> writeArgs, List<String> versionArgs,
                     String modelFlag, String defaultModel, Map<TaskPhase, Integer> strengths,
                     List<String> specialties, boolean enabled, EffortSpec effort) {
        this(id, displayName, vendor, executable, readOnlyArgs, writeArgs, versionArgs, modelFlag,
                defaultModel, strengths, specialties, enabled, effort, null, null, null, null);
    }

    /** Returns a copy whose isolation fields can only tighten the default policy. */
    public AgentSpec withoutRelaxedIsolation() {
        return new AgentSpec(id, displayName, vendor, executable, readOnlyArgs, writeArgs, versionArgs,
                modelFlag, defaultModel, strengths, specialties, enabled, effort,
                deniedTools == null || deniedTools.isEmpty() ? null : deniedTools,
                denyCommands == null || denyCommands.isEmpty() ? null : denyCommands,
                null, EnvScrub.DEFAULT);
    }

    /** Keeps every field and appends extra deny rules (null/empty additions change nothing). */
    public AgentSpec withAddedDenials(List<String> extraTools, List<String> extraCommands) {
        return new AgentSpec(id, displayName, vendor, executable, readOnlyArgs, writeArgs, versionArgs,
                modelFlag, defaultModel, strengths, specialties, enabled, effort,
                union(deniedTools, extraTools),
                union(denyCommands, extraCommands),
                passEnv, envScrub);
    }

    private static List<String> union(List<String> base, List<String> extra) {
        if (extra == null || extra.isEmpty()) {
            return base;
        }
        if (base == null) {
            return extra;
        }
        return List.copyOf(new java.util.LinkedHashSet<>(
                java.util.stream.Stream.concat(base.stream(), extra.stream()).toList()));
    }

    /** Returns a copy with {@code passEnv} replaced. */
    public AgentSpec withPassEnv(List<String> newPassEnv) {
        return new AgentSpec(id, displayName, vendor, executable, readOnlyArgs, writeArgs, versionArgs,
                modelFlag, defaultModel, strengths, specialties, enabled, effort, deniedTools,
                denyCommands, newPassEnv, envScrub);
    }

    /** Returns a copy with {@code id} replaced. */
    public AgentSpec withId(String newId) {
        return new AgentSpec(newId, displayName, vendor, executable, readOnlyArgs, writeArgs, versionArgs,
                modelFlag, defaultModel, strengths, specialties, enabled, effort, deniedTools,
                denyCommands, passEnv, envScrub);
    }

    public AgentSpec(String id, String displayName, String vendor, String executable,
                     List<String> readOnlyArgs, List<String> writeArgs, List<String> versionArgs,
                     String modelFlag, String defaultModel, Map<TaskPhase, Integer> strengths,
                     List<String> specialties, boolean enabled) {
        this(id, displayName, vendor, executable, readOnlyArgs, writeArgs, versionArgs, modelFlag,
                defaultModel, strengths, specialties, enabled, null, null, null, null, null);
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

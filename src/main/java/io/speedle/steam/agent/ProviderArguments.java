package io.speedle.steam.agent;

import io.speedle.steam.model.AgentSpec;
import io.speedle.steam.model.AgentSpec.EffortSpec;
import io.speedle.steam.model.AgentSpec.EffortSpec.Syntax;
import io.speedle.steam.model.ModelOptions;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/** A validated process invocation plan. Validation itself never creates files or runs a CLI. */
record ProviderArguments(List<String> tokens, Map<String, String> dshConfig) {
    private static final Pattern EFFORT = Pattern.compile("[a-z][a-z0-9_-]{0,63}");
    private static final Pattern CURSOR_MODEL = Pattern.compile("([^\\[\\]]+)(?:\\[([^\\[\\]]*)\\])?");
    private static final Pattern MODIFIER = Pattern.compile("([a-zA-Z0-9_-]+)=([^=,\\[\\]]+)");

    private static final Pattern CODEX_INLINE_CONFIG = Pattern.compile("(?:--config=|-c=?)(.+)");

    static ProviderArguments forOptions(AgentSpec spec, ModelOptions options) {
        options = options == null ? ModelOptions.EMPTY : options;
        String model = value(options.model() == null ? spec.defaultModel() : options.model(), spec, "model");
        String effort = value(options.effort(), spec, "effort");
        EffortSpec declaration = spec.effort();

        if (effort != null) {
            if (declaration == null) {
                throw invalid(spec, "does not support an effort override");
            }
            if (!EFFORT.matcher(effort).matches()) {
                throw invalid(spec, "invalid effort '" + effort + "' (expected a lowercase effort identifier)");
            }
            if (!declaration.values().isEmpty() && !declaration.values().contains(effort)) {
                throw invalid(spec, "unsupported effort '" + effort + "'; choose " + declaration.values());
            }
        }
        if (declaration != null && declaration.syntax() == Syntax.DSH_PATCH) {
            return new ProviderArguments(List.of(), DshOverlay.selection(spec.id(), model, effort));
        }
        boolean hasModelFlag = spec.modelFlag() != null && !spec.modelFlag().isBlank();
        if (!hasModelFlag && options.model() != null && !options.model().isBlank()) {
            throw invalid(spec, "does not support a model override");
        }

        List<String> args = new ArrayList<>();
        if (effort != null && declaration.syntax() == Syntax.MODEL_PARAMETER) {
            if (model == null || !hasModelFlag) {
                throw invalid(spec, "an effort override requires a model or agent defaultModel");
            }
            model = withModelEffort(spec, model, effort);
        }
        if (hasModelFlag && model != null) {
            args.add(spec.modelFlag());
            args.add(model);
        }
        if (effort != null && declaration.syntax() == Syntax.FLAG) {
            if (declaration.flag() == null || declaration.flag().isBlank()) {
                throw invalid(spec, "missing effort flag in agent declaration");
            }
            args.add(declaration.flag());
            args.add(effort);
        }
        if (effort != null && declaration.syntax() == Syntax.CODEX_CONFIG) {
            args.add("-c");
            args.add("model_reasoning_effort=\"" + effort + "\"");
        }
        return new ProviderArguments(List.copyOf(args), Map.of());
    }

    /** Role options replace only the same setting in a saved argv template. */
    static List<String> forTemplate(AgentSpec spec, List<String> template, ModelOptions options) {
        if (options == null || options.isEmpty()) return template;
        Syntax syntax = spec.effort() == null ? null : spec.effort().syntax();
        boolean codex = syntax == Syntax.CODEX_CONFIG;
        boolean openCode = IsolationPolicy.CredentialScope.resolve(spec, null)
                == IsolationPolicy.CredentialScope.OPENCODE;
        List<String> remaining = new ArrayList<>();
        for (int i = 0; i < template.size(); i++) {
            String token = template.get(i);
            if ("--".equals(token) || (openCode && "{prompt}".equals(token))) {
                remaining.addAll(template.subList(i, template.size()));
                break;
            }
            int equals = token.indexOf('=');
            String flag = equals < 0 ? token : token.substring(0, equals);
            boolean modelFlag = flag.equals(spec.modelFlag())
                    || ((codex || openCode) && (flag.equals("-m") || flag.equals("--model")));
            if (modelFlag && syntax == Syntax.MODEL_PARAMETER && options.effort() != null && options.model() == null) {
                throw invalid(spec, "template fixes " + flag + "; specify a role model with the effort override");
            }
            if ((modelFlag && options.model() != null) || (syntax == Syntax.FLAG && options.effort() != null
                    && flag.equals(spec.effort().flag()))) {
                if (equals < 0) {
                    if (i + 1 == template.size() || template.get(i + 1).startsWith("-")
                            || template.get(i + 1).equals("{prompt}")) {
                        throw invalid(spec, "template has " + flag + " without a fixed value; remove or correct it");
                    }
                    i++;
                }
                continue;
            }
            if (codex && options.model() != null && token.startsWith("-m") && token.length() > 2) {
                continue; // clap also accepts -mMODEL
            }
            if (codex) {
                boolean separate = token.equals("-c") || token.equals("--config");
                var inline = CODEX_INLINE_CONFIG.matcher(token);
                String assignment = null;
                if (separate && i + 1 < template.size()) {
                    assignment = template.get(i + 1);
                } else if (inline.matches()) {
                    assignment = inline.group(1);
                }
                if (assignment != null && overridesCodexKey(assignment, options)) {
                    if (separate) i++;
                    continue;
                }
            }
            remaining.add(token);
        }
        return remaining;
    }

    private static boolean overridesCodexKey(String assignment, ModelOptions options) {
        int equals = assignment.indexOf('=');
        if (equals < 0) return false;
        return switch (assignment.substring(0, equals).strip()) {
            case "model" -> options.model() != null;
            case "model_reasoning_effort" -> options.effort() != null;
            default -> false;
        };
    }

    private static String withModelEffort(AgentSpec spec, String model, String effort) {
        var match = CURSOR_MODEL.matcher(model);
        if (!match.matches()) {
            throw invalid(spec, "invalid bracket modifiers on model '" + model + "'");
        }
        String modifiers = match.group(2);
        if (modifiers == null || modifiers.isEmpty()) {
            return match.group(1) + "[effort=" + effort + "]";
        }
        boolean hasEffort = false;
        for (String entry : modifiers.split(",", -1)) {
            var modifier = MODIFIER.matcher(entry.trim());
            if (!modifier.matches()) {
                throw invalid(spec, "invalid model modifier '" + entry + "'");
            }
            if (modifier.group(1).equals("effort")) {
                if (hasEffort || !modifier.group(2).equals(effort)) {
                    throw invalid(spec, "conflicting effort in model '" + model + "' and effort '" + effort + "'");
                }
                hasEffort = true;
            }
        }
        return hasEffort ? model : match.group(1) + "[" + modifiers + ",effort=" + effort + "]";
    }

    private static String value(String raw, AgentSpec spec, String field) {
        if (raw == null) return null;
        if (raw.chars().anyMatch(Character::isISOControl) || raw.strip().startsWith("-")) {
            throw invalid(spec, "invalid " + field + "; expected a value, not an option or control character");
        }
        return raw.isBlank() ? null : raw.strip();
    }

    private static IllegalArgumentException invalid(AgentSpec spec, String message) {
        return new IllegalArgumentException("Agent '" + spec.id() + "': " + message);
    }
}

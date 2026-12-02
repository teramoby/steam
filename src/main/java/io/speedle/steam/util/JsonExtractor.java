package io.speedle.steam.util;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.MapperFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Extracts structured JSON objects from LLM CLI output even when surrounded by
 * conversational preamble, trailing commentary, or Markdown code fences.
 */
public final class JsonExtractor {
    private static final ObjectMapper MAPPER = JsonMapper.builder()
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
            .enable(DeserializationFeature.READ_ENUMS_USING_TO_STRING)
            .enable(MapperFeature.ACCEPT_CASE_INSENSITIVE_ENUMS)
            .build();

    private static final Pattern FENCE_PATTERN = Pattern.compile(
            "```(?:json)?[ \\t]*\\R(.*?)\\R```",
            Pattern.DOTALL | Pattern.CASE_INSENSITIVE
    );

    private JsonExtractor() {}

    public static ObjectMapper mapper() {
        return MAPPER;
    }

    public static <T> Optional<T> extractObject(String rawText, Class<T> targetType, Set<String> preferredKeys) {
        if (rawText == null || rawText.isBlank()) {
            return Optional.empty();
        }
        String trimmed = rawText.trim();
        List<JsonNode> candidates = new ArrayList<>();

        // 1. Direct parse
        parseNode(trimmed).ifPresent(candidates::add);

        // 2. Fenced blocks (reverse order so final answer wins over examples)
        List<String> fenced = new ArrayList<>();
        Matcher matcher = FENCE_PATTERN.matcher(trimmed);
        while (matcher.find()) {
            fenced.add(matcher.group(1).trim());
        }
        for (int i = fenced.size() - 1; i >= 0; i--) {
            parseNode(fenced.get(i)).ifPresent(candidates::add);
        }

        // 3. Streaming scan from `{` positions for prose-surrounded JSON objects
        JsonFactory factory = MAPPER.getFactory();
        int attempts = 0;
        List<JsonNode> scanned = new ArrayList<>();
        for (int idx = 0; idx < trimmed.length() && attempts < 2048; idx++) {
            if (trimmed.charAt(idx) != '{') {
                continue;
            }
            attempts++;
            try (JsonParser parser = factory.createParser(trimmed.substring(idx))) {
                JsonNode node = MAPPER.readTree(parser);
                if (node != null && node.isObject()) {
                    scanned.add(node);
                }
            } catch (Exception ignored) {
            }
        }
        for (int i = scanned.size() - 1; i >= 0; i--) {
            candidates.add(scanned.get(i));
        }

        // Prefer object containing at least one expected schema key
        if (preferredKeys != null && !preferredKeys.isEmpty()) {
            for (JsonNode node : candidates) {
                if (node.isObject() && hasAnyKey(node, preferredKeys)) {
                    Optional<T> converted = convert(node, targetType);
                    if (converted.isPresent()) {
                        return converted;
                    }
                }
            }
        }

        for (JsonNode node : candidates) {
            if (node.isObject()) {
                Optional<T> converted = convert(node, targetType);
                if (converted.isPresent()) {
                    return converted;
                }
            }
        }
        return Optional.empty();
    }

    private static boolean hasAnyKey(JsonNode node, Set<String> keys) {
        for (String key : keys) {
            if (node.has(key)) {
                return true;
            }
        }
        return false;
    }

    private static Optional<JsonNode> parseNode(String s) {
        if (s == null || !s.startsWith("{")) {
            return Optional.empty();
        }
        try {
            JsonNode node = MAPPER.readTree(s);
            return node != null && node.isObject() ? Optional.of(node) : Optional.empty();
        } catch (Exception e) {
            return Optional.empty();
        }
    }

    private static <T> Optional<T> convert(JsonNode node, Class<T> targetType) {
        try {
            return Optional.ofNullable(MAPPER.treeToValue(node, targetType));
        } catch (Exception e) {
            return Optional.empty();
        }
    }
}

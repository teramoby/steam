package io.speedle.steam.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import io.speedle.steam.util.CredentialRedaction;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Verdict emitted by an independent heterogeneous reviewer CLI.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record ReviewVerdict(
        Decision decision,
        String summary,
        List<String> issues,
        String reviewerAgentId,
        String authorAgentId
) {
    public enum Decision {
        APPROVE,
        REVISE
    }

    public ReviewVerdict {
        decision = decision == null ? Decision.REVISE : decision;
        summary = summary == null ? "" : summary;
        issues = issues == null ? List.of() : List.copyOf(issues);
    }

    public boolean isApproved() {
        return decision == Decision.APPROVE;
    }

    public ReviewVerdict withParticipants(String reviewer, String author) {
        return new ReviewVerdict(decision, summary, issues, reviewer, author);
    }

    private static final ObjectMapper STRICT = JsonMapper.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .build();

    /**
     * Parses the whole reviewer reply as exactly one JSON object with an explicit {@code decision} of
     * {@code APPROVE} or {@code REVISE}. No text search or fallback is applied: prose, fences, extra objects,
     * trailing text, duplicate keys (including escaped spellings) and malformed fields are rejected.
     * APPROVE must not carry issues; REVISE must carry a summary or an issue to act on.
     *
     * @throws IllegalArgumentException when the reply is not a valid explicit verdict
     */
    public static ReviewVerdict parseStrict(String reply) {
        if (reply == null || reply.isBlank()) {
            throw new IllegalArgumentException("审查输出为空，缺少明确结论");
        }
        if (reply.contains(CredentialRedaction.MARKER)) {
            throw new IllegalArgumentException("审查输出含已遮盖的凭证，无法验证结论");
        }
        JsonNode root;
        try {
            root = STRICT.readTree(reply.strip());
        } catch (Exception e) {
            throw new IllegalArgumentException("审查输出不是单个合法 JSON 对象: " + e.getClass().getSimpleName());
        }
        if (root == null || !root.isObject()) {
            throw new IllegalArgumentException("审查输出不是单个 JSON 对象，缺少 decision");
        }
        JsonNode d = root.get("decision");
        if (d == null || !d.isTextual()) {
            throw new IllegalArgumentException("审查输出缺少文本类型的 decision (APPROVE/REVISE)");
        }
        Decision decision = switch (d.asText().strip().toUpperCase(Locale.ROOT)) {
            case "APPROVE" -> Decision.APPROVE;
            case "REVISE" -> Decision.REVISE;
            default -> throw new IllegalArgumentException("审查 decision 无法识别: " + d.asText());
        };
        JsonNode s = root.get("summary");
        if (s != null && !s.isNull() && !s.isTextual()) {
            throw new IllegalArgumentException("审查 summary 字段格式错误");
        }
        String summary = s == null || s.isNull() ? "" : s.asText().strip();
        List<String> issues = new ArrayList<>();
        JsonNode i = root.get("issues");
        if (i != null && !i.isNull()) {
            if (!i.isArray()) {
                throw new IllegalArgumentException("审查 issues 字段格式错误");
            }
            for (JsonNode item : i) {
                if (!item.isTextual()) {
                    throw new IllegalArgumentException("审查 issues 含非文本条目");
                }
                if (!item.asText().isBlank()) {
                    issues.add(item.asText().strip());
                }
            }
        }
        if (decision == Decision.APPROVE && !issues.isEmpty()) {
            throw new IllegalArgumentException("审查结论自相矛盾: APPROVE 但附带 issues");
        }
        if (decision == Decision.REVISE && summary.isEmpty() && issues.isEmpty()) {
            throw new IllegalArgumentException("审查要求 REVISE 但未给出可执行的修改意见");
        }
        return new ReviewVerdict(decision, summary, issues, "", "");
    }
}

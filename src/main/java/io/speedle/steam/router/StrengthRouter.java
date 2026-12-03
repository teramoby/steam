package io.speedle.steam.router;

import io.speedle.steam.agent.AgentRegistry;
import io.speedle.steam.agent.WorkerFailureStore;
import io.speedle.steam.model.AgentHealth;
import io.speedle.steam.model.AgentSpec;
import io.speedle.steam.model.TaskPhase;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Capability-aware multi-CLI router that ranks healthy local tools by phase strength,
 * specialty affinity, owner preferences, and heterogeneous cross-vendor diversity.
 */
public final class StrengthRouter {
    /** Larger than any preference bonus so a demoted worker ranks after every non-demoted one. */
    static final int DEMOTION_PENALTY = 10_000;

    private final AgentRegistry registry;
    private final WorkerFailureStore failureStore;

    public StrengthRouter(AgentRegistry registry) {
        this(registry, null);
    }

    public StrengthRouter(AgentRegistry registry, WorkerFailureStore failureStore) {
        this.registry = registry;
        this.failureStore = failureStore;
    }

    public record RoutingCriteria(
            TaskPhase phase,
            String taskHint,
            Set<String> allowedAgentIds,
            String preferredAgentId,
            String excludeAuthorAgentId,
            String excludeAuthorVendor,
            List<String> preferenceChain,
            Set<String> explicitSelections
    ) {
        public RoutingCriteria {
            if (allowedAgentIds == null) {
                allowedAgentIds = Set.of();
            }
            preferenceChain = preferenceChain == null ? List.of() : List.copyOf(preferenceChain);
            explicitSelections = explicitSelections == null ? Set.of() : Set.copyOf(explicitSelections);
        }

        public RoutingCriteria(
                TaskPhase phase,
                String taskHint,
                Set<String> allowedAgentIds,
                String preferredAgentId,
                String excludeAuthorAgentId,
                String excludeAuthorVendor,
                List<String> preferenceChain
        ) {
            this(phase, taskHint, allowedAgentIds, preferredAgentId, excludeAuthorAgentId,
                    excludeAuthorVendor, preferenceChain, Set.of());
        }

        public RoutingCriteria(
                TaskPhase phase,
                String taskHint,
                Set<String> allowedAgentIds,
                String preferredAgentId,
                String excludeAuthorAgentId,
                String excludeAuthorVendor
        ) {
            this(phase, taskHint, allowedAgentIds, preferredAgentId, excludeAuthorAgentId, excludeAuthorVendor, List.of());
        }

        public static RoutingCriteria simple(TaskPhase phase, String hint) {
            return new RoutingCriteria(phase, hint, Set.of(), null, null, null);
        }
    }

    public record ScoredAgent(AgentSpec spec, int score, String reason, boolean demoted) {
        public ScoredAgent(AgentSpec spec, int score, String reason) {
            this(spec, score, reason, false);
        }
    }

    public List<ScoredAgent> rankCandidates(RoutingCriteria criteria) {
        long now = Instant.now().getEpochSecond();
        List<AgentHealth> snapshot = registry.inspectFast();
        String hintLower = criteria.taskHint() == null ? "" : criteria.taskHint().toLowerCase(Locale.ROOT);
        String normalizedPref = normalizeId(criteria.preferredAgentId());
        Set<String> allowed = criteria.allowedAgentIds() == null ? Set.of() : criteria.allowedAgentIds();

        List<ScoredAgent> healthy = new ArrayList<>();
        for (AgentHealth health : snapshot) {
            if (!health.isHealthy(now)) {
                continue;
            }
            AgentSpec spec = health.spec();
            if (registry.requiresExplicitSelection(spec.id()) && !criteria.explicitSelections().contains(spec.id())) {
                continue;
            }
            if (!allowed.isEmpty() && !allowed.contains(spec.id())) {
                continue;
            }

            int score = spec.strengthFor(criteria.phase());
            List<String> reasons = new ArrayList<>();
            reasons.add(criteria.phase().name().toLowerCase(Locale.ROOT) + "=" + score);

            if (normalizedPref != null && normalizedPref.equals(spec.id())) {
                score += 500;
                reasons.add("preferred");
            }

            List<String> chain = criteria.preferenceChain();
            for (int i = 0; i < chain.size(); i++) {
                String chained = normalizeId(chain.get(i));
                if (chained != null && chained.equals(spec.id())) {
                    // Gaps of 500 dominate strength/specialty deltas so failover follows the chain.
                    score += Math.max(100, 5000 - (i * 500));
                    reasons.add(i == 0 ? "preference-chain" : "preference-chain#" + i);
                    break;
                }
            }

            for (String tag : spec.specialties()) {
                if (!tag.isBlank() && hintLower.contains(tag.toLowerCase(Locale.ROOT))) {
                    score += 8;
                    reasons.add("+" + tag);
                }
            }

            if (criteria.phase() == TaskPhase.REVIEW || criteria.phase() == TaskPhase.JUDGE) {
                if (criteria.excludeAuthorAgentId() != null
                        && !criteria.excludeAuthorAgentId().equalsIgnoreCase(spec.id())) {
                    score += 30;
                    reasons.add("independent-cli");
                }
                if (criteria.excludeAuthorVendor() != null
                        && !criteria.excludeAuthorVendor().equalsIgnoreCase(spec.vendor())) {
                    score += 20;
                    reasons.add("heterogeneous-vendor");
                }
            }

            boolean demoted = criteria.phase() == TaskPhase.CODE
                    && failureStore != null && failureStore.isDemoted(spec.id());
            if (demoted) {
                // Still eligible as a last resort when no other healthy worker remains.
                score -= DEMOTION_PENALTY;
                reasons.add("demoted");
            }

            healthy.add(new ScoredAgent(spec, score, String.join(", ", reasons), demoted));
        }

        healthy.sort(Comparator.comparingInt(ScoredAgent::score).reversed());
        return healthy;
    }

    private String normalizeId(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        return registry.findSpec(raw).map(AgentSpec::id).orElse(raw.trim().toLowerCase(Locale.ROOT));
    }
}

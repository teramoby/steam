package io.speedle.steam.patrol;

import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Map;

public record PatrolReport(Instant checkedAtUtc, List<PatrolFinding> findings, Map<String, Object> summary) {
    public PatrolReport {
        findings = findings.stream().sorted(Comparator.comparing(PatrolFinding::severity)
                .thenComparing(PatrolFinding::category).thenComparing(PatrolFinding::subject)
                .thenComparing(PatrolFinding::message)).toList();
        summary = Map.copyOf(summary);
    }
}

package io.speedle.steam.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

@JsonIgnoreProperties(ignoreUnknown = true)
public record PullRequestInfo(
        int number,
        String url,
        String headBranch,
        String baseBranch,
        String headSha,
        String state,
        Boolean checksPassed,
        String checksSummary
) {}

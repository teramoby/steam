package io.speedle.steam.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

@JsonIgnoreProperties(ignoreUnknown = true)
public record CoordinatorTurn(Action action, String reply, String planGoal, String agentId, boolean succeeded) {
    public enum Action { CHAT, PLAN }

    public boolean shouldPlan() {
        return succeeded && action == Action.PLAN;
    }

    public String effectivePlanGoal(String fallbackGoal) {
        return planGoal == null || planGoal.isBlank() ? fallbackGoal : planGoal.trim();
    }

    public CoordinatorTurn withMetadata(String agentId, boolean succeeded) {
        return new CoordinatorTurn(action, reply, planGoal, agentId, succeeded);
    }
}

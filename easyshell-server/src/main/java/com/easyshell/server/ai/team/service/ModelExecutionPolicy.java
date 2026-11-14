package com.easyshell.server.ai.team.service;

/** Runtime owns the single effective model-execution switch; absence means storage only. */
public interface ModelExecutionPolicy {
    boolean enabled();
    default com.easyshell.server.ai.team.model.TeamBudgetMode budgetMode() {
        return com.easyshell.server.ai.team.model.TeamBudgetMode.STRICT;
    }
}

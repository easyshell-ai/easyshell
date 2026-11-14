package com.easyshell.server.ai.team.worker;

/** Persisted scheduling/termination shape only; never checks whether a resource is currently live. */
final class TeamCandidateShape {
    private TeamCandidateShape() { }

    static String binding(String session, String work) {
        return " ((" + session + ".resourceAgentId is null and " + work + ".bindingResourceAgentId is null"
                + " and " + work + ".scopeSchemaVersion=1) or (" + session + ".resourceAgentId is not null"
                + " and " + work + ".bindingResourceAgentId=" + session + ".resourceAgentId"
                + " and " + work + ".scopeSchemaVersion=2 and " + work + ".executionPlan=:consultPlan))";
    }

    static String sameBinding(String root, String child) {
        return " " + root + ".scopeSchemaVersion=" + child + ".scopeSchemaVersion and (("
                + root + ".bindingResourceAgentId is null and " + child + ".bindingResourceAgentId is null) or ("
                + root + ".bindingResourceAgentId is not null and " + root + ".bindingResourceAgentId="
                + child + ".bindingResourceAgentId))";
    }
}

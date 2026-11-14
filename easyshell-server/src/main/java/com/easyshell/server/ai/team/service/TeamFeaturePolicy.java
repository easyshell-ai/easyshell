package com.easyshell.server.ai.team.service;

import com.easyshell.server.ai.team.vo.TeamViews.Qualification;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
public class TeamFeaturePolicy {
    private final boolean enabled;
    private final boolean boundReadEnabled;

    @org.springframework.beans.factory.annotation.Autowired
    public TeamFeaturePolicy(@Value("${easyshell.ai.team.enabled:false}") boolean enabled,
                             @Value("${easyshell.ai.team.bound-read.enabled:false}") boolean boundReadEnabled) {
        this.enabled = enabled;
        this.boundReadEnabled = boundReadEnabled;
    }

    public TeamFeaturePolicy(boolean enabled) { this(enabled, false); }

    public Qualification qualification(String binding, boolean archived, boolean teamEnabled) {
        boolean writable = enabled && (binding == null || boundReadEnabled) && !archived && teamEnabled;
        String reason = !enabled ? "TEAM_DISABLED" : binding != null && !boundReadEnabled ? "MESSAGE_STORE_UNAVAILABLE"
                : archived ? "SESSION_ARCHIVED" : !teamEnabled ? "TEAM_NOT_ENABLED" : "MESSAGE_STORE_ONLY";
        return new Qualification(true, writable, false, false, reason);
    }

    public void requireCreate(String binding) {
        if (!enabled) throw new TeamFailure(409, "TEAM_DISABLED");
        if (binding != null && !boundReadEnabled) throw new TeamFailure(409, "MESSAGE_STORE_UNAVAILABLE");
    }

    public void requireWrite(String binding, boolean archived, boolean teamEnabled) {
        var qualification = qualification(binding, archived, teamEnabled);
        if (!qualification.messageStoreAvailable()) throw new TeamFailure(409, qualification.reason());
    }
}

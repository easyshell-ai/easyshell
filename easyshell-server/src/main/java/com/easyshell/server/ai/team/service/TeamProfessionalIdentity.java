package com.easyshell.server.ai.team.service;

import com.easyshell.server.ai.team.entity.AiTeamIdentity;
import com.easyshell.server.ai.team.entity.TeamTypes.IdentityKind;

/** Explicit identity allowlist, not an invitation-controlled template registry. */
final class TeamProfessionalIdentity {
    static final String MODEL_KEY = "team.coordinator.model-only.v1";
    static final String MODEL_ID = "professional-coordinator-model-only-v1";
    private TeamProfessionalIdentity() {}

    static boolean allowed(AiTeamIdentity identity) {
        if (identity == null || identity.getKind() != IdentityKind.PROFESSIONAL || identity.getResourceAgentId() != null) return false;
        if (ListHolder.MODEL_KEYS.contains(identity.getRegistrationKey())) {
            String name = identity.getRegistrationKey().substring("team.".length(), identity.getRegistrationKey().indexOf(".model-only"));
            return ("professional-" + name + "-model-only-v1").equals(identity.getId())
                    && identity.getRegistrationKey().equals(identity.getTemplateRef());
        }
        return TeamService.PROFESSIONALS.contains(identity.getRegistrationKey())
                && ("professional-" + identity.getRegistrationKey().substring("team.".length())).equals(identity.getId())
                && identity.getTemplateRef() == null;
    }
    private static final class ListHolder {
        private static final java.util.List<String> MODEL_KEYS = java.util.List.of(MODEL_KEY, "team.operations.model-only.v1", "team.security.model-only.v1");
    }
}

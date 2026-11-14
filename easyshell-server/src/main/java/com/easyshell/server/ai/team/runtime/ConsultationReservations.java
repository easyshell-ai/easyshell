package com.easyshell.server.ai.team.runtime;

import com.easyshell.server.ai.team.entity.AiTeamCall;
import com.easyshell.server.ai.team.entity.AiTeamWorkItem;
import com.fasterxml.jackson.databind.ObjectMapper;
import static com.easyshell.server.ai.team.runtime.TeamRuntimePolicy.*;

/** Already admitted envelopes. Never subtract these from free root tokens a second time. */
final class ConsultationReservations {
    private ConsultationReservations() {}
    static long expert(AiTeamWorkItem child) {
        require(child.getParentReservedTokens() != null && child.getParentReservedTokens() > 0, "INVALID_RESERVATION");
        return child.getParentReservedTokens();
    }
    static long summary(AiTeamCall planning, ObjectMapper json) {
        try {
            var value = json.readTree(planning.getResultRefJson()).path("summaryReservedTokens");
            require(value.isIntegralNumber() && value.canConvertToLong() && value.longValue() > 0, "INVALID_RESERVATION");
            return value.longValue();
        } catch (Exception invalid) { throw failure("INVALID_RESERVATION"); }
    }
}

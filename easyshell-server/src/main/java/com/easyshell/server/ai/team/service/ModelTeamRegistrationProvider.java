package com.easyshell.server.ai.team.service;

import com.easyshell.server.ai.team.entity.TeamTypes.RuntimeMode;
import java.util.List;

/** Runtime validates trusted template/config qualification; no network or registry writes. */
public interface ModelTeamRegistrationProvider {
    CoordinatorRegistration requireCoordinator();
    default Roster requireRoster(RuntimeMode mode) {
        if (mode != RuntimeMode.ROOT_ONLY) throw new TeamFailure(409, "CONSULTATION_ROSTER_UNAVAILABLE");
        return new Roster(mode, List.of(new RosterParticipant(requireCoordinator(), RosterRole.COORDINATOR)));
    }
    enum RosterRole { COORDINATOR, OPERATIONS, SECURITY }
    record RosterParticipant(CoordinatorRegistration registration, RosterRole role) {}
    record Roster(RuntimeMode mode, List<RosterParticipant> participants) {
        public Roster { participants = List.copyOf(participants); }
    }

    record CoordinatorRegistration(String identityId, String registrationKey, String templateRef,
                                   String templateVersion, String displayName) {}
}

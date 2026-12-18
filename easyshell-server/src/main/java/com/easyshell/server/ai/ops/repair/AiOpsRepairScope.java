package com.easyshell.server.ai.ops.repair;

import com.easyshell.server.model.dto.DispatchProvenance;

import java.time.LocalDateTime;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/** The incident owner qualifies the actor, session, live plan, membership and host generation. */
public interface AiOpsRepairScope {
    record Binding(long actorId, String sessionId, long planId, long incidentId, String agentId, long generation) {}

    record Scope(DispatchProvenance.Incident incident, String revision, LocalDateTime startedAt, long triggerProbeId, String triggerMetric,
                 Map<Long, Long> probeVersions, Set<Long> clusterIds) {
        public Scope {
            probeVersions = Map.copyOf(probeVersions);
            clusterIds = Set.copyOf(clusterIds);
        }
    }

    /**
     * Read the current qualification from storage. When requireFiring is false, accept a
     * still-current FIRING or RECOVERED incident. Retired or stale incidents never qualify.
     */
    Optional<Scope> resolve(Binding binding, boolean requireFiring);

    /** Recheck a firing incident in the send transaction, while the host identity is fenced. */
    default Optional<Scope> resolveAtSend(Binding binding) {
        return resolve(binding, true);
    }
}

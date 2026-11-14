package com.easyshell.server.ai.team.execution.scope;

import com.easyshell.server.ai.resource.ResourceScope;
import com.easyshell.server.ai.team.execution.TeamExecutionTypes.WorkRef;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.*;

/**
 * Sole bound scope capability digest algorithm, lifted byte-for-byte from BoundScopeSnapshot.
 * Facts owner delegates to this class; codec uses the same class. No factsDigest in this hash:
 * facts embed capabilityDigest and have their own filtered-document digest, avoiding a cycle.
 */
public final class BoundScopeCanonicalizer {
    private BoundScopeCanonicalizer() {}
    public static String compute(WorkRef root, ResourceScope scope, String profile, String captureId, Instant at) {
        Objects.requireNonNull(root); Objects.requireNonNull(scope); Objects.requireNonNull(at);
        if (!"inventory-stats-cluster-v1".equals(profile) || captureId == null || captureId.isBlank())
            throw new IllegalArgumentException("INVALID_BOUND_SCOPE");
        var fields = Arrays.asList("bound-read-facts-scope-v2", root.sessionId(), root.topicId(), root.workItemId(),
                scope.resourceAgentId(), scope.resourceType().name(), scope.resourceId(), scope.resourceGeneration(),
                scope.userId(), scope.sourceIp(), scope.hosts().stream().map(h -> List.of(h.hostId(), h.generation())).toList(),
                scope.membershipRevision(), profile, captureId, at.toString(), "BOUND_READ_FACTS", false, false);
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(new ObjectMapper().writeValueAsString(fields).getBytes(StandardCharsets.UTF_8)));
        } catch (Exception invalid) { throw new IllegalStateException("BOUND_SCOPE_ENCODING_FAILED"); }
    }
}

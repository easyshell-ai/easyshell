package com.easyshell.server.ai.team.execution;

import java.time.Instant;
import java.util.Objects;
import com.easyshell.server.ai.team.execution.contract.BoundScopeSnapshot;
import com.easyshell.server.ai.team.execution.TeamExecutionTypes.WorkRef;
import static com.easyshell.server.ai.team.execution.TeamExecutionTypes.*;

/**
 * Contract only: concrete canonical codec awaits the facts owner's BoundScopeSnapshot DTO.
 * One canonical implementation must serve both facts and execution; do not implement a second digest.
 * V2 capability digest delegates only to execution.scope.BoundScopeCanonicalizer: root
 * session/topic/work, ResourceScope identity/hosts/actor/source, profile/capture ID/time and fixed
 * capability flags. factsDigest is separately verified from the filtered persisted input facts;
 * it is not part of capabilityDigest. Snapshot ID and parent pointer are excluded. Children inherit the exact
 * root capture time/content/digest. Strict decoding rejects duplicate/unknown fields and mismatches.
 * V1 compatibility verifies its existing persisted JSON digest, exact schema/capability, empty hosts,
 * toolsAllowed=false, resourceDiscoveryAllowed=false and initiator/session against trusted columns.
 * Missing V1 JSON snapshotId/capturedAt come from columns, never imply bound capability or V2 digest.
 */
public interface ModelScopeCodec {
    ModelScope decodeAndVerify(String persistedJson, Expected expected);

    /** Strictly inherit a verified root capture; implementations must validate the parent document. */
    default String inheritBound(String rootJson, Expected rootExpected, WorkRef child, String childSnapshotId) {
        throw new UnsupportedOperationException("BOUND_SCOPE_INHERITANCE_UNAVAILABLE");
    }

    record Expected(String snapshotId, int schemaVersion, String digest, Instant capturedAt,
                    String sessionId, Initiator initiator, String bindingResourceAgentId) {
        public Expected {
            required(snapshotId); required(digest); required(sessionId);
            Objects.requireNonNull(capturedAt); Objects.requireNonNull(initiator);
            if ((schemaVersion == 1 && bindingResourceAgentId != null)
                    || (schemaVersion == 2 && (bindingResourceAgentId == null || bindingResourceAgentId.isBlank()))
                    || (schemaVersion != 1 && schemaVersion != 2)) throw new IllegalArgumentException("INVALID_SCOPE_BRANCH");
        }
    }
}

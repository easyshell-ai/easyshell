package com.easyshell.server.ai.team.execution.contract;

import com.easyshell.server.ai.resource.ResourceScope;
import com.easyshell.server.ai.team.execution.TeamExecutionTypes.WorkRef;
import com.easyshell.server.ai.team.execution.scope.BoundScopeCanonicalizer;
import java.time.Instant;
import java.util.*;

/** Internal authorization only; never serialize this record into model facts or public events. */
public record BoundScopeSnapshot(int schemaVersion, String snapshotId, String parentSnapshotId,
        WorkRef root, WorkRef work, ResourceScope authorizationScope, String profile,
        String captureId, Instant capturedAt, String capability, boolean toolsAllowed,
        boolean resourceDiscoveryAllowed, String capabilityDigest) {
    public static final String PROFILE = "inventory-stats-cluster-v1";
    public BoundScopeSnapshot {
        Objects.requireNonNull(root); Objects.requireNonNull(work); Objects.requireNonNull(authorizationScope);
        Objects.requireNonNull(capturedAt);
        if (schemaVersion != 2 || !text(snapshotId) || !text(captureId) || !PROFILE.equals(profile)
                || !"BOUND_READ_FACTS".equals(capability) || toolsAllowed || resourceDiscoveryAllowed
                || !root.sessionId().equals(work.sessionId()) || !root.topicId().equals(work.topicId())
                || (root.equals(work) ? parentSnapshotId != null : !text(parentSnapshotId))) {
            throw new IllegalArgumentException("INVALID_BOUND_SCOPE");
        }
        String digest = digest(root, authorizationScope, profile, captureId, capturedAt);
        if (!digest.equals(capabilityDigest)) throw new IllegalArgumentException("BOUND_SCOPE_DIGEST_MISMATCH");
    }
    public static BoundScopeSnapshot root(WorkRef root, ResourceScope scope, String captureId, Instant at) {
        return new BoundScopeSnapshot(2, UUID.randomUUID().toString(), null, root, root, scope, PROFILE, captureId, at,
                "BOUND_READ_FACTS", false, false, digest(root, scope, PROFILE, captureId, at));
    }
    /** Full inheritance: only work/snapshot ancestry differs; authorization content and capture are identical. */
    public BoundScopeSnapshot inherit(WorkRef child) {
        if (!work.equals(root) || child.equals(root)) throw new IllegalArgumentException("INVALID_BOUND_PARENT");
        return new BoundScopeSnapshot(2, UUID.randomUUID().toString(), snapshotId, root, child, authorizationScope, profile,
                captureId, capturedAt, capability, false, false, capabilityDigest);
    }
    public void requireFullInheritance(BoundScopeSnapshot parent) {
        if (!parent.work.equals(parent.root) || !Objects.equals(parentSnapshotId, parent.snapshotId)
                || !root.equals(parent.root) || !authorizationScope.equals(parent.authorizationScope)
                || !profile.equals(parent.profile) || !captureId.equals(parent.captureId) || !capturedAt.equals(parent.capturedAt)
                || !capabilityDigest.equals(parent.capabilityDigest)) throw new IllegalArgumentException("BOUND_SCOPE_NOT_FULLY_INHERITED");
    }
    private static boolean text(String value) { return value != null && !value.isBlank(); }
    private static String digest(WorkRef root, ResourceScope s, String profile, String capture, Instant at) {
        return BoundScopeCanonicalizer.compute(root, s, profile, capture, at);
    }
}

package com.easyshell.server.ai.team.runtime.facts;

import com.easyshell.server.ai.team.execution.contract.BoundScopeSnapshot;

import com.easyshell.server.ai.resource.*;
import com.easyshell.server.ai.team.execution.TeamExecutionTypes.WorkRef;
import org.junit.jupiter.api.Test;
import java.time.Instant;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;

class BoundScopeSnapshotTest {
    @Test void childrenInheritEntireCapabilityWithSameDigestAndCapture() {
        var root = new WorkRef("s", "t", "root");
        var scope = new ResourceScope("resource", ResourceType.CLUSTER, "1", 0, 7L, "internal-ip",
                List.of(new ResourceScope.HostTarget("host", 2)), 3);
        var parent = BoundScopeSnapshot.root(root, scope, "capture", Instant.parse("2026-11-14T00:00:00Z"));
        var child = parent.inherit(new WorkRef("s", "t", "child"));
        child.requireFullInheritance(parent);
        assertEquals(parent.capabilityDigest(), child.capabilityDigest());
        assertEquals(scope, child.authorizationScope()); assertNotEquals(parent.snapshotId(), child.snapshotId());
        assertFalse(child.toolsAllowed()); assertFalse(child.resourceDiscoveryAllowed());
        var changed = new ResourceScope("resource", ResourceType.CLUSTER, "1", 0, 7L, "internal-ip", List.of(), 3);
        assertThrows(IllegalArgumentException.class, () -> new BoundScopeSnapshot(2, "bad", parent.snapshotId(), root,
                new WorkRef("s", "t", "child"), changed, parent.profile(), parent.captureId(), parent.capturedAt(),
                "BOUND_READ_FACTS", false, false, parent.capabilityDigest()));
    }
    @Test void crossTopicInheritanceAndCapabilityEscalationReject() {
        var root = new WorkRef("s", "t", "root");
        var scope = new ResourceScope("r", ResourceType.HOST, "host", 1, 7L, null,
                List.of(new ResourceScope.HostTarget("host", 1)), 0);
        var parent = BoundScopeSnapshot.root(root, scope, "c", Instant.now());
        assertThrows(IllegalArgumentException.class, () -> parent.inherit(new WorkRef("other", "t", "child")));
        assertThrows(IllegalArgumentException.class, () -> new BoundScopeSnapshot(2, "id", null, root, root, scope,
                parent.profile(), parent.captureId(), parent.capturedAt(), "BOUND_READ_FACTS", true, false, parent.capabilityDigest()));
    }
}

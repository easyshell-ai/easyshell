package com.easyshell.server.ai.team.execution;

import com.easyshell.server.ai.resource.*;
import com.easyshell.server.ai.team.execution.scope.BoundScopeCanonicalizer;
import org.junit.jupiter.api.Test;
import java.time.Instant;
import java.util.List;
import static com.easyshell.server.ai.team.execution.TeamExecutionTypes.*;
import static org.junit.jupiter.api.Assertions.*;

class BoundScopeCanonicalizerTest {
    @Test void canonicalDigestIsStableAndBindsCaptureTimeRootAndGenerationSet() {
        var root = new WorkRef("s", "t", "root");
        var at = Instant.parse("2026-11-14T00:00:00Z");
        var scope = new ResourceScope("binding", ResourceType.CLUSTER, "cluster", 0, 1L, "127.0.0.1",
                List.of(new ResourceScope.HostTarget("b", 2), new ResourceScope.HostTarget("a", 1)), 3);
        String digest = BoundScopeCanonicalizer.compute(root, scope, "inventory-stats-cluster-v1", "capture", at);
        assertEquals(64, digest.length());
        assertEquals(digest, BoundScopeCanonicalizer.compute(root, new ResourceScope("binding", ResourceType.CLUSTER, "cluster", 0,
                1L, "127.0.0.1", List.of(new ResourceScope.HostTarget("a", 1), new ResourceScope.HostTarget("b", 2)), 3),
                "inventory-stats-cluster-v1", "capture", at));
        assertNotEquals(digest, BoundScopeCanonicalizer.compute(root, scope, "inventory-stats-cluster-v1", "capture", at.plusSeconds(1)));
        assertNotEquals(digest, BoundScopeCanonicalizer.compute(new WorkRef("s", "other-topic", "root"), scope,
                "inventory-stats-cluster-v1", "capture", at));
        assertNotEquals(digest, BoundScopeCanonicalizer.compute(root, new ResourceScope("binding", ResourceType.CLUSTER, "cluster", 0,
                1L, "127.0.0.1", List.of(new ResourceScope.HostTarget("a", 2), new ResourceScope.HostTarget("b", 2)), 3),
                "inventory-stats-cluster-v1", "capture", at));
    }
}

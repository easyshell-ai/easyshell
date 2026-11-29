package com.easyshell.server.ai.team.execution;

import com.easyshell.server.ai.resource.ResourceScope.HostTarget;
import com.easyshell.server.ai.resource.ResourceType;
import org.junit.jupiter.api.Test;
import java.time.Instant;
import java.util.*;
import static com.easyshell.server.ai.team.execution.TeamExecutionTypes.*;
import static org.junit.jupiter.api.Assertions.*;

class ModelScopeTypesTest {
    private final Instant captured = Instant.parse("2026-11-14T00:00:00Z");
    private final Initiator initiator = new Initiator("1", "127.0.0.1");
    private final BoundReadCaptureRef capture = new BoundReadCaptureRef(1, "capture", "inventory-stats-cluster-v1", "digest", "facts-digest");

    @Test void globalConstructorAndCommonAccessRemainCompatible() {
        ModelScope scope = new NoResourceScope("snapshot", 1, "digest", captured, "session", initiator);
        assertEquals(1, scope.schemaVersion()); assertEquals(initiator, scope.initiator());
        assertThrows(IllegalArgumentException.class, () -> new NoResourceScope("s", 2, "d", captured, "session", initiator));
    }

    @Test void boundScopeRetainsCompleteImmutableCanonicalHostSet() {
        var hosts = new ArrayList<>(List.of(new HostTarget("b", 2), new HostTarget("a", 1)));
        ModelScope scope = bound(ResourceType.CLUSTER, 0, 3, hosts);
        hosts.clear();
        var bound = assertInstanceOf(BoundReadScope.class, scope);
        assertEquals(List.of(new HostTarget("a", 1), new HostTarget("b", 2)), bound.hosts());
        assertThrows(UnsupportedOperationException.class, () -> bound.hosts().clear());
        assertEquals(captured, bound.capturedAt()); assertEquals(capture, bound.capture());
    }

    @Test void rejectsIncompleteIdentityConflictingGenerationsAndDuplicateHosts() {
        assertThrows(IllegalArgumentException.class, () -> bound(ResourceType.HOST, 0, 0, List.of()));
        assertThrows(IllegalArgumentException.class, () -> bound(ResourceType.CLUSTER, 0, 0, List.of()));
        assertThrows(IllegalArgumentException.class, () -> bound(ResourceType.HOST, 1, 1, List.of()));
        assertThrows(IllegalArgumentException.class, () -> bound(ResourceType.CLUSTER, 0, 1,
                List.of(new HostTarget("a", 1), new HostTarget("a", 2))));
        assertThrows(IllegalArgumentException.class, () -> bound(ResourceType.CLUSTER, 0, 1,
                List.of(new HostTarget("a", 1), new HostTarget("a", 1))));
        assertTrue(bound(ResourceType.CLUSTER, 0, 1, List.of()).hosts().isEmpty());
    }

    @Test void codecExpectationsCannotPromoteLegacyGlobalToBound() {
        assertThrows(IllegalArgumentException.class, () -> new ModelScopeCodec.Expected("s", 1, "d", captured, "session", initiator, "resource"));
        assertThrows(IllegalArgumentException.class, () -> new ModelScopeCodec.Expected("s", 2, "d", captured, "session", initiator, null));
    }

    @Test void boundCapabilityDigestMustMatchCaptureReference() {
        assertThrows(IllegalArgumentException.class, () -> new BoundReadScope("s", 2, "different", captured, "session", initiator,
                "resource-agent", ResourceType.CLUSTER, "resource", 0, 1, List.of(), capture));
    }

    private BoundReadScope bound(ResourceType type, long generation, long membership, List<HostTarget> hosts) {
        return new BoundReadScope("snapshot", 2, "digest", captured, "session", initiator,
                "resource-agent", type, "resource", generation, membership, hosts, capture);
    }
}

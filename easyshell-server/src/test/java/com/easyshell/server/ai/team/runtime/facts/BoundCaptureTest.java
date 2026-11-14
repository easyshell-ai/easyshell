package com.easyshell.server.ai.team.runtime.facts;

import com.easyshell.server.ai.team.execution.contract.*;
import com.easyshell.server.ai.team.execution.TeamExecutionTypes.WorkRef;
import com.easyshell.server.ai.resource.*;
import org.junit.jupiter.api.Test;
import java.time.Instant;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;

class BoundCaptureTest {
    @Test void verifiedFactoryRejectsMismatchedTypedDocumentDigestAndScope() {
        var scope = BoundScopeSnapshot.root(new WorkRef("s", "t", "root"), new ResourceScope("r", ResourceType.CLUSTER,
                "1", 0, 7L, "internal", List.of(), 1), "capture", Instant.parse("2026-11-14T00:00:00Z"));
        var facts = new FrozenBoundFacts(1, scope.captureId(), scope.capturedAt().toString(), scope.capabilityDigest(), scope.profile(),
                "COMPLETE", List.of(), new FrozenBoundFacts.Stats(0, 0, 0, 0, null, null, null),
                new FrozenBoundFacts.ClusterFact("1", "cluster", null, 0, List.of()));
        String canonical = BoundCapture.canonicalFactsJson(facts), digest = BoundCapture.digestCanonicalFacts(canonical);
        var capture = BoundCapture.verified(scope, facts, canonical, 1, 2, "current user", digest);
        assertEquals(digest, capture.asCaptureRef().factsDigest());
        assertThrows(IllegalArgumentException.class, () -> BoundCapture.verified(scope, facts, canonical, 1, 2, "current user", "bad"));
        assertThrows(IllegalArgumentException.class, () -> BoundCapture.verified(scope, facts, canonical + "{}", 1, 2, "current user", digest));
        assertThrows(IllegalArgumentException.class, () -> BoundCapture.verified(scope.inherit(new WorkRef("s", "t", "child")),
                facts, canonical, 1, 2, "current user", digest));
    }
}

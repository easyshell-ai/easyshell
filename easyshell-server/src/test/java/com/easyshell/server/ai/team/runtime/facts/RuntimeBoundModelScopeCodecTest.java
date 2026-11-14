package com.easyshell.server.ai.team.runtime.facts;

import com.easyshell.server.ai.resource.*;
import com.easyshell.server.ai.team.execution.ModelScopeCodec;
import com.easyshell.server.ai.team.execution.TeamExecutionTypes.*;
import com.easyshell.server.ai.team.execution.contract.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class RuntimeBoundModelScopeCodecTest {
    @Test void boundRoundTripVerifiesCanonicalDigestAndRejectsUnknownOrDuplicateFields() {
        var codec = new RuntimeBoundModelScopeCodec(new ObjectMapper());
        var root = new WorkRef("s", "t", "root");
        var scope = BoundScopeSnapshot.root(root, new ResourceScope("r", ResourceType.HOST, "h", 2, 7L, "ip",
                List.of(new ResourceScope.HostTarget("h", 2)), 0), "capture", Instant.parse("2026-11-14T00:00:00Z"));
        var ref = new BoundReadCaptureRef(1, "capture", scope.profile(), scope.capabilityDigest(), "a".repeat(64));
        var expected = new ModelScopeCodec.Expected(scope.snapshotId(), 2, scope.capabilityDigest(), scope.capturedAt(), "s", new Initiator("7", "ip"), "r");
        String text = codec.encodeBound(scope, ref);
        assertInstanceOf(BoundReadScope.class, VerifiedScopeDocument.verify(text, expected, codec).scope());
        assertThrows(IllegalArgumentException.class, () -> codec.decodeAndVerify(text.replace("\"documentVersion\":1", "\"documentVersion\":1,\"extra\":1"), expected));
        assertThrows(IllegalArgumentException.class, () -> codec.decodeAndVerify(text.replace("\"documentVersion\":1", "\"documentVersion\":1,\"documentVersion\":1"), expected));
        assertThrows(IllegalArgumentException.class, () -> codec.decodeAndVerify(text.replace("\"generation\":2", "\"generation\":3"), expected));
    }
    @Test void boundRoundTripPreservesSubsecondCaptureTime() {
        var codec = new RuntimeBoundModelScopeCodec(new ObjectMapper());
        var root = new WorkRef("s", "t", "root");
        var at = Instant.parse("2026-11-14T02:12:08.123456789Z");
        var snapshot = BoundScopeSnapshot.root(root, new ResourceScope("r", ResourceType.HOST, "h", 2, 7L, "ip",
                List.of(new ResourceScope.HostTarget("h", 2)), 0), "capture", at);
        var capture = new BoundReadCaptureRef(1, "capture", snapshot.profile(), snapshot.capabilityDigest(), "a".repeat(64));
        var expected = new ModelScopeCodec.Expected(snapshot.snapshotId(), 2, snapshot.capabilityDigest(), at,
                "s", new Initiator("7", "ip"), "r");
        assertInstanceOf(BoundReadScope.class, codec.decodeAndVerify(codec.encodeBound(snapshot, capture), expected));
    }
    @Test void legacyGlobalUsesExactRawDigestAndRejectsAdditionalFields() throws Exception {
        var codec = new RuntimeBoundModelScopeCodec(new ObjectMapper());
        String text = "{\"schemaVersion\":1,\"capability\":\"MODEL_ONLY_NO_RESOURCES\",\"sessionId\":\"s\",\"initiator\":{\"userId\":\"7\",\"sourceIp\":\"ip\"},\"hosts\":[],\"toolsAllowed\":false,\"resourceDiscoveryAllowed\":false}";
        var expected = new ModelScopeCodec.Expected("id", 1, HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(text.getBytes(StandardCharsets.UTF_8))), Instant.now(), "s", new Initiator("7", "ip"), null);
        assertInstanceOf(NoResourceScope.class, codec.decodeAndVerify(text, expected));
        assertThrows(IllegalArgumentException.class, () -> codec.decodeAndVerify(text + "{}", expected));
        assertThrows(IllegalArgumentException.class, () -> codec.decodeAndVerify(text.replace("\"hosts\":[]", "\"hosts\":[],\"extra\":1"), expected));
    }
    @Test void childScopeStrictlyInheritsTheVerifiedRootCapture() {
        var codec = new RuntimeBoundModelScopeCodec(new ObjectMapper());
        var root = new WorkRef("s", "t", "root");
        var snapshot = BoundScopeSnapshot.root(root, new ResourceScope("r", ResourceType.CLUSTER, "c", 0, 7L, "ip",
                List.of(new ResourceScope.HostTarget("h", 3)), 9), "capture", Instant.parse("2026-11-14T00:00:00Z"));
        var capture = new BoundReadCaptureRef(1, "capture", snapshot.profile(), snapshot.capabilityDigest(), "b".repeat(64));
        var expected = new ModelScopeCodec.Expected(snapshot.snapshotId(), 2, snapshot.capabilityDigest(), snapshot.capturedAt(), "s", new Initiator("7", "ip"), "r");
        String rootJson = codec.encodeBound(snapshot, capture);
        String childJson = codec.inheritBound(rootJson, expected, new WorkRef("s", "t", "child"), "child-snapshot");
        var childExpected = new ModelScopeCodec.Expected("child-snapshot", 2, snapshot.capabilityDigest(), snapshot.capturedAt(), "s", expected.initiator(), "r");
        var child = (BoundReadScope) VerifiedScopeDocument.verify(childJson, childExpected, codec).scope();
        assertEquals(snapshot.capabilityDigest(), child.digest());
        assertEquals(snapshot.capturedAt(), child.capturedAt());
        assertEquals(snapshot.authorizationScope().hosts(), child.hosts());
        assertTrue(childJson.contains("\"parentSnapshotId\":\"" + snapshot.snapshotId() + "\""));
        assertThrows(IllegalArgumentException.class, () -> codec.inheritBound(childJson, childExpected,
                new WorkRef("s", "t", "grandchild"), "grandchild-snapshot"));
    }
}

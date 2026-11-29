package com.easyshell.server.ai.team.runtime.facts;

import com.easyshell.server.ai.team.execution.ModelScopeCodec;
import com.easyshell.server.ai.team.execution.TeamExecutionTypes.*;
import com.easyshell.server.ai.team.execution.contract.BoundScopeSnapshot;
import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.json.JsonMapper;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;

/** Sole strict document codec for legacy global V1 and canonical bound V2. No current resource lookup. */
public final class RuntimeBoundModelScopeCodec implements ModelScopeCodec {
    public record BoundDocument(int documentVersion, BoundScopeSnapshot snapshot, BoundReadCaptureRef capture) {}
    private final ObjectMapper json;
    public RuntimeBoundModelScopeCodec(ObjectMapper mapper) {
        Objects.requireNonNull(mapper);
        json = JsonMapper.builder(JsonFactory.builder().enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).build())
                .findAndAddModules().enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES,
                        DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                .disable(MapperFeature.ALLOW_COERCION_OF_SCALARS)
                .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS).build();
    }
    public String encodeBound(BoundScopeSnapshot snapshot, BoundReadCaptureRef capture) {
        try { return json.writeValueAsString(new BoundDocument(1, snapshot, capture)); }
        catch (Exception invalid) { throw invalid(); }
    }
    @Override public String inheritBound(String rootJson, Expected rootExpected,
            com.easyshell.server.ai.team.execution.TeamExecutionTypes.WorkRef child, String childSnapshotId) {
        var verified = decodeAndVerify(rootJson, rootExpected);
        if (!(verified instanceof BoundReadScope scope)
                || !scope.sessionId().equals(child.sessionId())) throw invalid();
        try {
            var document = json.readValue(rootJson, BoundDocument.class);
            var parent = document.snapshot();
            if (!parent.root().equals(parent.work()) || !parent.root().sessionId().equals(child.sessionId())
                    || !parent.root().topicId().equals(child.topicId())) throw invalid();
            var inherited = new BoundScopeSnapshot(2, childSnapshotId, parent.snapshotId(), parent.root(), child,
                    parent.authorizationScope(), parent.profile(), parent.captureId(), parent.capturedAt(),
                    parent.capability(), false, false, parent.capabilityDigest());
            inherited.requireFullInheritance(parent);
            return encodeBound(inherited,
                    document.capture());
        } catch (Exception invalid) { throw invalid(); }
    }
    @Override public ModelScope decodeAndVerify(String text, Expected expected) {
        try {
            if (text == null || text.getBytes(StandardCharsets.UTF_8).length > 65_536) throw invalid();
            var tree = json.readTree(text);
            if (expected.schemaVersion() == 1) {
                exact(tree, Set.of("schemaVersion", "capability", "sessionId", "initiator", "hosts", "toolsAllowed", "resourceDiscoveryAllowed"));
                exact(tree.get("initiator"), Set.of("userId", "sourceIp"));
                check(tree.path("schemaVersion").isIntegralNumber() && tree.path("schemaVersion").intValue() == 1
                        && "MODEL_ONLY_NO_RESOURCES".equals(tree.path("capability").textValue())
                        && expected.sessionId().equals(tree.path("sessionId").textValue())
                        && tree.path("hosts").isArray() && tree.path("hosts").isEmpty()
                        && tree.path("toolsAllowed").isBoolean() && !tree.path("toolsAllowed").booleanValue()
                        && tree.path("resourceDiscoveryAllowed").isBoolean() && !tree.path("resourceDiscoveryAllowed").booleanValue()
                        && tree.get("initiator").equals(json.valueToTree(expected.initiator()))
                        && expected.bindingResourceAgentId() == null && sha(text).equals(expected.digest()));
                return new NoResourceScope(expected.snapshotId(), 1, expected.digest(), expected.capturedAt(), expected.sessionId(), expected.initiator());
            }
            exact(tree, Set.of("documentVersion", "snapshot", "capture"));
            exact(tree.get("snapshot"), Set.of("schemaVersion", "snapshotId", "parentSnapshotId", "root", "work",
                    "authorizationScope", "profile", "captureId", "capturedAt", "capability", "toolsAllowed",
                    "resourceDiscoveryAllowed", "capabilityDigest"));
            for (String key : List.of("root", "work")) exact(tree.path("snapshot").get(key), Set.of("sessionId", "topicId", "workItemId"));
            exact(tree.path("snapshot").get("authorizationScope"), Set.of("resourceAgentId", "resourceType", "resourceId",
                    "resourceGeneration", "userId", "sourceIp", "hosts", "membershipRevision"));
            var hosts = tree.path("snapshot").path("authorizationScope").path("hosts");
            check(hosts.isArray());
            for (var host : hosts) exact(host, Set.of("hostId", "generation"));
            exact(tree.get("capture"), Set.of("factsSchemaVersion", "captureId", "profile", "capabilityDigest", "factsDigest"));
            check(tree.path("snapshot").path("toolsAllowed").isBoolean()
                    && tree.path("snapshot").path("resourceDiscoveryAllowed").isBoolean());
            var document = json.treeToValue(tree, BoundDocument.class);
            var s = document.snapshot(); var c = document.capture();
            check(expected.schemaVersion() == 2 && document.documentVersion() == 1 && s != null && c != null && s.schemaVersion() == 2
                    && expected.snapshotId().equals(s.snapshotId()) && expected.digest().equals(s.capabilityDigest())
                    && expected.capturedAt().equals(s.capturedAt()) && expected.sessionId().equals(s.work().sessionId())
                    && expected.bindingResourceAgentId().equals(s.authorizationScope().resourceAgentId())
                    && Long.toString(s.authorizationScope().userId()).equals(expected.initiator().userId())
                    && Objects.equals(s.authorizationScope().sourceIp(), expected.initiator().sourceIp())
                    && s.captureId().equals(c.captureId()) && s.profile().equals(c.profile())
                    && s.capabilityDigest().equals(c.capabilityDigest()) && c.factsDigest().matches("[0-9a-f]{64}"));
            var r = s.authorizationScope();
            return new BoundReadScope(s.snapshotId(), 2, s.capabilityDigest(), s.capturedAt(), expected.sessionId(), expected.initiator(),
                    r.resourceAgentId(), r.resourceType(), r.resourceId(), r.resourceGeneration(), r.membershipRevision(), r.hosts(), c);
        } catch (Exception invalid) { throw invalid(); }
    }
    private static void exact(JsonNode node, Set<String> keys) {
        check(node != null && node.isObject()); Set<String> actual = new HashSet<>(); node.fieldNames().forEachRemaining(actual::add);
        check(actual.equals(keys));
    }
    private static String sha(String value) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
    }
    private static void check(boolean ok) { if (!ok) throw invalid(); }
    private static IllegalArgumentException invalid() { return new IllegalArgumentException("INVALID_MODEL_SCOPE_DOCUMENT"); }
}

package com.easyshell.server.ai.team.execution.contract;

import com.easyshell.server.ai.team.execution.TeamExecutionTypes.BoundReadCaptureRef;
import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.json.JsonMapper;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;

/** Validated immutable capture, not proof of current resource eligibility. No unchecked JSON constructor. */
public final class BoundCapture {
    private static final ObjectMapper JSON = JsonMapper.builder(JsonFactory.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).build())
            .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .disable(MapperFeature.ALLOW_COERCION_OF_SCALARS).enable(MapperFeature.SORT_PROPERTIES_ALPHABETICALLY)
            .enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS).build();
    private final BoundScopeSnapshot scope;
    private final FrozenBoundFacts facts;
    private final String filteredFactsJson;
    private final long sourceMessageId, sourceMessageSeq;
    private final String currentUserText, factsDigest;
    private BoundCapture(BoundScopeSnapshot scope, FrozenBoundFacts facts, String text, long message, long seq, String user, String digest) {
        this.scope = scope; this.facts = facts; this.filteredFactsJson = text; this.sourceMessageId = message;
        this.sourceMessageSeq = seq; this.currentUserText = user; this.factsDigest = digest;
    }
    /** Input must already have crossed the shared masking boundary. This factory verifies integrity, not sanitization provenance. */
    public static BoundCapture verified(BoundScopeSnapshot scope, FrozenBoundFacts facts, String canonicalJson,
            long sourceMessageId, long sourceMessageSeq, String currentUserText, String factsDigest) {
        try {
            Objects.requireNonNull(scope); Objects.requireNonNull(facts);
            check(scope.root().equals(scope.work()) && facts.schemaVersion() == 1 && sourceMessageId > 0 && sourceMessageSeq > 0
                    && currentUserText != null && !currentUserText.isBlank() && currentUserText.length() <= 16_000
                    && scope.captureId().equals(facts.captureId()) && scope.capturedAt().toString().equals(facts.capturedAt())
                    && scope.capabilityDigest().equals(facts.capabilityDigest()) && scope.profile().equals(facts.profile())
                    && "COMPLETE".equals(facts.completeness()) && facts.hosts().size() <= 128
                    && facts.hosts().size() == scope.authorizationScope().hosts().size());
            for (int n = 0; n < facts.hosts().size(); n++) {
                var fact = facts.hosts().get(n); var target = scope.authorizationScope().hosts().get(n);
                check(("host-" + n).equals(fact.factId()) && target.hostId().equals(fact.hostRef()) && target.generation() == fact.generation());
                check(fact.status() != null && fact.status() >= 0 && fact.status() <= 2);
                fields(fact.hostRef(), fact.hostname(), fact.ip(), fact.os(), fact.arch());
                metric(fact.cpu()); metric(fact.memory()); metric(fact.disk());
            }
            var hosts = facts.hosts();
            check(new FrozenBoundFacts.Stats(hosts.size(), count(hosts, 1), count(hosts, 0), count(hosts, 2),
                    average(hosts.stream().map(FrozenBoundFacts.HostFact::cpu).toList()),
                    average(hosts.stream().map(FrozenBoundFacts.HostFact::memory).toList()),
                    average(hosts.stream().map(FrozenBoundFacts.HostFact::disk).toList())).equals(facts.stats()));
            if (scope.authorizationScope().resourceType() == com.easyshell.server.ai.resource.ResourceType.HOST) check(facts.cluster() == null);
            else {
                var cluster = Objects.requireNonNull(facts.cluster());
                check(scope.authorizationScope().resourceId().equals(cluster.clusterRef()) && cluster.hostCount() == hosts.size()
                        && cluster.members().equals(hosts.stream().map(h -> new FrozenBoundFacts.Member(h.hostRef(), h.generation())).toList()));
                fields(cluster.clusterRef(), cluster.name(), cluster.description());
            }
            check(facts.equals(JSON.readValue(canonicalJson, FrozenBoundFacts.class))
                    && canonicalFactsJson(facts).equals(canonicalJson) && canonicalJson.getBytes(StandardCharsets.UTF_8).length <= 65_536
                    && digestCanonicalFacts(canonicalJson).equals(factsDigest));
            return new BoundCapture(scope, facts, canonicalJson, sourceMessageId, sourceMessageSeq, currentUserText, factsDigest);
        } catch (Exception invalid) { throw new IllegalArgumentException("INVALID_BOUND_CAPTURE"); }
    }
    public static String canonicalFactsJson(FrozenBoundFacts facts) {
        try { return JSON.writeValueAsString(facts); }
        catch (Exception invalid) { throw new IllegalArgumentException("INVALID_BOUND_FACTS"); }
    }
    /** Sole facts digest algorithm; digest field is outside the hashed document. */
    public static String digestCanonicalFacts(String canonicalJson) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(canonicalJson.getBytes(StandardCharsets.UTF_8))); }
        catch (Exception invalid) { throw new IllegalArgumentException("INVALID_BOUND_FACTS"); }
    }
    private static void check(boolean ok) { if (!ok) throw new IllegalArgumentException(); }
    private static void fields(String... values) { for (var value : values) check(value == null || value.length() <= 1024); }
    private static void metric(Double value) { check(value == null || Double.isFinite(value) && value >= 0 && value <= 100); }
    private static long count(List<FrozenBoundFacts.HostFact> hosts, int status) { return hosts.stream().filter(h -> h.status() == status).count(); }
    private static Double average(List<Double> values) { var a = values.stream().filter(Objects::nonNull).mapToDouble(Double::doubleValue).average(); return a.isPresent() ? a.getAsDouble() : null; }
    public BoundScopeSnapshot scope() { return scope; }
    public FrozenBoundFacts facts() { return facts; }
    public String filteredFactsJson() { return filteredFactsJson; }
    public long sourceMessageId() { return sourceMessageId; }
    public long sourceMessageSeq() { return sourceMessageSeq; }
    public String currentUserText() { return currentUserText; }
    public String factsDigest() { return factsDigest; }
    public BoundReadCaptureRef asCaptureRef() {
        return new BoundReadCaptureRef(facts.schemaVersion(), facts.captureId(), facts.profile(), scope.capabilityDigest(), factsDigest);
    }
}

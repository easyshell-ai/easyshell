package com.easyshell.server.ai.team.runtime.facts;

import com.easyshell.server.ai.team.execution.contract.*;

import com.easyshell.server.ai.model.entity.*;
import com.easyshell.server.ai.resource.*;
import com.easyshell.server.ai.team.entity.*;
import com.easyshell.server.ai.tool.scope.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.persistence.EntityManager;
import org.springframework.transaction.*;
import org.springframework.transaction.support.*;
import java.nio.charset.StandardCharsets;
import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.MapperFeature;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.json.JsonMapper;
import java.time.Clock;
import java.util.*;
import static com.easyshell.server.ai.team.entity.TeamTypes.*;

/** One bounded local read capture. No bean, model/provider, historical messages or resource repository access. */
public final class DefaultBoundFactsCollector implements BoundFactsCollector {
    private final EntityManager em;
    private final BoundFactsPorts.Resources resources;
    private final ScopedResourceReader reader;
    private final ScopedToolOutput output;
    private final ObjectMapper json;
    private final Clock clock;
    private final TransactionTemplate mandatory;
    public DefaultBoundFactsCollector(EntityManager em, BoundFactsPorts.Resources resources, ScopedResourceReader transactionalReader,
            ScopedToolOutput output, ObjectMapper json, Clock clock, PlatformTransactionManager transactions) {
        this.em = Objects.requireNonNull(em); this.resources = Objects.requireNonNull(resources);
        this.reader = Objects.requireNonNull(transactionalReader); this.output = Objects.requireNonNull(output);
        Objects.requireNonNull(json);
        this.json = JsonMapper.builder(JsonFactory.builder().enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).build())
                .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                .disable(MapperFeature.ALLOW_COERCION_OF_SCALARS)
                .enable(MapperFeature.SORT_PROPERTIES_ALPHABETICALLY)
                .enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS).build();
        this.clock = Objects.requireNonNull(clock);
        mandatory = new TransactionTemplate(Objects.requireNonNull(transactions));
        mandatory.setPropagationBehavior(TransactionDefinition.PROPAGATION_MANDATORY);
        mandatory.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    }
    @Override public BoundCapture capture(Request request) {
        return mandatory.execute(status -> collect(request));
    }
    private BoundCapture collect(Request r) {
        long started = System.nanoTime();
        check(TransactionSynchronizationManager.isActualTransactionActive() && !TransactionSynchronizationManager.isCurrentTransactionReadOnly());
        check(r != null && r.actualUserId() > 0 && r.currentUserMessageId() > 0 && r.root() != null);
        var session = em.find(AiChatSession.class, r.root().sessionId());
        var topic = em.find(AiTeamTopic.class, r.root().topicId());
        var message = em.find(AiChatMessage.class, r.currentUserMessageId());
        check(session != null && session.getRuntimeMode() == RuntimeMode.CONSULTATION_V1 && session.getArchivedAt() == null
                && session.getTeamEnabledAt() != null && Objects.equals(session.getResourceAgentId(), r.bindingResourceAgentId())
                && r.bindingResourceAgentId() != null && topic != null && topic.getState() == TopicState.OPEN
                && session.getId().equals(topic.getSessionId()));
        check(message != null && session.getId().equals(message.getSessionId()) && topic.getId().equals(message.getTopicId())
                && message.getKind() == MessageKind.TEXT && message.getSenderKind() == ActorKind.USER
                && message.getProvenanceType() == ProvenanceType.USER_SUBMISSION
                && Objects.equals(message.getSenderUserId(), r.actualUserId()) && Objects.equals(message.getInitiatorUserId(), r.actualUserId())
                && Objects.equals(message.getMessageSeq(), session.getLastMessageSeq()) && message.getReceptionOperationId() != null);
        check(UUID.nameUUIDFromBytes(("team-root:" + session.getId() + ":" + message.getReceptionOperationId())
                .getBytes(StandardCharsets.UTF_8)).toString().equals(r.root().workItemId()));
        var reception = em.find(AiTeamReceptionOperation.class, message.getReceptionOperationId());
        check(reception != null && reception.getStatus() == ReceptionStatus.ACCEPTED && reception.getOperationType() == OperationType.SEND_MESSAGE
                && session.getId().equals(reception.getSessionId()) && Objects.equals(reception.getRequesterUserId(), r.actualUserId())
                && reception.getApplyDeadlineAt() != null && reception.getApplyDeadlineAt().toInstant(java.time.ZoneOffset.UTC).isAfter(clock.instant()));
        // Caller acquired this scope before reception/gate/root locks. Never first-resolve here.
        var scope = r.preacquiredScope();
        check(scope != null && scope.resourceAgentId().equals(r.bindingResourceAgentId()) && scope.userId() == r.actualUserId()
                && Objects.equals(scope.sourceIp(), r.sourceIp()) && scope.hosts().size() <= 128);
        resources.requireExactReadScopeInCurrentTransaction(scope);
        return resources.withCurrentScopeInCurrentTransaction(scope, locked -> {
            check(scope.equals(locked));
            var context = new AiToolContext(r.actualUserId(), r.sourceIp(), session.getId(), new AiToolContext.Resource(scope));
            var inventory = reader.listHosts(context);
            check(inventory.size() == scope.hosts().size());
            var hosts = new ArrayList<FrozenBoundFacts.HostFact>();
            for (int n = 0; n < inventory.size(); n++) {
                var h = inventory.get(n); var target = scope.hosts().get(n);
                check(target.hostId().equals(h.id()) && target.generation() == h.generation());
                fields(h.id(), h.hostname(), h.ip(), h.os(), h.arch());
                metric(h.cpuUsage()); metric(h.memUsage()); metric(h.diskUsage());
                check(h.status() != null && h.status() >= 0 && h.status() <= 2);
                hosts.add(new FrozenBoundFacts.HostFact("host-" + n, h.id(), h.generation(), h.hostname(), h.ip(), h.os(), h.arch(),
                        h.status(), h.cpuUsage(), h.memUsage(), h.diskUsage()));
            }
            var stats = new FrozenBoundFacts.Stats(hosts.size(), count(hosts, 1), count(hosts, 0), count(hosts, 2),
                    average(hosts.stream().map(FrozenBoundFacts.HostFact::cpu).toList()),
                    average(hosts.stream().map(FrozenBoundFacts.HostFact::memory).toList()), average(hosts.stream().map(FrozenBoundFacts.HostFact::disk).toList()));
            FrozenBoundFacts.ClusterFact cluster = null;
            if (scope.resourceType() == ResourceType.CLUSTER) {
                var c = reader.getClusterDetail(context, Long.valueOf(scope.resourceId())); fields(c.name(), c.description());
                check(c.id().toString().equals(scope.resourceId()) && c.hostCount() == hosts.size()
                        && c.hosts().stream().map(m -> new ResourceScope.HostTarget(m.hostId(), m.generation())).toList().equals(scope.hosts()));
                cluster = new FrozenBoundFacts.ClusterFact(c.id().toString(), c.name(), c.description(), c.hostCount(),
                        c.hosts().stream().map(m -> new FrozenBoundFacts.Member(m.hostId(), m.generation())).toList());
            }
            var snapshot = BoundScopeSnapshot.root(r.root(), scope, UUID.randomUUID().toString(),
                    clock.instant().truncatedTo(java.time.temporal.ChronoUnit.MICROS));
            var raw = new FrozenBoundFacts(1, snapshot.captureId(), snapshot.capturedAt().toString(), snapshot.capabilityDigest(),
                    snapshot.profile(), "COMPLETE", hosts, stats, cluster);
            String filtered = output.encode(raw);
            check(filtered.getBytes(StandardCharsets.UTF_8).length <= 65_536);
            FrozenBoundFacts safe;
            try { safe = json.readValue(filtered, FrozenBoundFacts.class); }
            catch (Exception invalid) { throw invalid(); }
            validateFiltered(raw, safe);
            String canonical;
            String factsDigest;
            try {
                canonical = BoundCapture.canonicalFactsJson(safe);
                check(canonical.getBytes(StandardCharsets.UTF_8).length <= 65_536);
                factsDigest = BoundCapture.digestCanonicalFacts(canonical);
            } catch (Exception invalid) { throw invalid(); }
            String userJson = output.encode(Map.of("text", message.getContent()));
            String userText;
            try { userText = json.readTree(userJson).path("text").textValue(); }
            catch (Exception invalid) { throw invalid(); }
            check(userText != null && userText.length() <= 16_000);
            check(System.nanoTime() - started <= java.time.Duration.ofSeconds(5).toNanos());
            resources.requireExactReadScopeInCurrentTransaction(scope);
            return BoundCapture.verified(snapshot, safe, canonical, message.getId(), message.getMessageSeq(), userText, factsDigest);
        });
    }
    private static void validateFiltered(FrozenBoundFacts before, FrozenBoundFacts after) {
        check(after != null && after.schemaVersion() == 1 && before.captureId().equals(after.captureId()) && before.capturedAt().equals(after.capturedAt())
                && before.capabilityDigest().equals(after.capabilityDigest()) && before.profile().equals(after.profile())
                && "COMPLETE".equals(after.completeness()) && before.stats().equals(after.stats()) && before.hosts().size() == after.hosts().size());
        for (int n = 0; n < before.hosts().size(); n++) {
            var a = before.hosts().get(n); var b = after.hosts().get(n);
            check(a.factId().equals(b.factId()) && a.hostRef().equals(b.hostRef()) && a.generation() == b.generation()
                    && Objects.equals(a.status(), b.status()) && Objects.equals(a.cpu(), b.cpu())
                    && Objects.equals(a.memory(), b.memory()) && Objects.equals(a.disk(), b.disk()));
            fields(b.hostRef(), b.hostname(), b.ip(), b.os(), b.arch());
        }
        check((before.cluster() == null) == (after.cluster() == null));
        if (before.cluster() != null) {
            check(before.cluster().clusterRef().equals(after.cluster().clusterRef()) && before.cluster().members().equals(after.cluster().members())
                    && before.cluster().hostCount() == after.cluster().hostCount()); fields(after.cluster().name(), after.cluster().description());
        }
    }
    private static long count(List<FrozenBoundFacts.HostFact> hosts, int status) { return hosts.stream().filter(h -> h.status() == status).count(); }
    private static Double average(List<Double> values) { var a = values.stream().filter(Objects::nonNull).mapToDouble(Double::doubleValue).average(); return a.isPresent() ? a.getAsDouble() : null; }
    private static void fields(String... fields) { for (String s : fields) check(s == null || s.length() <= 1024); }
    private static void metric(Double value) { check(value == null || Double.isFinite(value) && value >= 0 && value <= 100); }
    private static void check(boolean ok) { if (!ok) throw invalid(); }
    private static IllegalStateException invalid() { return new IllegalStateException("BOUND_FACTS_CAPTURE_REJECTED"); }
}

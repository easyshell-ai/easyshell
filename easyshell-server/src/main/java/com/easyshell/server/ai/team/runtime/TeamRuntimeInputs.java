package com.easyshell.server.ai.team.runtime;

import com.easyshell.server.ai.model.entity.AiChatMessage;
import com.easyshell.server.ai.model.entity.AiChatSession;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.ai.team.entity.*;
import com.easyshell.server.ai.team.execution.TeamExecutionDependencies.ModelInputs;
import com.easyshell.server.ai.team.execution.TeamExecutionTypes.*;
import com.easyshell.server.ai.team.model.TeamModelAdapter;
import com.easyshell.server.ai.team.model.FixedModelConfiguration;
import com.easyshell.server.ai.team.model.FixedModelConfigurationDigest;
import com.easyshell.server.ai.team.model.TeamBudgetMode;
import com.easyshell.server.ai.team.model.InputCountStatus;
import com.easyshell.server.ai.team.worker.TrustedRequestResolver;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.persistence.EntityManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.*;
import java.util.*;
import static com.easyshell.server.ai.team.entity.TeamTypes.*;
import static com.easyshell.server.ai.team.runtime.TeamRuntimePolicy.*;
import static com.easyshell.server.ai.team.runtime.RuntimeInputStore.InputSnapshot;

/** Transactional durable bridge. No annotations/beans, scheduler, provider factory or network access. */
public final class TeamRuntimeInputs implements ModelInputs, TrustedRequestResolver {
    private static final int MAX_TURNS = 100;
    private static final int MAX_CHARACTERS = 64_000;
    private final EntityManager em;
    private final RuntimeInputStore store;
    private final TeamRuntimePolicy policy;
    private final RuntimeTrustedCatalog catalog;
    private final SensitiveDataFilter filter;
    private final ObjectMapper json;
    private final Clock clock;
    private final TransactionTemplate reads;

    /** Read entry points own short transactions; capture/bind must join the caller's write transaction. */
    public TeamRuntimeInputs(EntityManager em, RuntimeInputStore store, TeamRuntimePolicy policy,
            RuntimeTrustedCatalog catalog, SensitiveDataFilter filter, ObjectMapper json, Clock clock,
            PlatformTransactionManager transactions) {
        this.em = Objects.requireNonNull(em); this.store = Objects.requireNonNull(store);
        this.policy = Objects.requireNonNull(policy); this.catalog = Objects.requireNonNull(catalog);
        this.filter = Objects.requireNonNull(filter); this.json = Objects.requireNonNull(json);
        this.clock = Objects.requireNonNull(clock);
        reads = new TransactionTemplate(Objects.requireNonNull(transactions)); reads.setReadOnly(true);
    }

    /** Fixed role text is deployment controlled and NON-sensitive; no arbitrary original prompt API. */
    public record InputDocument(String systemPrompt, List<TeamModelAdapter.Turn> turns) {
        public InputDocument { turns = List.copyOf(turns); }
    }

    /** Called after admitWork, before APPLIED, in the locked USER send transaction. */
    public InputSnapshot capture(WorkRef work, long sourceMessageId) {
        transaction(); policy.requireEnabled();
        require(!TransactionSynchronizationManager.isCurrentTransactionReadOnly(), "RUNTIME_WRITE_TRANSACTION_REQUIRED");
        var w = work(work);
        require(w.getState() == ExecutionState.QUEUED && w.getActiveRunId() == null, "INVALID_TRANSITION");
        var source = em.find(AiChatMessage.class, sourceMessageId);
        require(source != null && work.sessionId().equals(source.getSessionId())
                && work.topicId().equals(source.getTopicId()) && source.getMessageSeq() != null
                && source.getProvenanceType() == ProvenanceType.USER_SUBMISSION
                && source.getSenderKind() == ActorKind.USER && source.getKind() == MessageKind.TEXT
                && Objects.equals(w.getInitiatorUserId(), source.getSenderUserId())
                && Objects.equals(w.getInitiatorUserId(), source.getInitiatorUserId()), "INVALID_SOURCE_MESSAGE");
        var reception = em.find(AiTeamReceptionOperation.class, source.getReceptionOperationId());
        String expectedWork = UUID.nameUUIDFromBytes(("team-root:" + work.sessionId() + ":"
                + source.getReceptionOperationId()).getBytes(StandardCharsets.UTF_8)).toString();
        require(reception != null && reception.getStatus() == ReceptionStatus.ACCEPTED
                && reception.getOperationType() == OperationType.SEND_MESSAGE
                && work.sessionId().equals(reception.getSessionId())
                && Objects.equals(w.getInitiatorUserId(), reception.getRequesterUserId())
                && expectedWork.equals(work.workItemId()), "INVALID_SOURCE_MESSAGE");
        require(reception.getApplyDeadlineAt() != null
                && reception.getApplyDeadlineAt().toInstant(ZoneOffset.UTC).isAfter(clock.instant()), "RECEPTION_EXPIRED");
        var s = em.find(AiChatSession.class, work.sessionId());
        require(s != null && Objects.equals(s.getLastMessageSeq(), source.getMessageSeq()), "SOURCE_NOT_CURRENT");
        var speaker = speaker(w);
        policy.requireCoordinator(s, em.find(AiTeamTopic.class, work.topicId()), w.getInitiatorUserId());
        var template = catalog.template(COORDINATOR_TEMPLATE).orElseThrow(() -> failure("TEMPLATE_UNAVAILABLE"));
        var config = catalog.configuration(template.ref()).orElseThrow(() -> failure("FIXED_CONFIGURATION_UNAVAILABLE"));
        FixedModelConfigurationDigest.requireValid(config);
        require(catalog.credentialAvailable(config.credential()), "CREDENTIAL_VERSION_UNAVAILABLE");
        var rows = em.createQuery("select m from AiChatMessage m where m.sessionId = :session and m.topicId = :topic "
                        + "and m.messageSeq <= :cutoff order by m.messageSeq desc", AiChatMessage.class)
                .setParameter("session", work.sessionId()).setParameter("topic", work.topicId())
                .setParameter("cutoff", source.getMessageSeq()).setMaxResults(MAX_TURNS).getResultList();
        var ordered = new ArrayList<>(rows);
        ordered.removeIf(m -> !work.sessionId().equals(m.getSessionId()) || !work.topicId().equals(m.getTopicId())
                || m.getMessageSeq() == null || m.getMessageSeq() > source.getMessageSeq());
        Collections.reverse(ordered);
        List<TeamModelAdapter.Turn> turns = new ArrayList<>();
        for (var m : ordered) {
            TeamModelAdapter.Role role;
            if (m.getKind() == MessageKind.TEXT && m.getSenderKind() == ActorKind.USER
                    && m.getProvenanceType() == ProvenanceType.USER_SUBMISSION
                    && m.getSenderUserId() != null) role = TeamModelAdapter.Role.USER;
            else if (trustedAgentResult(m)) role = TeamModelAdapter.Role.ASSISTANT;
            else continue;
            turns.add(new TeamModelAdapter.Turn(role, filter.filter(m.getContent())));
        }
        require(!turns.isEmpty() && turns.get(turns.size() - 1).role() == TeamModelAdapter.Role.USER && !ordered.isEmpty()
                && Objects.equals(ordered.get(ordered.size() - 1).getId(), source.getId()), "INVALID_HISTORY");
        var document = new InputDocument(filter.filter(template.nonSensitiveSystemPrompt()), turns);
        bounded(document);
        boolean strict = w.getBudgetMode() == TeamBudgetMode.STRICT;
        String counterId = strict ? catalog.counter(config).orElseThrow(() -> failure("TOKEN_COUNTER_UNAVAILABLE")).id() : null;
        Long inputTokens = strict ? count(config, document, counterId) : null;
        Long maxInput = strict ? policy.options().maxInputTokens() : null;
        int output = config.maxOutputTokens();
        require(output <= policy.options().maxOutputTokens(), "BUDGET_EXHAUSTED");
        require(!strict || inputTokens <= maxInput && Math.addExact(inputTokens, output) <= w.getMaxTokens(), "BUDGET_EXHAUSTED");
        String configJson = encode(config), inputJson = encode(document);
        var draft = new InputSnapshot(UUID.randomUUID().toString(), work.sessionId(), work.topicId(), work.workItemId(),
                source.getId(), source.getMessageSeq(), speaker.participantId(), speaker.agentIdentityId(), template.ref(),
                template.version(), 1, configJson, 1, inputJson, "", config.configurationDigest(), counterId, inputTokens,
                maxInput, (long) output, Math.min(config.overallTimeout().toMillis(), policy.options().rootTimeout().toMillis()), LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC), w.getBudgetMode(), strict ? InputCountStatus.COUNTED : InputCountStatus.UNKNOWN);
        var snapshot = withDigest(draft, inputDigest(draft));
        require(store.findByWork(work).isEmpty(), "INPUT_ALREADY_CAPTURED");
        store.insert(snapshot);
        return snapshot;
    }

    /** Historical authorship, not current execution eligibility. Never reads process_data/private reasoning. */
    private boolean trustedAgentResult(AiChatMessage message) {
        if (message.getKind() != MessageKind.RESULT || message.getSenderKind() != ActorKind.AGENT
                || message.getProvenanceType() != ProvenanceType.AGENT_RUN || message.getWorkItemId() == null
                || message.getRunId() == null || message.getCallId() == null || message.getSenderParticipantId() == null
                || message.getSenderAgentIdentityId() == null || message.getSenderUserId() != null
                || message.getSenderProducer() != null) return false;
        var call = em.find(AiTeamCall.class, message.getCallId());
        if (call == null || call.getCallKind() != CallKind.MODEL || call.getStatus() != CallStatus.SUCCEEDED
                || !message.getSessionId().equals(call.getSessionId()) || !message.getTopicId().equals(call.getTopicId())
                || !message.getWorkItemId().equals(call.getWorkItemId()) || !message.getRunId().equals(call.getRunId())
                || !message.getSenderParticipantId().equals(call.getSpeakerParticipantId())
                || !message.getSenderAgentIdentityId().equals(call.getSpeakerAgentIdentityId())) return false;
        var run = em.find(AiTeamRun.class, message.getRunId());
        var priorWork = em.find(AiTeamWorkItem.class, message.getWorkItemId());
        if (run == null || priorWork == null || !message.getSessionId().equals(run.getSessionId())
                || !message.getTopicId().equals(run.getTopicId()) || !message.getWorkItemId().equals(run.getWorkItemId())
                || !message.getSessionId().equals(priorWork.getSessionId()) || !message.getTopicId().equals(priorWork.getTopicId())
                || !Objects.equals(call.getScopeSnapshotId(), priorWork.getScopeSnapshotId())
                || !Objects.equals(message.getInitiatorUserId(), priorWork.getInitiatorUserId())) return false;
        var participant = em.find(AiTeamParticipant.class, message.getSenderParticipantId());
        var identity = em.find(AiTeamIdentity.class, message.getSenderAgentIdentityId());
        return participant != null && identity != null && participant.getKind() == ParticipantKind.AGENT
                && participant.getAgentIdentityKind() == IdentityKind.PROFESSIONAL && participant.getResourceAgentId() == null
                && message.getSessionId().equals(participant.getSessionId())
                && identity.getId().equals(participant.getAgentIdentityId()) && identity.getKind() == IdentityKind.PROFESSIONAL
                && identity.getResourceAgentId() == null;
    }

    @Override public Prepared prepare(Lease lease) {
        return reads.execute(status -> prepareInTransaction(lease));
    }
    private Prepared prepareInTransaction(Lease lease) {
        transaction(); policy.requireEnabled();
        var w = lease(lease, true);
        var snapshot = snapshot(w);
        require(w.getBudgetMode() == TeamBudgetMode.ACTUAL_USAGE || snapshot.reservedTokens() <= Math.subtractExact(Math.subtractExact(w.getMaxTokens(),
                w.getConsumedTokens()), w.getReservedTokens()), "BUDGET_EXHAUSTED");
        return new Prepared(snapshot.configurationRef(), snapshot.id(), snapshot.inputDigest(),
                snapshot.reservedTokens(), snapshot.maxOutputTokens(), snapshot.budgetMode());
    }

    /** MANDATORY before Call INSERT. Never requires a Call row and never echoes an unverified inputRef. */
    @Override public String bind(CallRef call, String configRef, String inputRef, String digest,
            long reservedTokens, long maxOutputTokens) {
        transaction(); policy.requireEnabled();
        var w = work(call.run().work());
        require(w.getState() == ExecutionState.RUNNING && call.run().runId().equals(w.getActiveRunId()), "RELATION_MISMATCH");
        var run = em.find(AiTeamRun.class, call.run().runId());
        require(run != null && run.getState() == ExecutionState.RUNNING && w.getId().equals(run.getWorkItemId())
                && w.getSessionId().equals(run.getSessionId()) && w.getTopicId().equals(run.getTopicId()), "RELATION_MISMATCH");
        var snapshot = snapshot(w);
        exact(snapshot, configRef, inputRef, digest, reservedTokens, maxOutputTokens);
        require(store.findById(inputRef).filter(snapshot::equals).isPresent(), "INPUT_NOT_FOUND");
        return snapshot.id();
    }

    @Override public TeamModelAdapter.Request resolve(ModelPermit permit) {
        return resolveFixed(permit).toAdapterRequest();
    }

    /** Model lane consumes this exact record with a per-call factory, outside this read transaction. */
    public FixedModelRequest resolveFixed(ModelPermit permit) {
        require(permit.scope() instanceof NoResourceScope, "BOUND_RUNTIME_NOT_WIRED");
        return reads.execute(status -> resolveInTransaction(permit));
    }
    private FixedModelRequest resolveInTransaction(ModelPermit permit) {
        transaction(); policy.requireEnabled();
        var w = lease(permit.lease(), false); // renew changes Work revision; fence/owner/expiry remain authoritative.
        var snapshot = snapshot(w);
        var call = em.find(AiTeamCall.class, permit.call().callId());
        require(permit.budgetMode() == snapshot.budgetMode() && permit.reservation().budgetMode() == snapshot.budgetMode(), "INPUT_BINDING_MISMATCH");
        require(call != null && Objects.equals(call.getRevision(), permit.callRevision())
                && Objects.equals(call.getAdmissionFence(), permit.lease().fence())
                && call.getSettlementState() == SettlementState.RESERVED, "LEASE_LOST");
        bind(permit.call(), permit.modelConfigurationRef(), permit.inputRef(), permit.inputDigest(),
                permit.reservation().tokens(), permit.maxOutputTokens());
        require(store.boundInputId(permit.call()).filter(snapshot.id()::equals).isPresent()
                && call.getCallKind() == CallKind.MODEL && call.getStatus() == CallStatus.RUNNING
                && w.getSessionId().equals(call.getSessionId()) && w.getTopicId().equals(call.getTopicId())
                && w.getId().equals(call.getWorkItemId()) && w.getActiveRunId().equals(call.getRunId())
                && snapshot.inputDigest().equals(call.getRequestDigest())
                && Objects.equals(call.getReservedTokens(), snapshot.reservedTokens())
                && snapshot.speakerParticipantId().equals(call.getSpeakerParticipantId())
                && snapshot.speakerAgentIdentityId().equals(call.getSpeakerAgentIdentityId()), "INPUT_BINDING_MISMATCH");
        require(Objects.equals(call.getReservationId(), permit.reservation().reservationId())
                && permit.speaker().equals(new Speaker(snapshot.speakerParticipantId(), snapshot.speakerAgentIdentityId()))
                && Objects.equals(w.getScopeSnapshotId(), permit.scope().snapshotId())
                && Objects.equals(w.getScopeDigest(), permit.scope().digest())
                && w.getDeadlineAt().toInstant(ZoneOffset.UTC).equals(permit.deadlineAt()), "PERMIT_MISMATCH");
        Duration remaining = Duration.between(clock.instant(), permit.deadlineAt());
        require(!remaining.isNegative() && !remaining.isZero(), "DEADLINE_EXCEEDED");
        Duration cap = Duration.ofMillis(snapshot.timeoutMillis());
        var input = decode(snapshot.inputJson(), InputDocument.class);
        return new FixedModelRequest(snapshot.configurationRef(), decode(snapshot.configJson(), FixedModelConfiguration.class),
                input.systemPrompt(), input.turns(), Math.toIntExact(snapshot.maxOutputTokens()), remaining.compareTo(cap) < 0 ? remaining : cap);
    }

    private AiTeamWorkItem work(WorkRef ref) {
        var w = em.find(AiTeamWorkItem.class, ref.workItemId());
        require(w != null && ref.sessionId().equals(w.getSessionId()) && ref.topicId().equals(w.getTopicId())
                && w.getId().equals(w.getRootWorkItemId()) && w.getParentWorkItemId() == null
                && w.getBindingResourceAgentId() == null && Integer.valueOf(0).equals(w.getDepth())
                && Long.valueOf(0).equals(w.getMaxToolCalls()) && Long.valueOf(1).equals(w.getMaxModelCalls()), "ROOT_MODEL_ONLY_REQUIRED");
        require(w.getDeadlineAt() != null && w.getDeadlineAt().toInstant(ZoneOffset.UTC).isAfter(clock.instant()), "DEADLINE_EXCEEDED");
        return w;
    }
    private AiTeamWorkItem lease(Lease lease, boolean exactRevision) {
        var w = work(lease.run().work());
        require(w.getState() == ExecutionState.RUNNING && Objects.equals(w.getActiveRunId(), lease.run().runId())
                && Objects.equals(w.getFenceToken(), lease.fence()) && Objects.equals(w.getLeaseOwnerId(), lease.ownerId())
                && (!exactRevision || Objects.equals(w.getRevision(), lease.workRevision()))
                && w.getLeaseExpiresAt() != null && w.getLeaseExpiresAt().toInstant(ZoneOffset.UTC).isAfter(clock.instant()), "LEASE_LOST");
        var run = em.find(AiTeamRun.class, lease.run().runId());
        require(run != null && run.getState() == ExecutionState.RUNNING && w.getId().equals(run.getWorkItemId())
                && w.getSessionId().equals(run.getSessionId()) && w.getTopicId().equals(run.getTopicId()), "RELATION_MISMATCH");
        return w;
    }
    private Speaker speaker(AiTeamWorkItem w) {
        var s = em.find(AiChatSession.class, w.getSessionId());
        var t = em.find(AiTeamTopic.class, w.getTopicId());
        require(s != null && t != null, "RELATION_MISMATCH");
        var speaker = policy.requireSnapshotCoordinator(s, t, w.getInitiatorUserId());
        require(speaker.participantId().equals(w.getExecutionOwnerId())
                && speaker.participantId().equals(w.getCoordinatorParticipantId()), "COORDINATOR_INELIGIBLE");
        return speaker;
    }
    private InputSnapshot snapshot(AiTeamWorkItem w) {
        var ref = new WorkRef(w.getSessionId(), w.getTopicId(), w.getId());
        var snapshot = store.findByWork(ref).orElseThrow(() -> failure("INPUT_NOT_FOUND"));
        require(ref.equals(snapshot.work()) && Integer.valueOf(1).equals(snapshot.configSchemaVersion())
                && Integer.valueOf(1).equals(snapshot.inputSchemaVersion()) && snapshot.sourceMessageId() != null
                && snapshot.sourceMessageId() > 0 && snapshot.messageCutoffSeq() != null && snapshot.messageCutoffSeq() > 0,
                "INVALID_INPUT_SNAPSHOT");
        var source = em.find(AiChatMessage.class, snapshot.sourceMessageId());
        require(source != null && ref.sessionId().equals(source.getSessionId()) && ref.topicId().equals(source.getTopicId())
                && source.getKind() == MessageKind.TEXT && source.getSenderKind() == ActorKind.USER
                && source.getProvenanceType() == ProvenanceType.USER_SUBMISSION
                && Objects.equals(source.getSenderUserId(), w.getInitiatorUserId())
                && Objects.equals(source.getInitiatorUserId(), w.getInitiatorUserId())
                && Objects.equals(source.getMessageSeq(), snapshot.messageCutoffSeq())
                && UUID.nameUUIDFromBytes(("team-root:" + ref.sessionId() + ":" + source.getReceptionOperationId())
                        .getBytes(StandardCharsets.UTF_8)).toString().equals(w.getId()), "INVALID_SOURCE_MESSAGE");
        var reception = em.find(AiTeamReceptionOperation.class, source.getReceptionOperationId());
        require(reception != null && ref.sessionId().equals(reception.getSessionId())
                && reception.getOperationType() == OperationType.SEND_MESSAGE
                && Objects.equals(reception.getRequesterUserId(), w.getInitiatorUserId())
                && (reception.getStatus() == ReceptionStatus.ACCEPTED || reception.getStatus() == ReceptionStatus.APPLIED),
                "INVALID_SOURCE_MESSAGE");
        var speaker = speaker(w);
        require(speaker.participantId().equals(snapshot.speakerParticipantId())
                && speaker.agentIdentityId().equals(snapshot.speakerAgentIdentityId())
                && COORDINATOR_TEMPLATE.equals(snapshot.templateRef())
                && ProfessionalRegistration.TEMPLATE_VERSION.equals(snapshot.templateVersion()), "COORDINATOR_INELIGIBLE");
        require(inputDigest(snapshot).equals(snapshot.inputDigest()), "INPUT_DIGEST_MISMATCH");
        var config = decode(snapshot.configJson(), FixedModelConfiguration.class);
        FixedModelConfigurationDigest.requireValid(config);
        require(catalog.credentialAvailable(config.credential()), "CREDENTIAL_VERSION_UNAVAILABLE");
        require(config.configurationDigest().equals(snapshot.configDigest()) && !"default".equalsIgnoreCase(config.model())
                && config.chatCompletionsPath().endsWith("/chat/completions")
                && snapshot.maxOutputTokens() != null && snapshot.maxOutputTokens() == config.maxOutputTokens(), "INVALID_FIXED_CONFIGURATION");
        var input = decode(snapshot.inputJson(), InputDocument.class);
        require(!input.turns().isEmpty() && input.turns().get(input.turns().size() - 1).role() == TeamModelAdapter.Role.USER
                && input.turns().get(input.turns().size() - 1).text().equals(filter.filter(source.getContent())), "INVALID_SOURCE_MESSAGE");
        bounded(input);
        require(input.systemPrompt().equals(filter.filter(input.systemPrompt()))
                && input.turns().stream().allMatch(t -> t.text().equals(filter.filter(t.text()))), "UNSANITIZED_SNAPSHOT");
        require(snapshot.budgetMode() == w.getBudgetMode(), "INPUT_BINDING_MISMATCH");
        require((snapshot.budgetMode() == TeamBudgetMode.ACTUAL_USAGE || snapshot.inputTokenCount() != null && snapshot.inputTokenCount() > 0
                && snapshot.inputTokenCount() == count(config, input, snapshot.tokenCounter()) && snapshot.maxInputTokens() != null
                && snapshot.inputTokenCount() <= snapshot.maxInputTokens())
                && snapshot.maxOutputTokens() != null && snapshot.maxOutputTokens() > 0 && snapshot.maxOutputTokens() <= 100_000
                && snapshot.timeoutMillis() != null && snapshot.timeoutMillis() > 0 && snapshot.timeoutMillis() <= 300_000,
                "INVALID_INPUT_BUDGET");
        require((snapshot.budgetMode() == TeamBudgetMode.ACTUAL_USAGE || snapshot.reservedTokens() <= w.getMaxTokens()) && snapshot.templateVersion() != null
                && !snapshot.templateVersion().isBlank() && snapshot.timeoutMillis() <= config.overallTimeout().toMillis(),
                "INVALID_INPUT_BUDGET");
        return snapshot;
    }
    private long count(FixedModelConfiguration config, InputDocument input, String counterId) {
        var counter = catalog.counter(config, counterId).orElseThrow(() -> failure("TOKEN_COUNTER_UNAVAILABLE"));
        require(counterId != null && counterId.equals(counter.id()), "TOKEN_COUNTER_UNAVAILABLE");
        long result = counter.upperBound(config, input.systemPrompt(), input.turns());
        require(result > 0, "TOKEN_COUNTER_UNAVAILABLE");
        return result;
    }
    private static void bounded(InputDocument input) {
        require(input.systemPrompt() != null && !input.systemPrompt().isBlank()
                && !input.turns().isEmpty() && input.turns().size() <= MAX_TURNS, "INVALID_HISTORY");
        long chars = input.systemPrompt().length();
        for (var turn : input.turns()) chars = Math.addExact(chars, turn.text().length());
        require(chars <= MAX_CHARACTERS, "INPUT_TOO_LARGE");
    }
    private static void exact(InputSnapshot s, String config, String input, String digest, long tokens, long output) {
        require(s.configurationRef().equals(config) && s.id().equals(input) && s.inputDigest().equals(digest)
                && s.reservedTokens() == tokens && s.maxOutputTokens() == output, "INPUT_BINDING_MISMATCH");
    }
    private static void transaction() {
        require(TransactionSynchronizationManager.isActualTransactionActive(), "RUNTIME_TRANSACTION_REQUIRED");
    }
    private String encode(Object value) {
        try { return json.writeValueAsString(value); }
        catch (Exception invalid) { throw failure("INVALID_SNAPSHOT_ENCODING"); }
    }
    private <T> T decode(String value, Class<T> type) {
        try { return json.readValue(value, type); }
        catch (Exception invalid) { throw failure("INVALID_SNAPSHOT_ENCODING"); }
    }
    /** Record field order is explicit; no unordered maps, secrets, timestamps or digest itself. */
    private String inputDigest(InputSnapshot s) {
        return digest((s.budgetMode() == TeamBudgetMode.STRICT ? "" : s.budgetMode() + ":" + s.inputCountStatus() + ":") + encode(Arrays.asList(s.id(), s.sessionId(), s.topicId(), s.workItemId(), s.sourceMessageId(),
                s.messageCutoffSeq(), s.speakerParticipantId(), s.speakerAgentIdentityId(), s.templateRef(), s.templateVersion(),
                s.configSchemaVersion(), s.configDigest(), s.inputSchemaVersion(), s.inputJson(), s.tokenCounter(),
                s.inputTokenCount(), s.maxInputTokens(), s.maxOutputTokens(), s.timeoutMillis())));
    }
    private static String digest(String text) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8))); }
        catch (java.security.NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }
    private static InputSnapshot withDigest(InputSnapshot s, String digest) {
        return new InputSnapshot(s.id(), s.sessionId(), s.topicId(), s.workItemId(), s.sourceMessageId(), s.messageCutoffSeq(),
                s.speakerParticipantId(), s.speakerAgentIdentityId(), s.templateRef(), s.templateVersion(), s.configSchemaVersion(),
                s.configJson(), s.inputSchemaVersion(), s.inputJson(), digest, s.configDigest(), s.tokenCounter(), s.inputTokenCount(),
                s.maxInputTokens(), s.maxOutputTokens(), s.timeoutMillis(), s.createdAt(), s.budgetMode(), s.inputCountStatus());
    }
}

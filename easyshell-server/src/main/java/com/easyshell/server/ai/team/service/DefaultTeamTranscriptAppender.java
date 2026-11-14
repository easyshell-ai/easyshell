package com.easyshell.server.ai.team.service;

import com.easyshell.server.ai.model.entity.*;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.ai.team.entity.*;
import com.easyshell.server.ai.team.entity.TeamTypes.*;
import com.easyshell.server.ai.team.vo.TeamViews;
import com.easyshell.server.ai.resource.ResourceScope;
import com.easyshell.server.ai.team.execution.ResourceScopeVerifier;
import com.easyshell.server.ai.team.execution.ModelScopeCodec;
import com.easyshell.server.ai.team.execution.TeamExecutionTypes.Initiator;
import com.easyshell.server.ai.team.execution.contract.VerifiedScopeDocument;
import com.easyshell.server.ai.team.execution.TeamExecutionTypes.BoundReadScope;
import com.easyshell.server.security.LiteUserAccess;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.persistence.EntityManager;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import java.time.*;
import java.util.*;

/** Does not acquire upstream locks: caller must lock session before topic/ledger/reception. */
@Service
@Transactional(propagation = Propagation.MANDATORY)
public class DefaultTeamTranscriptAppender implements TeamTranscriptAppender {
    private final EntityManager em;
    private final LiteUserAccess users;
    private final SensitiveDataFilter filter;
    private final ObjectMapper json;
    private final TeamFeaturePolicy policy;
    private final ObjectProvider<ResourceScopeVerifier> resourceVerifier;
    private final ObjectProvider<UserSubmissionScopeVerifier> userScopeVerifier;
    private final ObjectProvider<ModelScopeCodec> scopeCodec;

    public DefaultTeamTranscriptAppender(EntityManager em, LiteUserAccess users, SensitiveDataFilter filter,
                                         ObjectMapper json, TeamFeaturePolicy policy) {
        this.em = em; this.users = users; this.filter = filter; this.json = json; this.policy = policy;
        this.resourceVerifier = null; this.userScopeVerifier = null; this.scopeCodec = null;
    }

    @org.springframework.beans.factory.annotation.Autowired
    public DefaultTeamTranscriptAppender(EntityManager em, LiteUserAccess users, SensitiveDataFilter filter,
                                         ObjectMapper json, TeamFeaturePolicy policy,
                                         ObjectProvider<ResourceScopeVerifier> resourceVerifier,
                                         ObjectProvider<UserSubmissionScopeVerifier> userScopeVerifier,
                                         ObjectProvider<ModelScopeCodec> scopeCodec) {
        this.em = em; this.users = users; this.filter = filter; this.json = json; this.policy = policy;
        this.resourceVerifier = resourceVerifier; this.userScopeVerifier = userScopeVerifier;
        this.scopeCodec = scopeCodec;
    }

    @Override public AppendResult append(MessageAppend c) {
        transaction();
        if (c == null || c.target() == null) throw invalid();
        if (c.body() instanceof ConsultationRequest body && c.provenance() instanceof ConsultationRequestSource source)
            return appendConsultation(c, body.content(), source.root(), source.childWorkItemId(), source.childRunId(),
                    source.consultationCallId(), null, source.expectedConsultationRevision(), source.rootLeaseOwnerId(), 0);
        if (c.body() instanceof ConsultationReply body && c.provenance() instanceof ConsultationReplySource source)
            return appendConsultation(c, body.content(), source.root(), source.childWorkItemId(), source.childRunId(),
                    source.consultationCallId(), source.expertCallId(), source.expectedExpertCallRevision(), source.expertLeaseOwnerId(), source.expertAdmissionFence());
        if (c.body() instanceof AgentResult && c.provenance() instanceof AgentRun) {
            return appendAgent(c, (AgentResult) c.body(), (AgentRun) c.provenance());
        }
        if (!(c.body() instanceof UserText body) || !(c.provenance() instanceof UserSubmission source)) throw invalid();
        var s = session(c.target().sessionId());
        policy.requireWrite(s.getResourceAgentId(), s.getArchivedAt() != null, s.getTeamEnabledAt() != null);
        var r = reception(s.getId(), source.receptionOperationId());
        if (r.getOperationType() != OperationType.SEND_MESSAGE || r.getStatus() != ReceptionStatus.ACCEPTED
                || !now().isBefore(r.getApplyDeadlineAt())) throw new TeamFailure(409, "RECEPTION_NOT_APPLICABLE");
        var user = users.requireActive(r.getRequesterUserId());
        var topic = em.find(AiTeamTopic.class, c.target().topicId());
        if (topic == null || !s.getId().equals(topic.getSessionId()) || topic.getState() != TopicState.OPEN) throw invalid();
        verifyUserScope(s, topic, r, source);
        if (body.content() == null || body.content().isBlank() || body.content().length() > 16000 || c.addresses().size() > 4) throw invalid();
        Long reply = null;
        if (c.replyToMessageId() != null) {
            try { reply = Long.valueOf(c.replyToMessageId()); } catch (NumberFormatException e) { throw invalid(); }
            var old = em.find(AiChatMessage.class, reply);
            if (old == null || !s.getId().equals(old.getSessionId())) throw invalid();
        }
        var seen = new HashSet<String>();
        for (var address : c.addresses()) {
            if (address == null || address.participantId() == null || !seen.add(address.participantId())) throw invalid();
            var p = em.find(AiTeamParticipant.class, address.participantId());
            if (p == null || !s.getId().equals(p.getSessionId()) || p.getState() != ParticipantState.ACTIVE
                    || p.getResourceAgentId() != null) throw invalid();
            if (p.getKind() == ParticipantKind.USER) users.requireActive(p.getUserId());
            else {
                var i = em.find(AiTeamIdentity.class, p.getAgentIdentityId());
                if (i == null || i.getKind() != IdentityKind.PROFESSIONAL || i.getState() != IdentityState.ACTIVE
                        || !TeamProfessionalIdentity.allowed(i) || !Objects.equals(p.getTemplateRef(), i.getTemplateRef())) throw invalid();
            }
        }
        var m = new AiChatMessage(); m.setSessionId(s.getId()); m.setTopicId(topic.getId());
        s.setLastMessageSeq(Math.addExact(s.getLastMessageSeq(), 1)); m.setMessageSeq(s.getLastMessageSeq());
        m.setRole("user"); m.setKind(MessageKind.TEXT); m.setContent(filter.filter(body.content()));
        m.setSenderKind(ActorKind.USER); m.setSenderUserId(user.getId()); m.setSenderDisplayNameSnapshot(filter.filter(user.getUsername()));
        m.setInitiatorUserId(user.getId());
        m.setProvenanceType(ProvenanceType.USER_SUBMISSION); m.setReceptionOperationId(r.getId());
        m.setReplyToMessageId(reply); m.setPayloadSchemaVersion(1); m.setPayloadJson("{}");
        m.setCreatedAt(now()); m.setUpdatedAt(m.getCreatedAt()); em.persist(m); em.flush();
        for (int n = 0; n < c.addresses().size(); n++) {
            var mention = new AiTeamMessageMention(); mention.setSessionId(s.getId()); mention.setMessageId(m.getId());
            mention.setParticipantId(c.addresses().get(n).participantId()); mention.setPurpose(MentionPurpose.ADDRESS);
            mention.setOrdinal(n); em.persist(mention);
        }
        s.setMessageCount(Math.addExact(s.getMessageCount(), 1));
        var event = persist(s, topic.getId(), "message.created", new ReceptionActor(r.getId()),
                new TeamViews.MessageCreated(m.getId().toString(), m.getMessageSeq().toString()));
        return new AppendResult(m.getId().toString(), m.getMessageSeq().toString(), event);
    }

    private void verifyUserScope(AiChatSession s, AiTeamTopic topic, AiTeamReceptionOperation reception,
                                  UserSubmission source) {
        if (s.getResourceAgentId() == null) {
            if (!(source.context() instanceof TeamAdmissionContext.Global)) throw invalid();
            return;
        }
        if (!(source.context() instanceof TeamAdmissionContext.Bound bound)
                || bound.preacquiredScope().userId() == null
                || !s.getResourceAgentId().equals(bound.preacquiredScope().resourceAgentId())
                || !s.getId().equals(reception.getSessionId())
                || !Objects.equals(reception.getRequesterUserId(), bound.preacquiredScope().userId())) throw invalid();
        var verifier = userScopeVerifier == null ? null : userScopeVerifier.getIfAvailable();
        if (verifier == null) throw new TeamFailure(409, "BOUND_SCOPE_VERIFIER_UNAVAILABLE");
        ResourceScope verified;
        try { verified = verifier.requireExactReadScopeInCurrentTransaction(bound.preacquiredScope()); }
        catch (RuntimeException failure) { throw new TeamFailure(409, "BOUND_SCOPE_STALE"); }
        if (!bound.preacquiredScope().equals(verified)) throw new TeamFailure(409, "BOUND_SCOPE_STALE");
    }

    /** Internal execution-owner hook. It performs no parsing and accepts only codec output. */
    public void verifyBoundScope(BoundReadScope frozenScope, ResourceScopeVerifier.Purpose purpose) {
        transaction();
        if (frozenScope == null || purpose == null) throw invalid();
        var verifier = resourceVerifier == null ? null : resourceVerifier.getIfAvailable();
        if (verifier == null) throw new TeamFailure(409, "BOUND_VERIFIER_UNAVAILABLE");
        ResourceScopeVerifier.Proof proof;
        try { proof = verifier.lockAndVerify(frozenScope, purpose); }
        catch (RuntimeException failure) { throw new TeamFailure(409, "BOUND_SCOPE_STALE"); }
        if (proof == null || !frozenScope.equals(proof.verifiedScope())) throw new TeamFailure(409, "BOUND_SCOPE_STALE");
    }

    @Override public void verifyBoundWork(String sessionId, String topicId, String workItemId) {
        transaction();
        var s = session(sessionId);
        var topic = em.find(AiTeamTopic.class, topicId);
        if (topic == null || !sessionId.equals(topic.getSessionId()) || topic.getState() != TopicState.OPEN) throw invalid();
        policy.requireWrite(s.getResourceAgentId(), s.getArchivedAt() != null, s.getTeamEnabledAt() != null);
        if (s.getResourceAgentId() == null) return;
        var probe = em.createQuery("select w.rootWorkItemId from AiTeamWorkItem w where w.sessionId=:s and w.topicId=:t and w.id=:w", String.class)
                .setParameter("s", sessionId).setParameter("t", topicId).setParameter("w", workItemId).setMaxResults(2).getResultList();
        if (probe.size() != 1) throw invalid();
        var required = probe.get(0).equals(workItemId) ? List.of(workItemId) : List.of(probe.get(0), workItemId);
        verifyBoundWorks(s, topicId, required);
    }

    private void verifyBoundWorks(AiChatSession s, String topicId, List<String> workIds) {
        var codec = scopeCodec == null ? null : scopeCodec.getIfAvailable();
        if (codec == null) throw new TeamFailure(409, "BOUND_SCOPE_CODEC_UNAVAILABLE");
        // Immutable scalar projection: do not load/lock the root entity before current resource proof.
        var rows = em.createQuery("select w.scopeSnapshotJson,w.scopeSnapshotId,w.scopeSchemaVersion,w.scopeDigest,"
                        + "w.scopeCapturedAt,w.initiatorUserId,w.bindingResourceAgentId,w.rootWorkItemId,w.parentScopeSnapshotId,"
                        + "w.scopeMembershipRevision"
                        + " from AiTeamWorkItem w where w.sessionId=:s and w.topicId=:t and w.id in :ids", Object[].class)
                .setParameter("s", s.getId()).setParameter("t", topicId).setParameter("ids", workIds).getResultList();
        if (rows.size() != workIds.stream().distinct().count()) throw invalid();
        try {
            var scopes = new HashMap<String, BoundReadScope>();
            var trees = new HashMap<String, com.fasterxml.jackson.databind.JsonNode>();
            for (var row : rows) {
                if (!s.getResourceAgentId().equals(row[6]) || !Integer.valueOf(2).equals(row[2]) || row[5] == null) throw invalid();
                var document = json.readTree((String) row[0]);
                var snapshot = document.path("snapshot");
                var ip = snapshot.path("authorizationScope").path("sourceIp");
                if (!ip.isTextual() || ip.textValue().isBlank()
                        || !s.getId().equals(snapshot.path("work").path("sessionId").textValue())
                        || !topicId.equals(snapshot.path("work").path("topicId").textValue())
                        || !workIds.contains(snapshot.path("work").path("workItemId").textValue())
                        || !s.getId().equals(snapshot.path("root").path("sessionId").textValue())
                        || !topicId.equals(snapshot.path("root").path("topicId").textValue())
                        || !Objects.equals(row[7], snapshot.path("root").path("workItemId").textValue())
                        || !Objects.equals(row[8], snapshot.path("parentSnapshotId").textValue())) throw invalid();
                var expected = new ModelScopeCodec.Expected((String) row[1], (Integer) row[2], (String) row[3],
                        ((LocalDateTime) row[4]).toInstant(ZoneOffset.UTC), s.getId(),
                        new Initiator(row[5].toString(), ip.textValue()), (String) row[6]);
                var scope = VerifiedScopeDocument.verify((String) row[0], expected, codec).scope();
                if (!(scope instanceof BoundReadScope bound)
                        || !Objects.equals(row[9], bound.membershipRevision())) throw invalid();
                var tree = json.readTree((String) row[0]).path("snapshot");
                var workId = tree.path("work").path("workItemId").textValue();
                if (!s.getResourceAgentId().equals(bound.bindingResourceAgentId()) || !s.getId().equals(bound.sessionId())
                        || !Objects.equals(row[7], tree.path("root").path("workItemId").textValue())) throw invalid();
                scopes.put(workId, bound); trees.put(workId, tree);
            }
            String rootId = trees.values().iterator().next().path("root").path("workItemId").asText();
            var root = trees.get(rootId);
            if (root == null || !root.path("work").equals(root.path("root"))) throw invalid();
            for (var id : workIds) {
                var tree = trees.get(id);
                if (tree == null || !tree.path("root").equals(root.path("work"))) throw invalid();
                if (!id.equals(rootId)) {
                    if (!root.path("authorizationScope").equals(tree.path("authorizationScope"))
                            || !root.path("profile").equals(tree.path("profile")) || !root.path("captureId").equals(tree.path("captureId"))
                            || !root.path("capturedAt").equals(tree.path("capturedAt"))
                            || !root.path("capabilityDigest").equals(tree.path("capabilityDigest"))
                            || !scopes.get(rootId).capture().equals(scopes.get(id).capture())
                            || !root.path("snapshotId").equals(tree.path("parentSnapshotId"))) throw invalid();
                }
            }
            for (var id : workIds) verifyBoundScope(scopes.get(id), ResourceScopeVerifier.Purpose.RESULT_COMMIT);
        } catch (TeamFailure failure) { throw failure; }
        catch (Exception failure) { throw new TeamFailure(409, "BOUND_SCOPE_INVALID"); }
    }

    private AppendResult appendConsultation(MessageAppend command, String content, RootAdmission admission,
            String childId, String childRunId, String qId, String eId, long revision, String owner, long childFence) {
        boolean reply = eId != null;
        if (admission == null || !command.addresses().isEmpty() || command.replyToMessageId() != null
                || content == null || content.isBlank() || content.length() > (reply ? 16000 : 4000)) throw invalid();
        var s = session(command.target().sessionId());
        policy.requireWrite(s.getResourceAgentId(), s.getArchivedAt() != null, s.getTeamEnabledAt() != null);
        var topic = em.find(AiTeamTopic.class, command.target().topicId());
        if (topic == null || !s.getId().equals(topic.getSessionId()) || topic.getState() != TopicState.OPEN) throw invalid();
        if (s.getResourceAgentId() != null) {
            verifyBoundWorks(s, topic.getId(), List.of(admission.rootWorkItemId(), childId));
        }
        var root = em.find(AiTeamWorkItem.class, admission.rootWorkItemId());
        var rootRun = em.find(AiTeamRun.class, admission.rootRunId());
        var child = em.find(AiTeamWorkItem.class, childId);
        var run = em.find(AiTeamRun.class, childRunId);
        var q = em.find(AiTeamCall.class, qId);
        var e = reply ? em.find(AiTeamCall.class, eId) : null;
        if (root == null || rootRun == null || child == null || run == null || q == null
                || s.getRuntimeMode() != RuntimeMode.CONSULTATION_V1 || topic == null || !s.getId().equals(topic.getSessionId())
                || topic.getState() != TopicState.OPEN
                || !root.getId().equals(root.getRootWorkItemId()) || root.getParentWorkItemId() != null
                || !root.getId().equals(child.getParentWorkItemId()) || !root.getId().equals(child.getRootWorkItemId())
                || !root.getId().equals(rootRun.getWorkItemId()) || !childId.equals(run.getWorkItemId())
                || !childRunId.equals(child.getActiveRunId()) || !childId.equals(q.getWorkItemId()) || !childRunId.equals(q.getRunId())
                || q.getCallKind() != CallKind.CONSULTATION || !root.getId().equals(q.getRequesterWorkItemId())
                || !Objects.equals(child.getScopeSnapshotId(), q.getScopeSnapshotId())
                || !Objects.equals(root.getScopeSnapshotId(), child.getParentScopeSnapshotId())
                || !Objects.equals(q.getRecipientParticipantId(), child.getRecipientParticipantId())
                || !Objects.equals(q.getSpeakerParticipantId(), root.getCoordinatorParticipantId())
                || !Objects.equals(q.getRequesterParticipantId(), root.getCoordinatorParticipantId())
                || !Objects.equals(root.getCancellationGeneration(), admission.rootCancellationGeneration())
                || !Objects.equals(child.getRootCancellationGeneration(), admission.rootCancellationGeneration())
                || !Objects.equals(q.getRootCancellationGeneration(), admission.rootCancellationGeneration())
                || !Objects.equals(q.getRootAdmissionFence(), admission.rootAdmissionFence())
                || child.getSourcePlanningCallId() == null || child.getSourceDecisionDigest() == null
                || root.getDeadlineAt() == null || !now().isBefore(root.getDeadlineAt())
                || child.getDeadlineAt() == null || !now().isBefore(child.getDeadlineAt())
                || !Objects.equals(child.getInitiatorUserId(), root.getInitiatorUserId())) throw invalid();
        for (var w : List.of(root, child)) if (!s.getId().equals(w.getSessionId()) || !Objects.equals(command.target().topicId(), w.getTopicId())) throw invalid();
        for (var r : List.of(rootRun, run)) if (!s.getId().equals(r.getSessionId()) || !Objects.equals(command.target().topicId(), r.getTopicId())) throw invalid();
        if (!s.getId().equals(q.getSessionId()) || !Objects.equals(command.target().topicId(), q.getTopicId())) throw invalid();
        var planning = em.find(AiTeamCall.class, child.getSourcePlanningCallId());
        if (planning == null || !root.getId().equals(planning.getWorkItemId()) || !rootRun.getId().equals(planning.getRunId())
                || planning.getCallKind() != CallKind.MODEL || planning.getModelPhase() != ModelPhase.PLANNING
                || planning.getStatus() != CallStatus.SUCCEEDED
                || !Objects.equals(planning.getAdmissionFence(), admission.rootAdmissionFence())
                || !Objects.equals(q.getAdmissionFence(), admission.rootAdmissionFence())
                || !planning.getId().equals(q.getParentCallId())
                || !s.getId().equals(planning.getSessionId()) || !root.getTopicId().equals(planning.getTopicId())
                || !child.getSourceDecisionDigest().equals(planning.getDecisionDigest())) throw invalid();
        if (!reply) {
            if (root.getState() != ExecutionState.RUNNING || rootRun.getState() != ExecutionState.RUNNING
                    || !rootRun.getId().equals(root.getActiveRunId()) || !Objects.equals(root.getFenceToken(), admission.rootAdmissionFence())
                    || owner == null || !owner.equals(root.getLeaseOwnerId()) || root.getLeaseExpiresAt() == null || !now().isBefore(root.getLeaseExpiresAt())
                    || child.getState() != ExecutionState.QUEUED || run.getState() != ExecutionState.QUEUED
                    || q.getStatus() != CallStatus.RUNNING || !Objects.equals(q.getRevision(), revision)) throw invalid();
        } else {
            if (root.getState() != ExecutionState.WAITING_CHILDREN || rootRun.getState() != ExecutionState.FINISHED
                    || root.getActiveRunId() != null || child.getState() != ExecutionState.RUNNING || run.getState() != ExecutionState.RUNNING
                    || e == null || e.getCallKind() != CallKind.MODEL || e.getModelPhase() != ModelPhase.EXPERT
                    || e.getStatus() != CallStatus.SUCCEEDED || !replySettlementEligible(e)
                    || !s.getId().equals(e.getSessionId()) || !Objects.equals(child.getTopicId(), e.getTopicId())
                    || !childId.equals(e.getWorkItemId()) || !childRunId.equals(e.getRunId())
                    || !Objects.equals(child.getScopeSnapshotId(), e.getScopeSnapshotId())
                    || !Objects.equals(child.getFenceToken(), childFence) || !Objects.equals(e.getAdmissionFence(), childFence)
                    // MODEL calls do not carry root admission metadata. Generation is checked above
                    // against the persistent root/child/Q chain; Q is linked to this MODEL below.
                    || !Objects.equals(e.getRevision(), revision) || e.getRootCancellationGeneration() != null
                    || e.getRootAdmissionFence() != null
                    || !Objects.equals(e.getParentCallId(), q.getId())
                    || owner == null || !owner.equals(child.getLeaseOwnerId()) || child.getLeaseExpiresAt() == null || !now().isBefore(child.getLeaseExpiresAt())
                    || !Objects.equals(e.getSpeakerParticipantId(), child.getRecipientParticipantId())) throw invalid();
        }
        var actualCall = reply ? e : q;
        var recipient = em.find(AiTeamParticipant.class, q.getRecipientParticipantId());
        if (recipient == null || !s.getId().equals(recipient.getSessionId()) || recipient.getState() != ParticipantState.ACTIVE
                || recipient.getKind() != ParticipantKind.AGENT || recipient.getResourceAgentId() != null) throw invalid();
        String speakerId = actualCall.getSpeakerParticipantId();
        var speaker = em.find(AiTeamParticipant.class, speakerId);
        var identity = em.find(AiTeamIdentity.class, actualCall.getSpeakerAgentIdentityId());
        if (speaker == null || !s.getId().equals(speaker.getSessionId()) || speaker.getState() != ParticipantState.ACTIVE
                || speaker.getKind() != ParticipantKind.AGENT || !Objects.equals(speaker.getAgentIdentityId(), actualCall.getSpeakerAgentIdentityId())
                || identity == null || identity.getState() != IdentityState.ACTIVE || !TeamProfessionalIdentity.allowed(identity)
                || !Objects.equals(speaker.getTemplateRef(), identity.getTemplateRef())) throw invalid();
        users.requireActive(root.getInitiatorUserId());
        var duplicates = em.createQuery("select m.id from AiChatMessage m where m.sessionId = :s and m.callId = :c", Long.class)
                .setParameter("s", s.getId()).setParameter("c", actualCall.getId()).setMaxResults(1).getResultList();
        if (!duplicates.isEmpty()) throw new TeamFailure(409, "CALL_TRANSCRIPT_ALREADY_APPENDED");
        Long requestId = null;
        if (reply) {
            var requests = em.createQuery("select m from AiChatMessage m where m.sessionId = :s and m.callId = :q and m.kind = :kind", AiChatMessage.class)
                    .setParameter("s", s.getId()).setParameter("q", qId).setParameter("kind", MessageKind.CONSULTATION_REQUEST).getResultList();
            if (requests.size() != 1 || !qId.equals(requests.get(0).getConsultationCallId())) throw invalid();
            requestId = requests.get(0).getId();
        }
        var m = new AiChatMessage(); m.setSessionId(s.getId()); m.setTopicId(child.getTopicId()); m.setWorkItemId(childId); m.setRunId(childRunId);
        m.setCallId(actualCall.getId()); m.setConsultationCallId(qId); m.setInitiatorUserId(root.getInitiatorUserId());
        m.setSenderKind(ActorKind.AGENT); m.setSenderParticipantId(speakerId); m.setSenderAgentIdentityId(identity.getId());
        m.setSenderDisplayNameSnapshot(filter.filter(speaker.getDisplayNameSnapshot())); m.setRole("assistant");
        m.setProvenanceType(ProvenanceType.AGENT_RUN); m.setKind(reply ? MessageKind.CONSULTATION_REPLY : MessageKind.CONSULTATION_REQUEST);
        m.setReplyToMessageId(requestId); m.setContent(filter.filter(content)); m.setPayloadSchemaVersion(1);
        try { m.setPayloadJson(json.writeValueAsString(new ConsultationPayload(childId, qId, q.getRequesterParticipantId(), q.getRecipientParticipantId()))); }
        catch (Exception failure) { throw invalid(); }
        s.setLastMessageSeq(Math.addExact(s.getLastMessageSeq(), 1)); m.setMessageSeq(s.getLastMessageSeq()); m.setCreatedAt(now()); m.setUpdatedAt(m.getCreatedAt());
        em.persist(m); em.flush();
        if (!reply) {
            var mention = new AiTeamMessageMention(); mention.setSessionId(s.getId()); mention.setMessageId(m.getId());
            mention.setParticipantId(q.getRecipientParticipantId()); mention.setPurpose(MentionPurpose.CONSULT); mention.setOrdinal(0); em.persist(mention);
        }
        s.setMessageCount(Math.addExact(s.getMessageCount(), 1));
        var event = baseEvent(s, child.getTopicId(), "message.created", new TeamViews.MessageCreated(m.getId().toString(), m.getMessageSeq().toString()));
        event.setActorKind(ActorKind.AGENT); event.setActorParticipantId(speakerId); event.setActorAgentIdentityId(identity.getId());
        event.setActorDisplayNameSnapshot(m.getSenderDisplayNameSnapshot()); em.persist(event);
        return new AppendResult(m.getId().toString(), m.getMessageSeq().toString(), new EventReceipt(event.getId(), event.getSeq().toString()));
    }

    private record ConsultationPayload(String consultationWorkItemId, String consultationCallId,
                                       String requesterParticipantId, String recipientParticipantId) {}

    private AppendResult appendAgent(MessageAppend command, AgentResult body, AgentRun source) {
        var s = session(command.target().sessionId());
        policy.requireWrite(s.getResourceAgentId(), s.getArchivedAt() != null, s.getTeamEnabledAt() != null);
        var t = em.find(AiTeamTopic.class, command.target().topicId());
        if (s.getResourceAgentId() != null) {
            if (t == null || !s.getId().equals(t.getSessionId()) || t.getState() != TopicState.OPEN) throw invalid();
            verifyBoundWorks(s, t.getId(), List.of(source.workItemId()));
        }
        var w = em.find(AiTeamWorkItem.class, source.workItemId());
        var r = em.find(AiTeamRun.class, source.runId());
        var c = em.find(AiTeamCall.class, source.callId());
        String topic = command.target().topicId();
        if (w == null || r == null || c == null || !s.getId().equals(w.getSessionId())
                || !s.getId().equals(r.getSessionId()) || !s.getId().equals(c.getSessionId())
                || !Objects.equals(topic, w.getTopicId()) || !Objects.equals(topic, r.getTopicId()) || !Objects.equals(topic, c.getTopicId())
                || !w.getId().equals(r.getWorkItemId()) || !w.getId().equals(c.getWorkItemId()) || !r.getId().equals(c.getRunId())
                || !r.getId().equals(w.getActiveRunId()) || !w.getId().equals(w.getRootWorkItemId())
                || w.getParentWorkItemId() != null || !Integer.valueOf(0).equals(w.getDepth())
                || !Integer.valueOf(0).equals(w.getConsultationRound())
                || !Objects.equals(w.getBindingResourceAgentId(), s.getResourceAgentId())
                || !Objects.equals(w.getScopeSnapshotId(), c.getScopeSnapshotId())
                || w.getState() != ExecutionState.RUNNING || r.getState() != ExecutionState.RUNNING
                || c.getStatus() != CallStatus.SUCCEEDED || c.getCallKind() != CallKind.MODEL
                || c.getParentCallId() != null || !replySettlementEligible(c)
                || !Objects.equals(w.getFenceToken(), source.admissionFence())
                || !Objects.equals(c.getAdmissionFence(), source.admissionFence())
                || !Objects.equals(c.getRevision(), source.expectedCallRevision())
                || source.leaseOwnerId() == null || !source.leaseOwnerId().equals(w.getLeaseOwnerId())
                || w.getLeaseExpiresAt() == null || !now().isBefore(w.getLeaseExpiresAt())
                || w.getDeadlineAt() == null || !now().isBefore(w.getDeadlineAt())) throw new TeamFailure(409, "AGENT_TRANSCRIPT_INELIGIBLE");
        if (t == null) t = em.find(AiTeamTopic.class, topic);
        var p = em.find(AiTeamParticipant.class, c.getSpeakerParticipantId());
        var identity = em.find(AiTeamIdentity.class, c.getSpeakerAgentIdentityId());
        if (t == null || !s.getId().equals(t.getSessionId()) || t.getState() != TopicState.OPEN
                || p == null || !s.getId().equals(p.getSessionId()) || p.getKind() != ParticipantKind.AGENT
                || p.getState() != ParticipantState.ACTIVE || p.getAgentIdentityKind() != IdentityKind.PROFESSIONAL
                || !Objects.equals(p.getAgentIdentityId(), c.getSpeakerAgentIdentityId()) || p.getResourceAgentId() != null
                || identity == null || identity.getKind() != IdentityKind.PROFESSIONAL || identity.getState() != IdentityState.ACTIVE
                || !TeamProfessionalIdentity.allowed(identity) || !Objects.equals(p.getTemplateRef(), identity.getTemplateRef())
                || !p.getId().equals(w.getRecipientParticipantId()) || !p.getId().equals(w.getExecutionOwnerId())
                || !p.getId().equals(c.getRequesterParticipantId())) throw new TeamFailure(409, "AGENT_TRANSCRIPT_INELIGIBLE");
        users.requireActive(w.getInitiatorUserId());
        if (!command.addresses().isEmpty() || command.replyToMessageId() != null || body.content() == null
                || body.content().isBlank() || body.content().length() > 16000) throw invalid();
        if (!em.createQuery("select m.id from AiChatMessage m where m.sessionId = :session and m.callId = :call", Long.class)
                .setParameter("session", s.getId()).setParameter("call", c.getId()).setMaxResults(1).getResultList().isEmpty()) {
            throw new TeamFailure(409, "CALL_TRANSCRIPT_ALREADY_APPENDED");
        }
        var m = new AiChatMessage(); m.setSessionId(s.getId()); m.setTopicId(topic);
        m.setWorkItemId(w.getId()); m.setRunId(r.getId()); m.setCallId(c.getId()); m.setInitiatorUserId(w.getInitiatorUserId());
        s.setLastMessageSeq(Math.addExact(s.getLastMessageSeq(), 1)); m.setMessageSeq(s.getLastMessageSeq());
        m.setRole("assistant"); m.setKind(MessageKind.RESULT); m.setContent(filter.filter(body.content()));
        m.setSenderKind(ActorKind.AGENT); m.setSenderParticipantId(p.getId()); m.setSenderAgentIdentityId(identity.getId());
        m.setSenderDisplayNameSnapshot(filter.filter(p.getDisplayNameSnapshot())); m.setProvenanceType(ProvenanceType.AGENT_RUN);
        m.setPayloadSchemaVersion(1); m.setPayloadJson("{}"); m.setCreatedAt(now()); m.setUpdatedAt(m.getCreatedAt());
        em.persist(m); em.flush(); s.setMessageCount(Math.addExact(s.getMessageCount(), 1));
        var e = baseEvent(s, topic, "message.created", new TeamViews.MessageCreated(m.getId().toString(), m.getMessageSeq().toString()));
        e.setActorKind(ActorKind.AGENT); e.setActorParticipantId(p.getId()); e.setActorAgentIdentityId(identity.getId());
        e.setActorDisplayNameSnapshot(m.getSenderDisplayNameSnapshot()); em.persist(e);
        return new AppendResult(m.getId().toString(), m.getMessageSeq().toString(), new EventReceipt(e.getId(), e.getSeq().toString()));
    }

    private static boolean replySettlementEligible(AiTeamCall call) {
        if (call.getSettlementState() == SettlementState.SETTLED && call.getUsageStatus() == UsageStatus.REPORTED) return true;
        return call.getSettlementState() == SettlementState.RESERVED && call.getUsageStatus() == UsageStatus.UNKNOWN
                && Long.valueOf(1).equals(call.getSettledModelCalls()) && Long.valueOf(0).equals(call.getSettledTokens())
                && call.getSettlementRevision() != null && call.getSettlementRevision() > 0 && call.getUsageJson() != null;
    }

    @Override public EventReceipt appendEvent(EventAppend c) {
        transaction(); if (c == null) throw invalid(); var s = session(c.sessionId());
        if (c.actorSource() instanceof LedgerActor ledger) return ledgerEvent(s, c.payload(), ledger);
        if (c.actorSource() instanceof UserLifecycleActor user) return ledgerEvent(s, c.payload(), user.ledger(), user);
        if (c.actorSource() instanceof SystemLifecycleActor system) return ledgerEvent(s, c.payload(), system.ledger(), system);
        if (c.payload() instanceof ReceptionChanged change) {
            var r = reception(s.getId(), change.receptionOperationId());
            if (!(c.actorSource() instanceof SessionServiceActor)
                    && (!(c.actorSource() instanceof ReceptionActor actor) || !r.getId().equals(actor.receptionOperationId()))) throw invalid();
            return persist(s, null, "reception.changed", c.actorSource(), new TeamViews.ReceptionChanged(r.getId(), r.getStatus(),
                    read(r.getResultJson(), TeamViews.Result.class), read(r.getErrorJson(), TeamViews.Error.class)));
        }
        if (!(c.actorSource() instanceof ActiveUserActor)) throw invalid();
        if (c.payload() instanceof ParticipantChanged change) {
            var p = em.find(AiTeamParticipant.class, change.participantId());
            if (p == null || !s.getId().equals(p.getSessionId())) throw invalid();
            return persist(s, null, "participant.changed", c.actorSource(),
                    new TeamViews.ParticipantChanged(p.getId(), p.getRevision().toString(), p.getState()));
        }
        if (c.payload() instanceof TopicChanged change) {
            var t = em.find(AiTeamTopic.class, change.topicId());
            if (t == null || !s.getId().equals(t.getSessionId())) throw invalid();
            return persist(s, t.getId(), "topic.changed", c.actorSource(),
                    new TeamViews.TopicChanged(t.getId(), t.getRevision().toString(), t.getState()));
        }
        throw invalid();
    }

    private EventReceipt ledgerEvent(AiChatSession s, TranscriptEvent change, LedgerActor source) {
        return ledgerEvent(s, change, source, source);
    }

    private EventReceipt ledgerEvent(AiChatSession s, TranscriptEvent change, LedgerActor source, EventActorSource actor) {
        if (source == null) throw invalid();
        var w = em.find(AiTeamWorkItem.class, source.workItemId());
        if (w == null || !s.getId().equals(w.getSessionId())) throw invalid();
        AiTeamRun r = source.runId() == null ? null : em.find(AiTeamRun.class, source.runId());
        AiTeamCall c = source.callId() == null ? null : em.find(AiTeamCall.class, source.callId());
        if (source.runId() != null && (r == null || !s.getId().equals(r.getSessionId()) || !w.getId().equals(r.getWorkItemId())
                || !w.getTopicId().equals(r.getTopicId()))) throw invalid();
        if (source.callId() != null && (r == null || c == null || !s.getId().equals(c.getSessionId())
                || !w.getId().equals(c.getWorkItemId()) || !r.getId().equals(c.getRunId()) || !w.getTopicId().equals(c.getTopicId()))) throw invalid();
        TeamViews.EventPayload payload; String type;
        if (change instanceof WorkItemChanged x && w.getId().equals(x.workItemId())) {
            type = "work_item.changed"; payload = new TeamViews.WorkItemChanged(w.getId(), w.getTopicId(), w.getActiveRunId(),
                    w.getRevision().toString(), w.getState(), w.getOutcome(), w.getInitiatorUserId().toString(), w.getExecutionOwnerId());
        } else if (change instanceof RunChanged x && r != null && w.getId().equals(x.workItemId()) && r.getId().equals(x.runId())) {
            type = "run.changed"; payload = new TeamViews.RunChanged(w.getId(), r.getId(), r.getTopicId(), r.getAttempt(),
                    r.getRevision().toString(), r.getState(), r.getOutcome());
        } else if (change instanceof CallChanged x && c != null && w.getId().equals(x.workItemId())
                && r.getId().equals(x.runId()) && c.getId().equals(x.callId())) {
            type = "call.changed"; payload = new TeamViews.CallChanged(w.getId(), r.getId(), c.getId(), c.getTopicId(),
                    c.getRevision().toString(), c.getCallKind(), c.getStatus(), c.getSpeakerParticipantId(), c.getSpeakerAgentIdentityId(),
                    c.getUsageStatus(), c.getSettlementState(), c.getSettledModelCalls().toString(), c.getSettledTokens().toString(), c.getReservedTokens().toString());
        } else throw invalid();
        if (actor instanceof UserLifecycleActor user) {
            var account = users.requireActive(user.userId());
            var event = baseEvent(s, w.getTopicId(), type, payload);
            event.setActorKind(ActorKind.USER); event.setActorUserId(account.getId());
            event.setActorDisplayNameSnapshot(filter.filter(account.getUsername()));
            em.persist(event); return new EventReceipt(event.getId(), event.getSeq().toString());
        }
        if (actor instanceof SystemLifecycleActor) {
            var event = baseEvent(s, w.getTopicId(), type, payload);
            event.setActorKind(ActorKind.SYSTEM); event.setActorProducer(Producer.ORCHESTRATOR);
            em.persist(event); return new EventReceipt(event.getId(), event.getSeq().toString());
        }
        String participantId = c == null ? w.getExecutionOwnerId() : c.getSpeakerParticipantId();
        var participant = em.find(AiTeamParticipant.class, participantId);
        if (participant == null || !s.getId().equals(participant.getSessionId()) || participant.getKind() != ParticipantKind.AGENT
                || (c != null && !Objects.equals(c.getSpeakerAgentIdentityId(), participant.getAgentIdentityId()))) throw invalid();
        var identity = em.find(AiTeamIdentity.class, participant.getAgentIdentityId());
        if (identity == null) throw invalid();
        var event = baseEvent(s, w.getTopicId(), type, payload);
        event.setActorKind(ActorKind.AGENT); event.setActorParticipantId(participant.getId());
        event.setActorAgentIdentityId(identity.getId()); event.setActorDisplayNameSnapshot(filter.filter(participant.getDisplayNameSnapshot()));
        em.persist(event); return new EventReceipt(event.getId(), event.getSeq().toString());
    }

    private EventReceipt persist(AiChatSession s, String topic, String type, EventActorSource source, TeamViews.EventPayload payload) {
        var e = baseEvent(s, topic, type, payload);
        if (source instanceof SessionServiceActor) { e.setActorKind(ActorKind.SYSTEM); e.setActorProducer(Producer.SESSION_SERVICE); }
        else {
            Long actor = source instanceof ReceptionActor r ? reception(s.getId(), r.receptionOperationId()).getRequesterUserId()
                    : source instanceof ActiveUserActor u ? u.userId() : null;
            var user = users.requireActive(actor); e.setActorKind(ActorKind.USER); e.setActorUserId(user.getId());
            e.setActorDisplayNameSnapshot(filter.filter(user.getUsername()));
        }
        em.persist(e); return new EventReceipt(e.getId(), e.getSeq().toString());
    }
    private AiTeamEvent baseEvent(AiChatSession s, String topic, String type, TeamViews.EventPayload payload) {
        var e = new AiTeamEvent(); e.setId(UUID.randomUUID().toString()); e.setSessionId(s.getId()); e.setTopicId(topic);
        s.setLastEventSeq(Math.addExact(s.getLastEventSeq(), 1)); e.setSeq(s.getLastEventSeq());
        e.setSchemaVersion(1); e.setType(type); e.setOccurredAt(now());
        try { e.setPayloadJson(json.writeValueAsString(payload)); }
        catch (Exception failure) { throw new TeamFailure(503, "SERIALIZATION_UNAVAILABLE"); }
        return e;
    }
    private AiChatSession session(String id) {
        if (id == null) throw invalid(); var s = em.find(AiChatSession.class, id);
        if (s == null) throw new TeamFailure(404, "SESSION_NOT_FOUND"); return s;
    }
    private AiTeamReceptionOperation reception(String session, String id) {
        if (id == null) throw invalid(); var r = em.find(AiTeamReceptionOperation.class, id);
        if (r == null || !session.equals(r.getSessionId())) throw invalid(); return r;
    }
    private <T> T read(String value, Class<T> type) {
        if (value == null) return null;
        try { return json.readValue(value, type); } catch (Exception e) { throw new TeamFailure(503, "RECEPTION_INTEGRITY_ERROR"); }
    }
    private static void transaction() {
        // This checks transaction participation only, not whether a database row lock is held.
        if (!TransactionSynchronizationManager.isActualTransactionActive()) throw new TeamFailure(409, "TRANSCRIPT_TRANSACTION_REQUIRED");
    }
    private static TeamFailure invalid() { return new TeamFailure(400, "INVALID_TRANSCRIPT_APPEND"); }
    private static LocalDateTime now() { return LocalDateTime.now(ZoneOffset.UTC); }
}

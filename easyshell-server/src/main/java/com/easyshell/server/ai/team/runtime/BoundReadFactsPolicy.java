package com.easyshell.server.ai.team.runtime;

import com.easyshell.server.ai.model.entity.AiChatSession;
import com.easyshell.server.ai.resource.ResourceScope;
import com.easyshell.server.ai.team.entity.TeamTypes.RuntimeMode;
import com.easyshell.server.ai.team.execution.*;
import com.easyshell.server.ai.team.execution.TeamExecutionTypes.*;
import com.easyshell.server.ai.team.runtime.facts.RuntimeBoundModelScopeCodec;
import com.easyshell.server.ai.team.runtime.facts.BoundFactsPorts;
import java.util.Objects;
import static com.easyshell.server.ai.team.runtime.TeamRuntimePolicy.*;

/** Central B4 branch. All live resource rules remain in ResourceAgentService through owner ports. */
public final class BoundReadFactsPolicy {
    public static final String ENABLED_PROPERTY = "easyshell.ai.team.bound-read.enabled";
    private final boolean enabled;
    private final ConsultationRuntimePolicy consultation;
    private final BoundFactsPorts.Resources resources;
    private final ResourceScopeVerifier verifier;
    private final RuntimeBoundModelScopeCodec codec;
    public BoundReadFactsPolicy(boolean enabled, ConsultationRuntimePolicy consultation, BoundFactsPorts.Resources resources,
            ResourceScopeVerifier verifier, RuntimeBoundModelScopeCodec codec) {
        this.enabled = enabled; this.consultation = Objects.requireNonNull(consultation);
        this.resources = Objects.requireNonNull(resources); this.verifier = Objects.requireNonNull(verifier); this.codec = Objects.requireNonNull(codec);
    }
    /** Scheduling/public capability hint only. Never resolves resources or acquires write locks. */
    public void requireReadOnlyHint(AiChatSession session) {
        require(enabled && consultation.enabled(), "BOUND_READ_DISABLED");
        require(session != null && session.getRuntimeMode() == RuntimeMode.CONSULTATION_V1 && session.getResourceAgentId() != null
                && session.getArchivedAt() == null && session.getTeamEnabledAt() != null, "BOUND_SESSION_REQUIRED");
    }
    public void requirePreacquired(AiChatSession session, ResourceScope scope) {
        requireReadOnlyHint(session);
        require(scope != null
                && Objects.equals(session.getResourceAgentId(), scope.resourceAgentId()), "BOUND_SESSION_REQUIRED");
        resources.requireExactReadScopeInCurrentTransaction(scope);
    }
    public BoundReadScope verifyDocument(com.easyshell.server.ai.team.entity.AiTeamWorkItem work) {
        require(enabled && consultation.enabled(), "BOUND_READ_DISABLED");
        require(org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive()
                && !org.springframework.transaction.support.TransactionSynchronizationManager.isCurrentTransactionReadOnly(),
                "RUNTIME_WRITE_TRANSACTION_REQUIRED");
        var node = new com.fasterxml.jackson.databind.ObjectMapper().findAndRegisterModules();
        Initiator actor;
        // The strict codec reads actor from the typed document; trusted work user is still authoritative.
        try {
            var tree = node.readTree(work.getScopeSnapshotJson()).path("snapshot").path("authorizationScope");
            actor = new Initiator(Long.toString(work.getInitiatorUserId()), tree.path("sourceIp").textValue());
        } catch (Exception invalid) { throw failure("INVALID_BOUND_SCOPE"); }
        var scope = codec.decodeAndVerify(work.getScopeSnapshotJson(), new ModelScopeCodec.Expected(work.getScopeSnapshotId(), 2,
                work.getScopeDigest(), work.getScopeCapturedAt().toInstant(java.time.ZoneOffset.UTC), work.getSessionId(), actor,
                work.getBindingResourceAgentId()));
        require(scope instanceof BoundReadScope, "INVALID_BOUND_SCOPE");
        var bound = (BoundReadScope) scope;
        try {
            var snapshot = node.readValue(work.getScopeSnapshotJson(), RuntimeBoundModelScopeCodec.BoundDocument.class).snapshot();
            require(snapshot.work().equals(new WorkRef(work.getSessionId(), work.getTopicId(), work.getId()))
                    && snapshot.root().equals(new WorkRef(work.getSessionId(), work.getTopicId(), work.getRootWorkItemId()))
                    && Objects.equals(snapshot.parentSnapshotId(), work.getParentScopeSnapshotId())
                    && Objects.equals(work.getScopeSchemaVersion(), 2), "BOUND_SCOPE_RELATION_MISMATCH");
        } catch (com.fasterxml.jackson.core.JsonProcessingException invalid) { throw failure("INVALID_BOUND_SCOPE"); }
        require(Objects.equals(work.getScopeMembershipRevision(), bound.membershipRevision()), "BOUND_MEMBERSHIP_MISMATCH");
        require(verifier.lockAndVerify(bound, ResourceScopeVerifier.Purpose.MODEL_ADMISSION).verifiedScope().equals(bound), "BOUND_SCOPE_CHANGED");
        return bound;
    }
}

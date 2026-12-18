package com.easyshell.server.ai.evidence;

import com.easyshell.server.ai.activity.SiteRecords;
import com.easyshell.server.ai.context.SessionMutationLease;
import com.easyshell.server.ai.model.dto.AiChatRequest;
import com.easyshell.server.ai.model.entity.AiChatSession;
import com.easyshell.server.ai.ops.AiOpsIncidentContext;
import com.easyshell.server.ai.repository.AiChatSessionRepository;
import com.easyshell.server.ai.security.ChatAdmissionRejection;
import com.easyshell.server.ai.service.AiChatQueueRepository;
import com.easyshell.server.ai.service.ChatSessionLinks;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.security.LiteUserAccess;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.concurrent.CompletableFuture;

/** Resolve a shared incident independently of permission to append to its investigation. */
@Service
@RequiredArgsConstructor
public class IncidentReviews {
    private final LiteUserAccess users;
    private final SiteRecords site;
    private final AiOpsIncidentContext incidents;
    private final SessionMutationLease leases;
    private final AiChatSessionRepository sessions;
    private final AiChatQueueRepository queue;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;

    /** An absent session means the caller must create a new root with the given read-only binding. */
    public record Admission(AiChatSession session, String ref, boolean reviewOnly, String fromSessionId) {
        public Admission {
            if (fromSessionId != null && (!reviewOnly || session != null || fromSessionId.isBlank())) {
                throw new IllegalArgumentException("Only a separate review can have an origin");
            }
        }
    }

    public Admission reserve(AiChatRequest request, Long actor, CompletableFuture<Void> finalized, ChatSessionLinks links) {
        String ref = request.getIncidentRef() != null ? request.getIncidentRef() : links.incidentRef();
        if (ref == null) return null;
        if (!request.isSiteSubmission()) throw new ChatAdmissionRejection(403, "Interactive review required");
        users.requireActive(actor);
        if (!ref.matches("ops:[1-9][0-9]{0,18}")) throw new ChatAdmissionRejection(400, "Invalid incident reference");
        long id;
        try {
            id = Long.parseLong(ref.substring(4));
        } catch (NumberFormatException invalid) {
            throw new ChatAdmissionRejection(400, "Invalid incident reference");
        }
        if (Boolean.FALSE.equals(request.getEnableTools())) {
            if (request.getIncidentRef() != null) {
                throw new ChatAdmissionRejection(403, "Enable tools to look up an incident");
            }
        } else {
            requireVisible(actor, ref);
        }

        String sid = request.getSessionId();
        if (sid == null || sid.isBlank()) return new Admission(null, ref, true, null);
        if (!ref.equals(links.incidentRef())) throw new ChatAdmissionRejection(409, "SESSION_BINDING_CONFLICT");
        var separate = new Admission(null, ref, true, sid);
        // Reject obvious non-candidates before touching their lease. In particular the initial
        // worker may have claimed a startup but not yet reserved its chat run. This shortcut
        // can only select isolation; all append conditions are checked under the lease below.
        if (jdbc.queryForList("""
                SELECT s.id FROM ai_chat_session s
                LEFT JOIN ai_ops_start a ON a.session_id=s.id AND a.actor_id=s.user_id
                WHERE s.id=? AND s.user_id=? AND s.archived_at IS NULL AND s.parent_session_id IS NULL
                    AND (s.review_incident_ref=? OR (s.review_incident_ref IS NULL AND a.status='COMPLETED'
                        AND a.run_id IS NOT NULL AND a.incident_id=?))
                """, String.class, sid, actor, ref, id).isEmpty()
                || queue.hasActiveRun(sid) || hasOpenTurn(sid)) return separate;
        SessionMutationLease.Token token;
        try {
            token = leases.reserveUntilFinalized(sid, finalized);
        } catch (BusinessException busy) {
            if (busy.getCode() == 409) return separate;
            throw busy;
        }
        // The same lease guards initial startup, pending continuation resume, and user edits.
        // Never pass a failed reservation through ordinary new-message admission.
        try {
            var accepted = transactions.execute(status -> {
                // A queued send-now can still own the original session row in its outer transaction.
                if (queue.hasActiveRun(sid) || hasOpenTurn(sid)) return separate;
                var session = sessions.findByIdForUpdate(sid).orElse(null);
                if (session == null || !sid.equals(session.getId()) || !actor.equals(session.getUserId())
                        || session.getArchivedAt() != null || session.getParentSessionId() != null
                        || session.getResourceAgentId() != null || session.getWorkspaceClusterId() != null) return separate;
                if (session.getReviewIncidentRef() != null) {
                    return ref.equals(session.getReviewIncidentRef()) ? new Admission(session, ref, true, null) : separate;
                }
                if (!currentInvestigation(sid, actor, ref)) return separate;
                return new Admission(session, ref, request.getIncidentRef() != null, null);
            });
            if (accepted == null || accepted.session() == null) {
                token.close();
                return separate;
            }
            return accepted;
        } catch (RuntimeException | Error failure) {
            token.close();
            throw failure;
        }
    }

    /** The destination is locked by admission. Never take a second transcript lock. */
    public void requireOrigin(Admission review) {
        String origin = review.fromSessionId();
        if (origin != null && !review.ref().equals(ChatSessionLinks.read(jdbc, origin).incidentRef())) {
            throw new ChatAdmissionRejection(409, "SESSION_BINDING_CONFLICT");
        }
    }

    public void revalidate(AiChatSession session, Long actor, String ref, boolean tools) {
        requireBinding(session, actor, ref);
        if (tools) requireVisible(actor, ref);
    }

    /** Check only the binding while the session is locked. Detail reads use their own transaction. */
    public void requireBinding(AiChatSession session, Long actor, String ref) {
        if (!actor.equals(session.getUserId()) || session.getArchivedAt() != null || session.getParentSessionId() != null
                || session.getResourceAgentId() != null || session.getWorkspaceClusterId() != null
                || !ref.equals(ChatSessionLinks.read(jdbc, session.getId()).incidentRef())
                || !(ref.equals(session.getReviewIncidentRef()) || currentInvestigation(session.getId(), actor, ref))) {
            throw new BusinessException(409, "Incident review binding changed");
        }
    }

    private void requireVisible(Long actor, String ref) {
        if (!ref.equals(site.read(actor, ref).get("ref"))) {
            throw new ChatAdmissionRejection(404, "Incident unavailable");
        }
    }

    private boolean currentInvestigation(String sid, Long actor, String ref) {
        if (jdbc.queryForList("""
                SELECT incident_id FROM ai_ops_start WHERE session_id=? AND actor_id=? AND status='COMPLETED'
                    AND run_id IS NOT NULL AND incident_id=?
                """, Long.class, sid, actor, Long.parseLong(ref.substring(4))).isEmpty()) return false;
        try {
            return incidents.findBySession(sid).filter(incident -> incident.active() && actor.equals(incident.actorId())
                    && ref.equals("ops:" + incident.incidentId())).isPresent();
        } catch (BusinessException unavailable) {
            if (unavailable.getCode() >= 500) throw unavailable;
            return false;
        }
    }

    private boolean hasOpenTurn(String sid) {
        return !jdbc.queryForList("""
                SELECT id FROM ai_chat_turn WHERE session_id=?
                    AND status NOT IN ('COMPLETED','FAILED','CANCELLED','UNKNOWN') LIMIT 1
                """, String.class, sid).isEmpty();
    }
}

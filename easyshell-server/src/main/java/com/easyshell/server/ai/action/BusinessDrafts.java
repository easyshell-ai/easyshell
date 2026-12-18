package com.easyshell.server.ai.action;

import com.easyshell.server.ai.assistant.AssistantTools;
import com.easyshell.server.ai.orchestrator.OrchestratorRequest;
import com.easyshell.server.ai.service.HumanTurnProof;
import com.easyshell.server.common.exception.BusinessException;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static com.easyshell.server.ai.action.DraftInputs.encode;

@Service
@RequiredArgsConstructor
public class BusinessDrafts {
    static final String PLAN = "OPS_PLAN";
    static final String SCAN = "SECURITY_SCAN";
    static final String MANUAL = "MANUAL_PLAN";
    private static final Set<String> STEPS = Set.of(PLAN, SCAN, MANUAL);

    private final JdbcTemplate jdbc;
    private final HumanTurnProof proofs;
    private final DraftInputs inputs;
    private final DraftTargets targets;
    private final DraftPublication publication;

    /** The server assigns one slot per assembled call, across all form types. */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void prepare(OrchestratorRequest request, String type, int stepOrdinal, Map<String, String> suggestions) {
        if (request.readOnlyTurn() || AssistantTools.retrievalOnly(request) || request.getToolContext() == null
                || stepOrdinal < 1 || type == null || !STEPS.contains(type)) throw new BusinessException(403, "CHAT_DRAFT_RESTRICTED");
        var hints = suggestions == null ? Map.<String, String>of() : suggestions;
        if (!DraftInputs.validSuggestions(type, hints)) throw DraftInputs.invalid();
        // Resolve the lock from server-owned identifiers, then check the full proof under that lock.
        var locked = jdbc.queryForList("""
                SELECT run_id FROM ai_chat_human_turn WHERE actor_id=? AND session_id=? AND turn_id=(
                    SELECT turn_id FROM ai_chat_run_attempt WHERE run_id=? AND session_id=?) FOR UPDATE
                """, String.class, request.getUserId(), request.getSessionId(), request.getRun().runId(), request.getSessionId());
        if (locked.size() != 1) throw conflict();
        var admission = proofs.requireDraft(request);
        var proof = admission.root();
        if (!locked.get(0).equals(proof.runId())) throw conflict();
        record Owner(String producer, String type) {}
        var existing = jdbc.query("""
                SELECT run_id,step_key FROM ai_chat_business_draft WHERE actor_id=? AND submission_digest=? AND step_ordinal=?
                """, (rs, n) -> new Owner(rs.getString("run_id"), rs.getString("step_key")),
                proof.actor(), proof.submissionDigest(), stepOrdinal);
        if (existing.equals(List.of(new Owner(admission.producer(), type)))) return;
        if (!existing.isEmpty()) throw conflict();
        var selected = MANUAL.equals(type) ? DraftTargets.Snapshot.EMPTY
                : targets.initial(request.getToolContext(), type, hints);
        var fields = inputs.suggest(type, hints, List.copyOf(selected.generations().keySet()));
        jdbc.update("""
                INSERT INTO ai_chat_business_draft(draft_id,actor_id,submission_digest,step_key,step_ordinal,session_id,
                    turn_id,run_id,user_message_id,fields_json,targets_json,chat_provider,chat_model) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?)
                """, UUID.randomUUID().toString(), proof.actor(), proof.submissionDigest(), type, stepOrdinal, proof.sessionId(),
                proof.turnId(), admission.producer(), proof.messageId(), encode(fields), encode(selected),
                request.getProvider(), request.getModel());
        if (!admission.equals(proofs.requireDraft(request)) || request.readOnlyTurn()) throw conflict();
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void publish(long actor, String session, String run, long answer) {
        publication.publish(actor, session, run, answer);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void recordPlan(long actor, String draftId, long version, String digest, long id, long submittedVersion,
                           com.easyshell.server.ai.ops.AiOpsModels.PlanInput input, String configuration) {
        DraftReceipts.plan(jdbc, actor, draftId, version, digest, id, submittedVersion, input, configuration);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void recordScan(String draftId, long version, com.easyshell.server.hostsecurity.entity.HostSecurityScan scan) {
        DraftReceipts.scan(jdbc, draftId, version, scan);
    }

    /** A receipt is private to the original form, not to the current viewer of a shared session. */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public DraftReceipts.Verified verifiedReceipt(long actor, String draftId) {
        var row = publication.byId(actor, draftId, false);
        return row == null ? null : verifiedReceipt(actor, row);
    }

    private DraftReceipts.Verified verifiedReceipt(long actor, DraftPublication.Row row) {
        if (row.cancelled()) return DraftCancellation.verified(jdbc, actor, row);
        if (row.businessId() == null || row.stale() || !targets.review(actor, row, false)) return null;
        return DraftReceipts.verified(jdbc, row.id(), actor);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public BusinessDraft evidence(long actor, String session, long evidenceId) {
        var row = publication.byEvidence(actor, evidenceId);
        return row == null || !session.equals(row.session()) ? null : view(actor, row);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public BusinessDraft get(long actor, String id) {
        return view(actor, require(actor, id, false));
    }

    public record Update(long id, String kind, String status, String content) {}
    public record Reply(String status, String content, boolean watching, List<Update> updates) {
        Reply(String status) { this(status, null, false, List.of()); }
    }

    @Transactional(isolation = Isolation.READ_COMMITTED, readOnly = true)
    public Reply reply(long actor, String id) {
        var draft = require(actor, id, false);
        var source = verifiedReceipt(actor, draft);
        if (source == null) return new Reply("WITHDRAWN");
        var accepted = jdbc.query("""
                SELECT r.state,s.status,s.finished,s.content,s.content_truncated,i.source_ref,r.watch_at
                FROM ai_chat_draft_receipt r
                LEFT JOIN ai_chat_run_snapshot s ON s.run_id=r.run_id AND s.session_id=r.session_id
                LEFT JOIN ai_chat_input i ON i.run_id=s.run_id AND i.session_id=r.session_id AND i.input_kind='DRAFT_RECEIPT'
                    AND i.execution_user_id=r.actor_id AND i.requested_by=r.actor_id AND i.decision=?
                    AND i.delivery='DECISION' AND i.continuation_id IS NULL
                    AND NOT EXISTS (SELECT 1 FROM ai_chat_input x WHERE x.run_id=i.run_id AND x.id<>i.id)
                WHERE r.draft_id=? AND r.actor_id=? AND r.session_id=? AND r.producer_run_id=? AND r.turn_id=?
                """, (rs, n) -> {
            String status = replyStatus(rs, id);
            return new Reply(status, "COMPLETED".equals(status) ? rs.getString("content") : null,
                    rs.getObject("watch_at") != null, List.of());
        }, source.decision(), id, actor, draft.session(), draft.run(), draft.turn());
        if (accepted.size() != 1) return new Reply("UNKNOWN");
        var first = accepted.get(0);
        if (draft.cancelled() || "WITHDRAWN".equals(first.status()) || "UNKNOWN".equals(first.status())) return first;
        record Entry(Update update, String key) {}
        var events = jdbc.query("""
                SELECT e.id,e.kind,e.event_key,e.state,s.status,s.finished,s.content,s.content_truncated,i.source_ref
                FROM ai_chat_draft_event e
                LEFT JOIN ai_chat_run_snapshot s ON s.run_id=e.run_id AND s.session_id=?
                LEFT JOIN ai_chat_input i ON i.run_id=s.run_id AND i.session_id=s.session_id AND i.input_kind='DRAFT_RECEIPT'
                    AND i.execution_user_id=? AND i.requested_by=? AND i.decision=e.kind AND i.delivery='DECISION'
                    AND i.continuation_id IS NULL
                    AND NOT EXISTS (SELECT 1 FROM ai_chat_input x WHERE x.run_id=i.run_id AND x.id<>i.id)
                WHERE e.draft_id=? AND e.state<>'WITHDRAWN' ORDER BY e.id DESC LIMIT 20
                """, (rs, n) -> {
            long event = rs.getLong("id");
            String status = replyStatus(rs, id + ":" + event);
            return new Entry(new Update(event, rs.getString("kind"), status,
                    "COMPLETED".equals(status) ? rs.getString("content") : null), rs.getString("event_key"));
        }, draft.session(), actor, actor, id);
        // An answer can supersede a wait even while its private model stream is in flight.
        if (events.stream().anyMatch(e -> isWait(e.update().kind()))) {
            var current = DraftOutcome.read(jdbc, id);
            events.removeIf(e -> isWait(e.update().kind()) && (current == null
                    || !e.update().kind().equals(current.kind()) || !e.key().equals(current.key())));
        }
        java.util.Collections.reverse(events);
        return new Reply(first.status(), first.content(), first.watching(), events.stream().map(Entry::update).toList());
    }

    private static boolean isWait(String kind) {
        return "WAITING_QUESTION".equals(kind) || "WAITING_APPROVAL".equals(kind);
    }

    private static String replyStatus(java.sql.ResultSet rs, String reference) throws java.sql.SQLException {
        String state = rs.getString("state");
        if ("PENDING".equals(state) || "WITHDRAWN".equals(state)) return state;
        if (!"ASSOCIATED".equals(state) || !reference.equals(rs.getString("source_ref"))) return "UNKNOWN";
        if (!rs.getBoolean("finished")) return "RUNNING";
        return "COMPLETED".equals(rs.getString("status")) && !rs.getBoolean("content_truncated") ? "COMPLETED" : "FAILED";
    }

    private BusinessDraft view(long actor, DraftPublication.Row row) {
        if (row.businessId() != null || row.cancelled()) {
            return new BusinessDraft(row.id(), row.version(), row.type(), DraftInputs.empty(), false,
                    row.businessId(), row.cancelled(), null);
        }
        if (!row.stale() && !targets.review(actor, row, false)) {
            // Invalidate once, including the version. An old tab echoing the same host IDs cannot
            // rebind a reinstalled host; the new version starts with an empty selector.
            var cleared = row.fields().withoutTargets();
            if (jdbc.update("""
                    UPDATE ai_chat_business_draft SET stale_targets=TRUE,version=version+1,fields_json=?,targets_json=?
                    WHERE draft_id=? AND actor_id=? AND version=? AND business_id IS NULL AND cancelled_at IS NULL
                    """, encode(cleared), encode(DraftTargets.Snapshot.EMPTY), row.id(), actor, row.version()) != 1) {
                return view(actor, require(actor, row.id(), true));
            }
            return new BusinessDraft(row.id(), row.version() + 1, row.type(), cleared, true, null);
        }
        return new BusinessDraft(row.id(), row.version(), row.type(), row.fields(), row.stale(), null, false,
                row.targets().targetSource());
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public BusinessDraft cancel(long actor, String id, long version) {
        var row = require(actor, id, true);
        if (version < 1 || MANUAL.equals(row.type()) || row.businessId() != null) throw conflict();
        if (row.cancelled()) {
            if (version != row.version() - 1 || DraftCancellation.verified(jdbc, actor, row) == null) throw conflict();
            return view(actor, row);
        }
        if (version != row.version() || jdbc.update("""
                UPDATE ai_chat_business_draft SET cancelled_at=CURRENT_TIMESTAMP(6),version=version+1
                WHERE draft_id=? AND actor_id=? AND version=? AND business_id IS NULL AND cancelled_at IS NULL
                """, id, actor, version) != 1) throw conflict();
        var cancelled = require(actor, id, false);
        DraftCancellation.record(jdbc, actor, cancelled);
        return view(actor, cancelled);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public BusinessDraft edit(long actor, String id, String body) {
        var row = require(actor, id, true);
        if (MANUAL.equals(row.type()) || row.businessId() != null || row.cancelled()) throw conflict();
        var edit = inputs.edit(row.type(), body);
        if (edit.version() != row.version()) throw conflict();
        var fields = edit.fields();
        boolean plan = PLAN.equals(row.type());
        boolean same = row.fields().sameHosts(fields, plan);
        var reviewed = targets.selection(actor, edit, !same);
        // Check the original selection last. A description-only edit must never refresh a
        // generation, including when a reinstall races the selection lookup itself.
        boolean current = same ? row.targets().matches(reviewed) : targets.review(actor, row, false);
        if (!current) throw conflict();
        if (plan) {
            boolean switchedToNetwork = !fields.hasHosts() && fields.hasOtherTargets() && !row.fields().hasOtherTargets();
            reviewed = reviewed.withSource(same && !switchedToNetwork ? row.targets().targetSource()
                    : BusinessDraft.TargetSource.MANUAL);
        }
        boolean stale = row.stale() && !fields.hasHosts() && !fields.hasOtherTargets();
        if (jdbc.update("""
                UPDATE ai_chat_business_draft SET fields_json=?,targets_json=?,stale_targets=?,version=version+1
                WHERE draft_id=? AND actor_id=? AND version=? AND business_id IS NULL AND cancelled_at IS NULL
                """, encode(fields), encode(reviewed), stale, id, actor, row.version()) != 1) throw conflict();
        return new BusinessDraft(id, row.version() + 1, row.type(), fields, stale, null, false, reviewed.targetSource());
    }

    /** Only an existing admission transaction may attach its exact receipt to the reviewed version. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void accept(long actor, String type, String draftId, long version, String key, String digest,
                       long businessId, Map<String, Long> generations) {
        if (draftId == null || !draftId.equals(key) || digest == null || !digest.matches("[0-9a-f]{64}")
                || businessId < 1 || generations == null || !PLAN.equals(type) && !SCAN.equals(type)) throw conflict();
        var row = require(actor, draftId, false);
        if (!type.equals(row.type()) || row.version() != version || row.stale() || row.cancelled()
                || !row.targets().generations().equals(generations)
                || generations.isEmpty() && !(PLAN.equals(type) && row.fields().hasOtherTargets())) throw conflict();
        if (row.businessId() == null) {
            // Scan admission already holds its host locks. Take the same order for a plan
            // from this answer, then reauthorize and fence the version under the source locks.
            if (!targets.review(actor, row, true)) throw conflict();
            row = require(actor, draftId, true);
            if (row.version() != version || row.cancelled()) throw conflict();
        }
        if (row.businessId() != null) {
            if (row.businessId() != businessId || !digest.equals(row.digest())) throw conflict();
            return;
        }
        if (jdbc.update("""
                UPDATE ai_chat_business_draft SET business_id=?,business_digest=?
                WHERE draft_id=? AND actor_id=? AND version=? AND business_id IS NULL AND cancelled_at IS NULL
                """, businessId, digest, draftId, actor, version) != 1) throw conflict();
    }

    private DraftPublication.Row require(long actor, String id, boolean lock) {
        var row = id == null || id.length() != 36 ? null : publication.byId(actor, id, lock);
        if (row == null) throw new BusinessException(404, "CHAT_DRAFT_UNAVAILABLE");
        return row;
    }

    static BusinessException conflict() {
        return new BusinessException(409, "CHAT_DRAFT_CHANGED");
    }
}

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
import java.util.Objects;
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

    /** The registered callback supplies a fixed step. Neither model call IDs nor arguments identify it. */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void prepare(OrchestratorRequest request, String type, Map<String, String> suggestions) {
        var proof = proofs.require(request);
        if (request.readOnlyTurn() || AssistantTools.retrievalOnly(request) || request.getToolContext() == null
                || type == null || !STEPS.contains(type)) throw new BusinessException(403, "CHAT_DRAFT_RESTRICTED");
        // Serialize callbacks for this admission without overwriting a previous step's suggestions or edits.
        if (jdbc.queryForList("""
                SELECT run_id FROM ai_chat_human_turn WHERE actor_id=? AND submission_digest=?
                  AND turn_id=? AND session_id=? AND message_id=? FOR UPDATE
                """, String.class, proof.actor(), proof.submissionDigest(), proof.turnId(), proof.sessionId(),
                proof.messageId()).stream().noneMatch(proof.runId()::equals)) throw conflict();
        if (!proof.equals(proofs.require(request))) throw conflict();
        if (!jdbc.queryForList("""
                SELECT draft_id FROM ai_chat_business_draft WHERE actor_id=? AND submission_digest=? AND step_key=?
                """, String.class, proof.actor(), proof.submissionDigest(), type).isEmpty()) return;
        var hints = suggestions == null ? Map.<String, String>of() : suggestions;
        var selected = MANUAL.equals(type) ? DraftTargets.Snapshot.EMPTY
                : targets.initial(request.getToolContext(), proof.question(), hints.get("host"));
        var fields = inputs.suggest(type, hints, proof.question(), List.copyOf(selected.generations().keySet()));
        jdbc.update("""
                INSERT INTO ai_chat_business_draft(draft_id,actor_id,submission_digest,step_key,session_id,
                    turn_id,run_id,user_message_id,fields_json,targets_json) VALUES(?,?,?,?,?,?,?,?,?,?)
                """, UUID.randomUUID().toString(), proof.actor(), proof.submissionDigest(), type, proof.sessionId(),
                proof.turnId(), proof.runId(), proof.messageId(), encode(fields), encode(selected));
        if (!proof.equals(proofs.require(request)) || request.readOnlyTurn()) throw conflict();
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void publish(long actor, String session, String run, long answer) {
        publication.publish(actor, session, run, answer);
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

    private BusinessDraft view(long actor, DraftPublication.Row row) {
        if (row.businessId() != null) {
            return new BusinessDraft(row.id(), row.version(), row.type(), DraftInputs.empty(), false, row.businessId());
        }
        if (!row.stale() && !row.targets().equals(targets.review(actor, row.fields(), false))) {
            // Invalidate once, including the version. An old tab echoing the same host IDs cannot
            // rebind a reinstalled host; the new version starts with an empty selector.
            var cleared = row.fields().withoutTargets();
            if (jdbc.update("""
                    UPDATE ai_chat_business_draft SET stale_targets=TRUE,version=version+1,fields_json=?,targets_json=?
                    WHERE draft_id=? AND actor_id=? AND version=? AND business_id IS NULL
                    """, encode(cleared), encode(DraftTargets.Snapshot.EMPTY), row.id(), actor, row.version()) != 1) {
                return view(actor, require(actor, row.id(), true));
            }
            return new BusinessDraft(row.id(), row.version() + 1, row.type(), cleared, true, null);
        }
        return new BusinessDraft(row.id(), row.version(), row.type(), row.fields(), row.stale(), null);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public BusinessDraft edit(long actor, String id, String body) {
        var row = require(actor, id, true);
        if (MANUAL.equals(row.type()) || row.businessId() != null) throw conflict();
        var edit = inputs.edit(row.type(), body);
        if (edit.version() != row.version()) throw conflict();
        var fields = edit.fields();
        boolean same = Objects.equals(row.fields().targetType(), fields.targetType())
                && Objects.equals(row.fields().targetIds(), fields.targetIds());
        var reviewed = targets.selection(actor, edit, !same);
        // Check the original selection last. A description-only edit must never refresh a
        // generation, including when a reinstall races the selection lookup itself.
        if (!row.targets().equals(same ? reviewed : targets.review(actor, row.fields(), false))) throw conflict();
        boolean stale = row.stale() && !fields.hasHosts() && !fields.hasOtherTargets();
        if (jdbc.update("""
                UPDATE ai_chat_business_draft SET fields_json=?,targets_json=?,stale_targets=?,version=version+1
                WHERE draft_id=? AND actor_id=? AND version=? AND business_id IS NULL
                """, encode(fields), encode(reviewed), stale, id, actor, row.version()) != 1) throw conflict();
        return new BusinessDraft(id, row.version() + 1, row.type(), fields, stale, null);
    }

    /** Only an existing admission transaction may attach its exact receipt to the reviewed version. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void accept(long actor, String type, String draftId, long version, String key, String digest,
                       long businessId, Map<String, Long> generations) {
        if (draftId == null || !draftId.equals(key) || digest == null || !digest.matches("[0-9a-f]{64}")
                || businessId < 1 || generations == null || !PLAN.equals(type) && !SCAN.equals(type)) throw conflict();
        var row = require(actor, draftId, false);
        if (!type.equals(row.type()) || row.version() != version || row.stale()
                || !row.targets().generations().equals(generations)
                || generations.isEmpty() && !(PLAN.equals(type) && row.fields().hasOtherTargets())) throw conflict();
        if (row.businessId() == null) {
            // Scan admission already holds its host locks. Take the same order for a plan
            // from this answer, then reauthorize and fence the version under the source locks.
            if (!row.targets().equals(targets.review(actor, row.fields(), true))) throw conflict();
            row = require(actor, draftId, true);
            if (row.version() != version) throw conflict();
        }
        if (row.businessId() != null) {
            if (row.businessId() != businessId || !digest.equals(row.digest())) throw conflict();
            return;
        }
        if (jdbc.update("""
                UPDATE ai_chat_business_draft SET business_id=?,business_digest=?
                WHERE draft_id=? AND actor_id=? AND version=? AND business_id IS NULL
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

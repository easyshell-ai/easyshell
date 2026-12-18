package com.easyshell.server.ai.service;

import com.easyshell.server.ai.action.BusinessDrafts;
import com.easyshell.server.ai.action.DraftOutcome;
import com.easyshell.server.ai.action.DraftReceipts;
import com.easyshell.server.ai.orchestrator.ContinuationPayload;
import com.easyshell.server.ai.service.ChatLaunch.DraftReceipt;
import com.easyshell.server.common.exception.BusinessException;
import lombok.RequiredArgsConstructor;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.Objects;

/** A committed run association, not a provider acknowledgement, retires an outbox entry. */
@Component
@RequiredArgsConstructor
class DraftReceiptDelivery {
    private final JdbcTemplate jdbc;
    private final BusinessDrafts drafts;

    static final class Withdrawn extends BusinessException {
        Withdrawn() { super(409, "CHAT_DRAFT_UNAVAILABLE"); }
    }

    /** Called under the session lock, before the run or any model call can be published. */
    void associate(DraftReceipt receipt, String run) {
        var source = require(receipt, null);
        if (!jdbc.queryForList("""
                SELECT 1 FROM ai_chat_queued_message WHERE session_id=? AND state IN ('PENDING','SENDING') LIMIT 1
                """, Integer.class, receipt.session()).isEmpty()) throw AiChatContinuationService.waitConflict();
        int changed = receipt.eventId() == null ? jdbc.update("""
                UPDATE ai_chat_draft_receipt SET state='ASSOCIATED',run_id=?
                WHERE draft_id=? AND state='PENDING' AND run_id IS NULL AND actor_id=? AND session_id=?
                    AND business_digest=?
                """, run, receipt.draftId(), receipt.actor(), receipt.session(), source.digest()) : jdbc.update("""
                UPDATE ai_chat_draft_event SET state='ASSOCIATED',run_id=?
                WHERE id=? AND draft_id=? AND state='PENDING' AND run_id IS NULL AND kind=?
                """, run, receipt.eventId(), receipt.draftId(), receipt.kind());
        if (changed != 1) throw AiChatContinuationService.waitConflict();
        ChatInputs.decision(jdbc, receipt.session(), receipt.actor(), run, null,
                new ChatInputs.Origin(ChatInputs.Kind.DRAFT_RECEIPT, receipt.actor(), receipt.reference()), receipt.kind());
    }

    UserMessage message(DraftReceipt receipt, String run) {
        var source = require(receipt, Objects.requireNonNull(run));
        var matches = jdbc.query("""
                SELECT s.run_id,s.session_id,t.active_run_id,i.source_ref,i.run_id AS input_run,i.session_id AS input_session
                FROM ai_chat_run_snapshot s JOIN ai_chat_run_attempt a ON a.run_id=s.run_id AND a.session_id=s.session_id
                JOIN ai_chat_turn t ON t.id=a.turn_id AND t.session_id=s.session_id AND t.active_run_id=s.run_id
                JOIN ai_chat_input i ON i.run_id=s.run_id AND i.execution_user_id=t.user_id AND i.requested_by=t.user_id
                WHERE s.run_id=? AND s.session_id=? AND t.user_id=? AND s.status='RUNNING' AND s.finished=FALSE
                  AND a.attempt_no=1 AND a.status='RUNNING' AND a.finished_at IS NULL
                  AND t.status='RUNNING' AND t.finished_at IS NULL AND i.input_kind='DRAFT_RECEIPT'
                  AND i.decision=? AND i.delivery='DECISION' AND i.continuation_id IS NULL
                  AND NOT EXISTS (SELECT 1 FROM ai_chat_input x WHERE x.run_id=i.run_id AND x.id<>i.id)
                """, (rs, n) -> run.equals(rs.getString(1)) && receipt.session().equals(rs.getString(2))
                && run.equals(rs.getString(3)) && receipt.reference().equals(rs.getString(4))
                && run.equals(rs.getString(5)) && receipt.session().equals(rs.getString(6)),
                run, receipt.session(), receipt.actor(), receipt.kind());
        if (!matches.equals(java.util.List.of(true))) throw new Withdrawn();
        String payload = receipt.eventId() == null ? source.json()
                : "{\"currentOutcome\":\"" + receipt.kind() + "\",\"originalAcceptance\":" + source.json() + "}";
        return UserMessage.builder().text(payload)
                .metadata(Map.of(ContinuationPayload.REFERENCE, ContinuationPayload.RECEIPT)).build();
    }

    private DraftReceipts.Verified require(DraftReceipt receipt, String run) {
        var source = drafts.verifiedReceipt(receipt.actor(), receipt.draftId());
        if (source == null || !receipt.session().equals(source.session())
                || !Objects.equals(receipt.provider(), source.provider()) || !Objects.equals(receipt.model(), source.model())) {
            throw new Withdrawn();
        }
        if (receipt.eventId() != null) {
            if (!"ACCEPTED".equals(source.decision()) || !"ASSOCIATED".equals(source.state())) throw new Withdrawn();
            requireEvent(receipt, run);
        } else {
            String expected = run == null ? "PENDING" : "ASSOCIATED";
            if (!expected.equals(source.state()) || !Objects.equals(run, source.run())
                    || !receipt.kind().equals(source.decision())) throw new Withdrawn();
        }
        return source;
    }

    private void requireEvent(DraftReceipt receipt, String run) {
        var outcome = DraftOutcome.read(jdbc, receipt.draftId());
        if (outcome == null || "WITHDRAWN".equals(outcome.kind()) || !outcome.kind().equals(receipt.kind())) throw new Withdrawn();
        var rows = jdbc.query("""
                SELECT e.draft_id,e.kind,e.event_key,e.run_id FROM ai_chat_draft_event e
                JOIN ai_chat_draft_receipt r ON r.draft_id=e.draft_id
                JOIN ai_chat_run_snapshot s ON s.session_id=r.session_id AND s.run_id=r.run_id AND s.finished=TRUE
                WHERE e.id=? AND e.draft_id=? AND e.state=? AND r.state='ASSOCIATED'
                  AND NOT EXISTS (SELECT 1 FROM ai_chat_draft_event earlier
                      WHERE earlier.draft_id=e.draft_id AND earlier.id<e.id AND earlier.state='PENDING')
                """, (rs, n) -> receipt.draftId().equals(rs.getString(1)) && outcome.kind().equals(rs.getString(2))
                && outcome.key().equals(rs.getString(3)) && Objects.equals(run, rs.getString(4)),
                receipt.eventId(), receipt.draftId(), run == null ? "PENDING" : "ASSOCIATED");
        if (!rows.equals(java.util.List.of(true))) throw new Withdrawn();
    }
}

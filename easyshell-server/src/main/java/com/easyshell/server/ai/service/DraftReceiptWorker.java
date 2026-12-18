package com.easyshell.server.ai.service;

import com.easyshell.server.ai.service.ChatLaunch.DraftReceipt;
import com.easyshell.server.common.exception.BusinessException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Only an unassociated outbox row can retry admission. The business submission is never retried. */
@Slf4j
@Component
@RequiredArgsConstructor
public class DraftReceiptWorker {
    private final JdbcTemplate jdbc;
    private final AiChatService chat;
    private final DraftOutcomeWatch watch;

    @Scheduled(fixedDelayString = "${easyshell.chat.draft-receipt-interval-ms:3000}",
            initialDelayString = "${easyshell.chat.draft-receipt-interval-ms:3000}")
    public void dispatchDue() {
        dispatch(null);
    }

    public void dispatch(String session) {
        var watched = jdbc.queryForList("""
                SELECT draft_id FROM ai_chat_draft_receipt WHERE watch_at<=CURRENT_TIMESTAMP(6)
                  AND (? IS NULL OR session_id=?) ORDER BY watch_at,draft_id LIMIT 32
                """, String.class, session, session);
        for (var draft : watched) {
            try {
                watch.reconcile(draft);
            } catch (RuntimeException unavailable) {
                log.warn("Draft outcome observation deferred: {}", unavailable.getClass().getSimpleName());
                jdbc.update("""
                        UPDATE ai_chat_draft_receipt SET watch_at=TIMESTAMPADD(SECOND,30,CURRENT_TIMESTAMP(6))
                        WHERE draft_id=? AND watch_at<=CURRENT_TIMESTAMP(6)
                        """, draft);
            }
        }
        var due = jdbc.query("""
                SELECT r.draft_id,r.actor_id,r.session_id,d.chat_provider,d.chat_model,d.cancelled_at
                FROM ai_chat_draft_receipt r JOIN ai_chat_business_draft d ON d.draft_id=r.draft_id
                WHERE r.state='PENDING' AND r.next_attempt_at<=CURRENT_TIMESTAMP(6) AND r.run_id IS NULL
                  AND (? IS NULL OR r.session_id=?)
                  AND NOT EXISTS (SELECT 1 FROM ai_chat_draft_receipt earlier
                    WHERE earlier.session_id=r.session_id AND earlier.state='PENDING'
                    AND (earlier.created_at<r.created_at OR (earlier.created_at=r.created_at AND earlier.draft_id<r.draft_id)))
                ORDER BY r.next_attempt_at,r.draft_id LIMIT 16
                """, (rs, n) -> new DraftReceipt(rs.getString(1), rs.getLong(2), rs.getString(3),
                rs.getString(4), rs.getString(5), null, rs.getTimestamp(6) == null ? "ACCEPTED" : "CANCELLED"), session, session);
        // Select before starting acceptance runs so a fast completion cannot overtake its own acknowledgement.
        due.addAll(jdbc.query("""
                SELECT e.draft_id,r.actor_id,r.session_id,d.chat_provider,d.chat_model,e.id,e.kind
                FROM ai_chat_draft_event e JOIN ai_chat_draft_receipt r ON r.draft_id=e.draft_id
                JOIN ai_chat_business_draft d ON d.draft_id=e.draft_id
                JOIN ai_chat_run_snapshot s ON s.session_id=r.session_id AND s.run_id=r.run_id AND s.finished=TRUE
                WHERE e.state='PENDING' AND e.next_attempt_at<=CURRENT_TIMESTAMP(6) AND e.run_id IS NULL
                  AND r.state='ASSOCIATED' AND (? IS NULL OR r.session_id=?)
                  AND NOT EXISTS (SELECT 1 FROM ai_chat_draft_event earlier
                      WHERE earlier.draft_id=e.draft_id AND earlier.id<e.id AND earlier.state='PENDING')
                ORDER BY e.next_attempt_at,e.id LIMIT 16
                """, (rs, n) -> new DraftReceipt(rs.getString(1), rs.getLong(2), rs.getString(3),
                rs.getString(4), rs.getString(5), rs.getLong(6), rs.getString(7)), session, session));
        for (var receipt : due) {
            try {
                if (receipt.provider() == null || receipt.model() == null) throw new DraftReceiptDelivery.Withdrawn();
                chat.startDraftReceipt(receipt);
            } catch (DraftReceiptDelivery.Withdrawn withdrawn) {
                retire(receipt);
            } catch (AiChatContinuationService.WaitConflict | AiChatRuns.ReservationUnavailable transientConflict) {
                defer(receipt);
            } catch (BusinessException refused) {
                if (refused.getCode() >= 400 && refused.getCode() < 500) retire(receipt);
                else defer(receipt);
            } catch (RuntimeException unavailable) {
                log.warn("Draft receipt admission unavailable: {}", unavailable.getClass().getSimpleName());
                defer(receipt);
            }
        }
    }

    private void retire(DraftReceipt receipt) {
        if (receipt.eventId() != null) {
            jdbc.update("UPDATE ai_chat_draft_event SET state='WITHDRAWN' WHERE id=? AND state='PENDING' AND run_id IS NULL",
                    receipt.eventId());
            return;
        }
        watch.withdraw(receipt.draftId());
    }

    private void defer(DraftReceipt receipt) {
        if (receipt.eventId() != null) {
            jdbc.update("""
                    UPDATE ai_chat_draft_event SET next_attempt_at=TIMESTAMPADD(SECOND,5,CURRENT_TIMESTAMP(6))
                    WHERE id=? AND state='PENDING' AND run_id IS NULL
                    """, receipt.eventId());
            return;
        }
        jdbc.update("""
                UPDATE ai_chat_draft_receipt SET next_attempt_at=TIMESTAMPADD(SECOND,5,CURRENT_TIMESTAMP(6))
                WHERE draft_id=? AND state='PENDING' AND run_id IS NULL
                """, receipt.draftId());
    }
}

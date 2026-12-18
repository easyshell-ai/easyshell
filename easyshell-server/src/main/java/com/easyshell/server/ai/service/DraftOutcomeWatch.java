package com.easyshell.server.ai.service;

import com.easyshell.server.ai.action.DraftOutcome;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/** Serialize observation per draft. No domain calls or model requests run under this lock. */
@Component
@RequiredArgsConstructor
class DraftOutcomeWatch {
    private final JdbcTemplate jdbc;

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void withdraw(String draft) {
        if (jdbc.update("""
                UPDATE ai_chat_draft_receipt SET state='WITHDRAWN',watch_at=NULL
                WHERE draft_id=? AND state='PENDING' AND run_id IS NULL
                """, draft) == 1) {
            jdbc.update("""
                    UPDATE ai_chat_draft_event SET state='WITHDRAWN'
                    WHERE draft_id=? AND state='PENDING' AND run_id IS NULL
                    """, draft);
        }
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void reconcile(String draft) {
        if (jdbc.queryForList("""
                SELECT draft_id FROM ai_chat_draft_receipt WHERE draft_id=? AND watch_at<=CURRENT_TIMESTAMP(6)
                  AND state<>'WITHDRAWN' FOR UPDATE
                """, String.class, draft).isEmpty()) return;
        var outcome = DraftOutcome.read(jdbc, draft);
        // Pending waits cannot block a newer decision after the original task has resumed.
        jdbc.update("""
                UPDATE ai_chat_draft_event SET state='WITHDRAWN'
                WHERE draft_id=? AND state='PENDING' AND run_id IS NULL
                  AND kind IN ('WAITING_QUESTION','WAITING_APPROVAL') AND event_key<>?
                """, draft, outcome == null || outcome.key() == null ? "" : outcome.key());
        if (outcome != null && !"WITHDRAWN".equals(outcome.kind())) {
            jdbc.update("""
                    INSERT INTO ai_chat_draft_event(draft_id,event_key,kind) VALUES(?,?,?)
                    ON DUPLICATE KEY UPDATE event_key=event_key
                    """, draft, outcome.key(), outcome.kind());
        }
        if (outcome != null && outcome.terminal()) {
            jdbc.update("UPDATE ai_chat_draft_receipt SET watch_at=NULL WHERE draft_id=?", draft);
        } else {
            jdbc.update("UPDATE ai_chat_draft_receipt SET watch_at=TIMESTAMPADD(SECOND,5,CURRENT_TIMESTAMP(6)) WHERE draft_id=?", draft);
        }
    }
}

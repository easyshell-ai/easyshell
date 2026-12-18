package com.easyshell.server.ai.action;

import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;

import static cn.hutool.crypto.digest.DigestUtil.sha256Hex;

/** A discarded proposal has no business identity. Never expose unsubmitted or revoked selections. */
final class DraftCancellation {
    private DraftCancellation() {}

    private record Decision(String type, String status, long version) {}

    private static String payload(DraftPublication.Row row) {
        return DraftInputs.encode(new Decision(row.type(), "CANCELLED", row.version()));
    }

    private static String digest(long actor, DraftPublication.Row row, String json) {
        String proof = DraftInputs.encode(List.of(actor, row.id(), row.session(), row.turn(), row.run(), json));
        return sha256Hex(proof);
    }

    static void record(JdbcTemplate jdbc, long actor, DraftPublication.Row row) {
        var json = payload(row);
        if (jdbc.update("""
                INSERT INTO ai_chat_draft_receipt(draft_id,actor_id,session_id,turn_id,producer_run_id,
                    assistant_message_id,step_key,draft_version,business_digest,receipt_json)
                SELECT draft_id,actor_id,session_id,turn_id,run_id,assistant_message_id,step_key,version,?,?
                FROM ai_chat_business_draft WHERE draft_id=? AND actor_id=? AND version=?
                  AND cancelled_at IS NOT NULL AND business_id IS NULL AND business_digest IS NULL
                """, digest(actor, row, json), json, row.id(), actor, row.version()) != 1) throw BusinessDrafts.conflict();
    }

    static DraftReceipts.Verified verified(JdbcTemplate jdbc, long actor, DraftPublication.Row row) {
        if (!row.cancelled() || row.version() < 2 || row.businessId() != null || row.digest() != null) return null;
        var json = payload(row);
        var expected = digest(actor, row, json);
        var receipts = jdbc.query("""
                SELECT r.session_id,r.turn_id,r.producer_run_id,r.step_key,r.business_digest,r.receipt_json,r.draft_id,
                       d.chat_provider,d.chat_model,r.state,r.run_id
                FROM ai_chat_draft_receipt r JOIN ai_chat_business_draft d ON d.draft_id=r.draft_id
                WHERE r.draft_id=? AND r.actor_id=? AND r.draft_version=? AND r.business_id IS NULL
                  AND r.watch_at IS NULL AND d.cancelled_at IS NOT NULL AND d.version=r.draft_version
                  AND d.assistant_message_id=r.assistant_message_id AND d.actor_id=r.actor_id
                  AND d.business_id IS NULL AND d.business_digest IS NULL
                  AND NOT EXISTS (SELECT 1 FROM ai_chat_draft_event e WHERE e.draft_id=r.draft_id)
                """, (rs, n) -> row.session().equals(rs.getString(1)) && row.turn().equals(rs.getString(2))
                && row.run().equals(rs.getString(3)) && row.type().equals(rs.getString(4))
                && expected.equals(rs.getString(5)) && json.equals(rs.getString(6)) && row.id().equals(rs.getString(7))
                ? DraftReceipts.Verified.read(rs, "CANCELLED") : null, row.id(), actor, row.version());
        return receipts.size() == 1 ? receipts.get(0) : null;
    }
}

package com.easyshell.server.ai.repository;

import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import java.util.Optional;

/** Short independent commits only; model startup must never execute inside these transactions. */
@Repository
public class AiChatSubmissionRepository {
    // Admission may be slow, but an unbound worker never gets to start after this window.
    // Use the writer's database clock for both the cutoff and the recorded claim time.
    private static final String CUTOFF = "TIMESTAMPADD(SECOND, -120, CURRENT_TIMESTAMP(6))";
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transaction;

    public AiChatSubmissionRepository(JdbcTemplate jdbc, PlatformTransactionManager transactions) {
        this.jdbc = jdbc;
        this.transaction = new TransactionTemplate(transactions);
        this.transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    public record Entry(String requestDigest, String state, String runId, String sessionId, boolean expired) {
        public Entry(String requestDigest, String state, String runId, String sessionId) {
            this(requestDigest, state, runId, sessionId, false);
        }
    }

    public boolean claim(Long userId, String keyDigest, String requestDigest) {
        try {
            transaction.executeWithoutResult(status -> jdbc.update(
                    "INSERT INTO ai_chat_submission(user_id,key_digest,request_digest,state) VALUES(?,?,?,'UNKNOWN')",
                    userId, keyDigest, requestDigest));
            return true;
        } catch (DuplicateKeyException duplicate) {
            return false;
        }
    }

    public Optional<Entry> find(Long userId, String keyDigest) {
        return transaction.execute(status -> jdbc.query(
                "SELECT request_digest,state,run_id,session_id,created_at<=" + CUTOFF
                        + " FROM ai_chat_submission WHERE user_id=? AND key_digest=?",
                (rs, row) -> new Entry(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getBoolean(5)),
                userId, keyDigest).stream().findFirst());
    }

    public void associate(Long userId, String keyDigest, String requestDigest, String runId, String sessionId) {
        associate(userId, keyDigest, requestDigest, runId, sessionId, () -> {});
    }

    /** Only local admission writes belong here. The caller starts execution after this transaction commits. */
    public void associate(Long userId, String keyDigest, String requestDigest, String runId, String sessionId,
                          Runnable onAccepted) {
        transaction.executeWithoutResult(status -> {
            // A blocked writer must check the time after it acquires the row lock.
            lockClaim(userId, keyDigest);
            if (jdbc.update("UPDATE ai_chat_submission SET state='ASSOCIATED',run_id=?,session_id=? "
                            + "WHERE user_id=? AND key_digest=? AND request_digest=? AND state='UNKNOWN' AND created_at>" + CUTOFF,
                    runId, sessionId, userId, keyDigest, requestDigest) != 1) {
                throw new IllegalStateException("Chat submission association failed");
            }
            onAccepted.run();
        });
    }

    /** Release only an unassociated claim for a deterministic pre-dispatch rejection. */
    public boolean release(Long userId, String keyDigest, String requestDigest) {
        return Boolean.TRUE.equals(transaction.execute(status -> {
            lockClaim(userId, keyDigest);
            return jdbc.update("DELETE FROM ai_chat_submission WHERE user_id=? AND key_digest=? AND request_digest=? "
                    + "AND state='UNKNOWN' AND created_at>" + CUTOFF, userId, keyDigest, requestDigest) == 1;
        }));
    }

    /** Replace the digest with a tombstone; the key's unique row is never removed or reissued. */
    public void retire(Long userId, String keyDigest, String requestDigest, String retiredDigest) {
        transaction.executeWithoutResult(status -> jdbc.update(
                "UPDATE ai_chat_submission SET request_digest=? WHERE user_id=? AND key_digest=? AND request_digest=? "
                        + "AND state='UNKNOWN' AND created_at<=" + CUTOFF,
                retiredDigest, userId, keyDigest, requestDigest));
    }

    private void lockClaim(Long userId, String keyDigest) {
        jdbc.queryForList("SELECT key_digest FROM ai_chat_submission WHERE user_id=? AND key_digest=? FOR UPDATE",
                String.class, userId, keyDigest);
    }
}

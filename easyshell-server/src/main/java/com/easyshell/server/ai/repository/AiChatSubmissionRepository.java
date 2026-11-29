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
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transaction;

    public AiChatSubmissionRepository(JdbcTemplate jdbc, PlatformTransactionManager transactions) {
        this.jdbc = jdbc;
        this.transaction = new TransactionTemplate(transactions);
        this.transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    public record Entry(String requestDigest, String state, String runId, String sessionId) {}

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
                "SELECT request_digest,state,run_id,session_id FROM ai_chat_submission WHERE user_id=? AND key_digest=?",
                (rs, row) -> new Entry(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4)),
                userId, keyDigest).stream().findFirst());
    }

    public void associate(Long userId, String keyDigest, String requestDigest, String runId, String sessionId) {
        transaction.executeWithoutResult(status -> {
            if (jdbc.update("UPDATE ai_chat_submission SET state='ASSOCIATED',run_id=?,session_id=? "
                            + "WHERE user_id=? AND key_digest=? AND request_digest=? AND state='UNKNOWN'",
                    runId, sessionId, userId, keyDigest, requestDigest) != 1) {
                throw new IllegalStateException("Chat submission association failed");
            }
        });
    }

    /** Release only an unassociated claim for a deterministic pre-dispatch rejection. */
    public void release(Long userId, String keyDigest, String requestDigest) {
        transaction.executeWithoutResult(status -> jdbc.update(
                "DELETE FROM ai_chat_submission WHERE user_id=? AND key_digest=? AND request_digest=? AND state='UNKNOWN'",
                userId, keyDigest, requestDigest));
    }
}

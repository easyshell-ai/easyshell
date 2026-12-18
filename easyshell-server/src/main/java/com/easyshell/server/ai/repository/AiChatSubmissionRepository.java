package com.easyshell.server.ai.repository;

import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import java.util.Optional;

/** Independent reservation and release; association participates in the caller's admission transaction. */
@Repository
public class AiChatSubmissionRepository {
    // Admission may be slow, but an unbound worker never gets to start after this window.
    // Use the writer's database clock for both the cutoff and the recorded claim time.
    private static final String CUTOFF = "TIMESTAMPADD(SECOND, -120, CURRENT_TIMESTAMP(6))";
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transaction;
    private final TransactionTemplate association;

    public AiChatSubmissionRepository(JdbcTemplate jdbc, PlatformTransactionManager transactions) {
        this.jdbc = jdbc;
        this.transaction = new TransactionTemplate(transactions);
        this.transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        // Join a locked message admission so the receipt, exact cancellation and new turn are atomic.
        // Claims and their recovery remain independent commits.
        this.association = new TransactionTemplate(transactions);
    }

    public record Entry(String requestDigest, String state, String runId, String sessionId, boolean expired,
                        String reviewFromSessionId, String reviewIncidentRef) {
        public Entry(String requestDigest, String state, String runId, String sessionId) {
            this(requestDigest, state, runId, sessionId, false, null, null);
        }
    }

    /** Lock session, then queue, before touching the stable submission slot in each transaction. */
    public record QueueFence(String binding, Runnable lockOwner, Runnable onRelease) {
        public QueueFence(String binding, Runnable lockOwner) {
            this(binding, lockOwner, () -> {});
        }
    }

    public boolean claim(Long userId, String keyDigest, String requestDigest) {
        return claim(userId, keyDigest, requestDigest, null);
    }

    public boolean claim(Long userId, String keyDigest, String requestDigest, QueueFence fence) {
        try {
            transaction.executeWithoutResult(status -> {
                if (fence != null) fence.lockOwner().run();
                jdbc.update("INSERT INTO ai_chat_submission(user_id,key_digest,request_digest,state,queue_binding) "
                                + "VALUES(?,?,?,'UNKNOWN',?)",
                        userId, keyDigest, requestDigest, fence == null ? null : fence.binding());
            });
            return true;
        } catch (DuplicateKeyException duplicate) {
            return false;
        }
    }

    public Optional<Entry> find(Long userId, String keyDigest) {
        return transaction.execute(status -> jdbc.query(
                "SELECT request_digest,state,run_id,session_id,created_at<=" + CUTOFF
                        + ",review_from_session_id,review_incident_ref FROM ai_chat_submission WHERE user_id=? AND key_digest=?",
                (rs, row) -> new Entry(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4),
                        rs.getBoolean(5), rs.getString(6), rs.getString(7)),
                userId, keyDigest).stream().findFirst());
    }

    public void associate(Long userId, String keyDigest, String requestDigest, String runId, String sessionId) {
        associate(userId, keyDigest, requestDigest, runId, sessionId, () -> {});
    }

    /** Only local admission writes belong here. The caller starts execution after this transaction commits. */
    public void associate(Long userId, String keyDigest, String requestDigest, String runId, String sessionId,
                          Runnable onAccepted) {
        associate(userId, keyDigest, requestDigest, runId, sessionId, onAccepted, null);
    }

    public void associate(Long userId, String keyDigest, String requestDigest, String runId, String sessionId,
                          Runnable onAccepted, QueueFence fence) {
        associate(userId, keyDigest, requestDigest, runId, sessionId, onAccepted, fence, null, null);
    }

    public void associateReview(Long userId, String keyDigest, String requestDigest, String runId, String sessionId,
                                String fromSessionId, String incidentRef) {
        if (fromSessionId == null || fromSessionId.isBlank() || fromSessionId.equals(sessionId)
                || incidentRef == null || incidentRef.isBlank()) {
            throw new IllegalArgumentException("Invalid review origin");
        }
        associate(userId, keyDigest, requestDigest, runId, sessionId, () -> {}, null, fromSessionId, incidentRef);
    }

    private void associate(Long userId, String keyDigest, String requestDigest, String runId, String sessionId,
                           Runnable onAccepted, QueueFence fence, String reviewFromSessionId, String reviewIncidentRef) {
        association.executeWithoutResult(status -> {
            if (fence != null) fence.lockOwner().run();
            // A blocked writer must check the time after it acquires the row lock.
            lockClaim(userId, keyDigest);
            if (jdbc.update("UPDATE ai_chat_submission SET state='ASSOCIATED',run_id=?,session_id=?,review_from_session_id=?,review_incident_ref=? "
                            + "WHERE user_id=? AND key_digest=? AND request_digest=? AND state='UNKNOWN' "
                            + "AND COALESCE(queue_binding,'')=? AND created_at>" + CUTOFF,
                    runId, sessionId, reviewFromSessionId, reviewIncidentRef, userId, keyDigest, requestDigest,
                    fence == null ? "" : fence.binding()) != 1) {
                throw new IllegalStateException("Chat submission association failed");
            }
            onAccepted.run();
        });
    }

    /** Release only an unassociated claim for a deterministic pre-dispatch rejection. */
    public boolean release(Long userId, String keyDigest, String requestDigest) {
        return release(userId, keyDigest, requestDigest, null);
    }

    public boolean release(Long userId, String keyDigest, String requestDigest, QueueFence fence) {
        return Boolean.TRUE.equals(transaction.execute(status -> {
            if (fence != null) fence.lockOwner().run();
            lockClaim(userId, keyDigest);
            int deleted = jdbc.update("DELETE FROM ai_chat_submission WHERE user_id=? AND key_digest=? AND request_digest=? "
                            + "AND state='UNKNOWN' AND COALESCE(queue_binding,'')=? AND created_at>" + CUTOFF,
                    userId, keyDigest, requestDigest, fence == null ? "" : fence.binding());
            if (deleted != 1) return false;
            // A lost commit reply must leave either the exact reservation or the deferred inbox item.
            if (fence != null) fence.onRelease().run();
            return true;
        }));
    }

    /** Replace the digest with a tombstone; the key's unique row is never removed or reissued. */
    public void retire(Long userId, String keyDigest, String requestDigest, String retiredDigest) {
        transaction.executeWithoutResult(status -> jdbc.update(
                "UPDATE ai_chat_submission SET request_digest=? WHERE user_id=? AND key_digest=? AND request_digest=? "
                         + "AND state='UNKNOWN' AND queue_binding IS NULL AND created_at<=" + CUTOFF,
                retiredDigest, userId, keyDigest, requestDigest));
    }

    private void lockClaim(Long userId, String keyDigest) {
        jdbc.queryForList("SELECT key_digest FROM ai_chat_submission WHERE user_id=? AND key_digest=? FOR UPDATE",
                String.class, userId, keyDigest);
    }
}

package com.easyshell.server.ai.ops.interaction;

import com.easyshell.server.ai.ops.interaction.InquiryProposals.PendingProposal;
import com.easyshell.server.ai.orchestrator.InquiryExecution;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.common.exception.BusinessException;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;

import static cn.hutool.crypto.digest.DigestUtil.sha256Hex;
import static com.easyshell.server.ai.ops.interaction.InquiryProposals.changed;

/** A private transcript with one claim per operator request and one active writer per wait. */
@Service
public class AiOpsInquiries {
    private final JdbcTemplate db;
    private final InquiryProposals proposals;
    private final InquiryExecution execution;
    private final SensitiveDataFilter filter;
    private final TransactionTemplate tx;

    AiOpsInquiries(JdbcTemplate db, InquiryProposals proposals, InquiryExecution execution,
                   SensitiveDataFilter filter, PlatformTransactionManager transactions) {
        this.db = db;
        this.proposals = proposals;
        this.execution = execution;
        this.filter = filter;
        tx = new TransactionTemplate(transactions);
        tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    }

    public enum State { READY, RUNNING, COMPLETED, FAILED, UNKNOWN }
    public record Reply(long id, String question, String answer, Instant createdAt,
                        String taskId, String proposalId, int proposalVersion) {}
    public record Snapshot(String taskId, String binding, String revision, List<Reply> replies, State state, Long replyId) {}
    private record Claim(PendingProposal proposal, List<Reply> history, String runId) {}
    private record Receipt(String binding, String digest, State state, Long replyId) {}

    public Snapshot read(String session, long actor, String task, String key) {
        var proposal = proposals.current(session, actor, task, false);
        return snapshot(proposal, key == null ? null : keyDigest(key), null);
    }

    @Transactional(propagation = Propagation.NEVER)
    public Snapshot answer(String session, long actor, String task, String key, String revision, String input) {
        if (input == null || input.isBlank() || input.length() > 2000 || revision == null || !revision.matches("[0-9a-f]{64}")) {
            throw BusinessException.coded(400, "OPS_INQUIRY_INVALID");
        }
        String id = keyDigest(key);
        var question = filter.evidence(input.strip());
        if (!question.retained() || question.text().length() > 2000) throw BusinessException.coded(400, "OPS_INQUIRY_INVALID");
        String digest = sha256Hex(revision + '\0' + input);
        Claim claim;
        try {
            claim = tx.execute(status -> reserve(session, actor, task, id, revision, digest));
        } catch (DuplicateKeyException conflict) {
            throw changed();
        }
        var proposal = claim.proposal();
        if (claim.runId() != null) {
            try {
                String answer = execution.answer("inq_" + proposal.binding().substring(0, 48), claim.runId(), actor,
                        proposal.provider(), proposal.model(), proposal.reasoningEffort(), proposal.evidence(),
                        history(claim.history()), question.text(), () -> requireLive(claim));
                var masked = filter.evidence(answer);
                if (!masked.retained() || masked.text().length() > 8000) throw BusinessException.coded(502, "OPS_INQUIRY_INVALID_ANSWER");
                tx.executeWithoutResult(status -> publish(claim, question.text(), masked.text()));
            } catch (RuntimeException failure) {
                State outcome = failure instanceof BusinessException ? State.FAILED : State.UNKNOWN;
                db.update("""
                        UPDATE ai_ops_inquiry_request SET active_binding=NULL,state=?
                        WHERE run_id=? AND state='RUNNING' AND deadline>CURRENT_TIMESTAMP(6)
                        """, outcome.name(), claim.runId());
            }
        }
        return snapshot(proposal, id, digest);
    }

    private Claim reserve(String session, long actor, String task, String id, String revision, String digest) {
        var proposal = proposals.current(session, actor, task, true);
        if (receipt(proposal, id, digest) != null) return new Claim(proposal, List.of(), null);
        var history = replies(proposal, null);
        if (!revision.equals(revision(proposal, history))) throw changed();
        db.update("""
                UPDATE ai_ops_inquiry_request SET state='UNKNOWN',active_binding=NULL
                WHERE active_binding=? AND deadline<=CURRENT_TIMESTAMP(6) AND state='RUNNING'
                """, proposal.binding());
        String run = UUID.randomUUID().toString();
        db.update("""
                INSERT INTO ai_ops_inquiry_request(actor_id,key_digest,binding_digest,request_digest,run_id,active_binding,state,deadline)
                VALUES(?,?,?,?,?,?,'RUNNING',TIMESTAMPADD(SECOND,120,CURRENT_TIMESTAMP(6)))
                """, actor, id, proposal.binding(), digest, run, proposal.binding());
        return new Claim(proposal, history, run);
    }

    private void requireLive(Claim claim) {
        recheck(claim.proposal(), false);
        if (db.queryForList("""
                SELECT run_id FROM ai_ops_inquiry_request WHERE run_id=? AND active_binding=? AND state='RUNNING'
                AND deadline>CURRENT_TIMESTAMP(6)
                """, String.class, claim.runId(), claim.proposal().binding()).size() != 1) throw changed();
    }

    private void publish(Claim claim, String question, String answer) {
        var p = claim.proposal();
        recheck(p, true);
        var key = new GeneratedKeyHolder();
        db.update(connection -> {
            var statement = connection.prepareStatement("""
                    INSERT INTO ai_ops_inquiry(session_id,user_id,question,answer,created_at,task_id,proposal_id,
                        proposal_version,wait_id,wait_version) VALUES(?,?,?,?,?,?,?,?,?,?)
                    """, new String[]{"id"});
            statement.setString(1, p.sessionId());
            statement.setLong(2, p.actor());
            statement.setString(3, question);
            statement.setString(4, answer);
            statement.setObject(5, LocalDateTime.now(ZoneOffset.UTC));
            statement.setString(6, p.taskId());
            statement.setString(7, p.id());
            statement.setInt(8, p.version());
            statement.setString(9, p.waitId());
            statement.setLong(10, p.waitVersion());
            return statement;
        }, key);
        if (key.getKey() == null || db.update("""
                UPDATE ai_ops_inquiry_request SET state='COMPLETED',active_binding=NULL,reply_id=?
                WHERE run_id=? AND active_binding=? AND state='RUNNING' AND deadline>CURRENT_TIMESTAMP(6)
                """, key.getKey().longValue(), claim.runId(), p.binding()) != 1) throw changed();
    }

    private Snapshot snapshot(PendingProposal proposal, String key, String digest) {
        var receipt = key == null ? null : receipt(proposal, key, digest);
        State state;
        if (receipt != null) state = receipt.state();
        else if (key != null) state = State.UNKNOWN;
        else state = db.queryForList("""
                SELECT run_id FROM ai_ops_inquiry_request WHERE active_binding=? AND deadline>CURRENT_TIMESTAMP(6)
                """, String.class, proposal.binding()).isEmpty() ? State.READY : State.RUNNING;
        Long replyId = receipt == null ? null : receipt.replyId();
        var history = replies(proposal, replyId);
        recheck(proposal, false);
        return new Snapshot(proposal.taskId(), proposal.binding(), revision(proposal, history), history, state,
                replyId);
    }

    private Receipt receipt(PendingProposal proposal, String key, String digest) {
        var rows = db.query("""
                SELECT binding_digest,request_digest,reply_id,
                    CASE WHEN state='RUNNING' AND deadline<=CURRENT_TIMESTAMP(6) THEN 'UNKNOWN' ELSE state END AS outcome
                FROM ai_ops_inquiry_request WHERE actor_id=? AND key_digest=?
                """, (rs, n) -> new Receipt(rs.getString(1), rs.getString(2), State.valueOf(rs.getString("outcome")),
                rs.getObject("reply_id", Long.class)), proposal.actor(), key);
        if (rows.isEmpty()) return null;
        var row = rows.get(0);
        if (!proposal.binding().equals(row.binding()) || digest != null && !digest.equals(row.digest())) throw changed();
        return row;
    }

    private List<Reply> replies(PendingProposal p, Long required) {
        var recent = queryReplies(p, null);
        Collections.reverse(recent);
        if (required != null && recent.stream().noneMatch(r -> r.id() == required)) {
            var exact = queryReplies(p, required);
            if (exact.size() != 1) throw changed();
            recent.add(0, exact.get(0));
        }
        return List.copyOf(recent);
    }

    private List<Reply> queryReplies(PendingProposal p, Long required) {
        return db.query("""
                SELECT q.id,q.question,q.answer,q.created_at FROM ai_ops_inquiry q
                JOIN ai_ops_inquiry_request r ON r.reply_id=q.id AND r.actor_id=q.user_id
                WHERE q.session_id=? AND q.user_id=? AND q.task_id=? AND q.proposal_id=? AND q.proposal_version=?
                    AND q.wait_id=? AND q.wait_version=? AND r.binding_digest=? AND r.state='COMPLETED'
                  AND (? IS NULL OR q.id=?) ORDER BY q.id DESC LIMIT 30
                """, (rs, n) -> new Reply(rs.getLong(1), rs.getString(2), rs.getString(3),
                rs.getObject(4, LocalDateTime.class).toInstant(ZoneOffset.UTC), p.taskId(), p.id(), p.version()),
                p.sessionId(), p.actor(), p.taskId(), p.id(), p.version(), p.waitId(), p.waitVersion(), p.binding(), required, required);
    }

    private static List<Message> history(List<Reply> replies) {
        var messages = new ArrayList<Message>();
        int remaining = 24000;
        int start = replies.size();
        while (start > 0) {
            var reply = replies.get(start - 1);
            remaining -= reply.question().length() + reply.answer().length();
            if (remaining < 0) break;
            start--;
        }
        for (var reply : replies.subList(start, replies.size())) {
            messages.add(new UserMessage(reply.question()));
            messages.add(new AssistantMessage(reply.answer()));
        }
        return List.copyOf(messages);
    }

    private void recheck(PendingProposal p, boolean lock) {
        if (!p.equals(proposals.current(p.sessionId(), p.actor(), p.taskId(), lock))) throw changed();
    }

    private static String revision(PendingProposal p, List<Reply> replies) {
        return sha256Hex(p.binding() + ':' + (replies.isEmpty() ? 0 : replies.get(replies.size() - 1).id()));
    }

    private static String keyDigest(String key) {
        if (key == null || !key.matches("[A-Za-z0-9._:-]{16,128}")) throw BusinessException.coded(400, "OPS_INQUIRY_INVALID");
        return sha256Hex(key);
    }
}

package com.easyshell.server.ai.service;

import com.easyshell.server.ai.model.entity.AiChatMessage;
import com.easyshell.server.ai.service.SubagentTerminalNotificationService.Notification;
import org.springframework.jdbc.core.JdbcTemplate;

import java.nio.charset.StandardCharsets;
import java.util.Objects;

/** Append references in the transaction that owns the message or decision. These records grant no authority. */
final class ChatInputs {
    private ChatInputs() {}

    enum Delivery { QUEUE, STEER, HISTORY }
    enum Kind {
        CHAT, REVIEW, DELEGATION, REPORT, FINDING_GENERATION,
        SCAN_MANUAL, SCAN_RETRY, SCAN_TIMER, SCAN_IMMEDIATE,
        OPS_CONFIGURE, OPS_MANUAL, OPS_INCIDENT, OPS_FOLLOW_UP,
        ASK, SKILL_APPROVAL, MCP_APPROVAL, MCP_AUTO, APPROVAL, APPROVAL_AUTO, APPROVAL_EXPIRY, DRAFT_RECEIPT
    }

    record Origin(Kind kind, Long requestedBy, String ref) {}

    static Origin investigation(ChatLaunch.Investigation scan) {
        var schedule = scan.schedule();
        if (schedule != null) {
            return new Origin(schedule.manual() ? Kind.SCAN_IMMEDIATE : Kind.SCAN_TIMER,
                    schedule.requestedBy(), schedule.occurrenceId());
        }
        if (scan.failedRunId() != null) return new Origin(Kind.SCAN_RETRY, scan.actorId(), scan.failedRunId());
        return new Origin(Kind.SCAN_MANUAL, scan.actorId(), Long.toString(scan.scanId()));
    }

    static Origin origin(ChatLaunch launch, long actor, ChatSessionLinks links, String reviewRef) {
        if (launch instanceof ChatLaunch.Generation generation) {
            return new Origin(Kind.FINDING_GENERATION, actor, Long.toString(generation.ref().findingId()));
        }
        if (launch instanceof ChatLaunch.Investigation scan) return investigation(scan);
        if (launch instanceof ChatLaunch.RepairReview review) return new Origin(Kind.OPS_FOLLOW_UP, null, review.ref());
        if (launch == ChatLaunch.Entry.OPERATIONS) {
            var start = links.operations();
            var trigger = start.origin();
            return switch (trigger.kind()) {
                case AUTO_CONFIGURE -> new Origin(Kind.OPS_CONFIGURE, trigger.requestedBy(), Long.toString(start.planId()));
                case MANUAL_RUN -> new Origin(Kind.OPS_MANUAL, trigger.requestedBy(), Long.toString(start.planId()));
                case INCIDENT -> new Origin(Kind.OPS_INCIDENT, null, start.incidentId().toString());
                case UNKNOWN -> throw new IllegalStateException("Unverified operations launch");
            };
        }
        if (launch != ChatLaunch.Entry.ORDINARY && !(launch instanceof ChatLaunch.Queued)) {
            throw new IllegalStateException("Unexpected chat launch");
        }
        return new Origin(reviewRef == null ? Kind.CHAT : Kind.REVIEW, actor, reviewRef);
    }

    static void direct(JdbcTemplate jdbc, String session, long actor, String run, AiChatMessage message, Origin origin) {
        jdbc.update("""
                INSERT INTO ai_chat_input(session_id,run_id,execution_user_id,requested_by,input_kind,source_ref,
                    delivery,message_id) VALUES(?,?,?,?,?,?,'DIRECT',?)
                """, session, run, actor, origin.requestedBy(), origin.kind().name(), origin.ref(),
                messageId(message, session, "user"));
    }

    static void report(JdbcTemplate jdbc, Notification report, String run, AiChatMessage message, Delivery delivery) {
        queued(jdbc, report.parentSessionId(), report.userId(), run, message, report.queueItemId(), delivery,
                new Origin(Kind.REPORT, null, report.notificationId()));
    }

    /** The queue row is locked and still present, even when its acknowledgement is later lost. */
    static void queued(JdbcTemplate jdbc, String session, long actor, String run, AiChatMessage message,
                       long queueId, Delivery delivery, Origin origin) {
        String role = origin.kind() == Kind.REPORT ? AiChatMessage.BACKGROUND : "user";
        String route = delivery == Delivery.STEER ? AiChatQueueRepository.DELIVERY_STEER : AiChatQueueRepository.DELIVERY_QUEUE;
        int inserted = jdbc.update("""
                INSERT INTO ai_chat_input(session_id,run_id,execution_user_id,requested_by,input_kind,source_ref,
                    delivery,message_id,queue_item_id,offered_as,send_now)
                SELECT session_id,?,user_id,?,?,?,?,?,id,offered_as,send_now FROM ai_chat_queued_message
                WHERE id=? AND session_id=? AND user_id=? AND delivery=? AND state='SENDING'
                """, run, origin.requestedBy(), origin.kind().name(), origin.ref(), delivery.name(),
                messageId(message, session, role), queueId, session, actor, route);
        if (inserted != 1) throw new IllegalStateException("Missing chat input claim");
    }

    /** Only the transaction that removed the locked human offer may acknowledge its original message. */
    static void acknowledgeSteer(JdbcTemplate jdbc, AiChatQueueRepository.SteerTarget target,
                                 ChatSteerService.SteerItem item) {
        Long input = jdbc.query("""
                SELECT i.id,i.session_id,i.run_id,i.input_kind,i.delivery,i.offered_as,
                       m.session_id AS message_session,m.role,m.content
                FROM ai_chat_input i JOIN ai_chat_message m ON m.id=i.message_id
                WHERE i.queue_item_id=? AND i.message_id=? AND i.execution_user_id=? AND i.requested_by=?
                  AND i.source_ref IS NULL AND i.send_now=FALSE AND i.delivered_digest IS NULL FOR UPDATE
                """, rs -> {
            // Text and identifiers must match exactly, even with a case-insensitive database collation.
            if (!rs.next() || !target.sessionId().equals(rs.getString("session_id"))
                    || !target.sessionId().equals(rs.getString("message_session"))
                    || !target.runId().equals(rs.getString("run_id"))
                    || !Kind.CHAT.name().equals(rs.getString("input_kind"))
                    || !Delivery.STEER.name().equals(rs.getString("delivery"))
                    || !AiChatQueueRepository.DELIVERY_STEER.equals(rs.getString("offered_as"))
                    || !"user".equals(rs.getString("role")) || !item.text().equals(rs.getString("content"))) return null;
            return rs.getLong("id");
        }, item.rowId(), item.messageId(), target.userId(), target.userId());
        if (input == null) return;
        String digest = AiChatSubmissionService.digest(item.text().getBytes(StandardCharsets.UTF_8));
        if (jdbc.update("UPDATE ai_chat_input SET delivered_digest=? WHERE id=? AND delivered_digest IS NULL",
                digest, input) != 1) throw new IllegalStateException("Steer acknowledgement lost");
    }

    private static long messageId(AiChatMessage message, String session, String role) {
        if (!session.equals(message.getSessionId()) || !role.equals(message.getRole())) {
            throw new IllegalStateException("Unexpected chat input message");
        }
        return Objects.requireNonNull(message.getId(), "Chat input requires a stored message");
    }

    static void decision(JdbcTemplate jdbc, String session, long actor, String run, String continuation,
                         Origin origin, String decision) {
        jdbc.update("""
                INSERT INTO ai_chat_input(session_id,run_id,execution_user_id,requested_by,input_kind,source_ref,
                    delivery,continuation_id,decision) VALUES(?,?,?,?,?,?,'DECISION',?,?)
                """, session, run, actor, origin.requestedBy(), origin.kind().name(), origin.ref(), continuation, decision);
    }

    /** A Task Center decision may win the confirmation lock before the chat publishes its wait. */
    static void earlyApproval(JdbcTemplate jdbc, long actor, Origin origin, String decision) {
        jdbc.update("""
                INSERT INTO ai_chat_input(session_id,run_id,execution_user_id,requested_by,input_kind,source_ref,
                    delivery,decision)
                SELECT session_id,origin_run_id,actor_user_id,?,?,approval_task_id,'DECISION',?
                FROM ai_chat_shell_invocation WHERE approval_task_id=? AND actor_user_id=?
                """, origin.requestedBy(), origin.kind().name(), decision, origin.ref(), actor);
    }
}

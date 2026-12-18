package com.easyshell.server.ai.service;

import com.easyshell.server.ai.orchestrator.ChatResourceSelection;
import com.easyshell.server.ai.orchestrator.ContinuationPayload;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.JdbcTemplate;

import java.nio.charset.StandardCharsets;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/** Draft-only input provenance. Callers establish the original submission and the producing run. */
public final class DraftLineage {
    private DraftLineage() {}

    public record Verified(List<String> inputs, List<Long> steers) {}

    /** The root's resource and workspace cannot change during preparation or after publication. */
    public static final String SAME_SCOPE = """
              AND ((h.resource_agent_id IS NULL AND s.resource_agent_id IS NULL)
                  OR CAST(h.resource_agent_id AS BINARY(512))=CAST(s.resource_agent_id AS BINARY(512)))
              AND ((h.workspace_cluster_id IS NULL AND s.workspace_cluster_id IS NULL)
                  OR h.workspace_cluster_id=s.workspace_cluster_id)
            """;

    private static final ObjectMapper JSON = new ObjectMapper()
            .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    private record Attempt(String run, long order, String successor, String continuation, String question,
                           List<String> answers) {}

    /** Provisional proof is only for assembling a model request, never for executing or publishing a draft. */
    public static Verified verify(JdbcTemplate jdbc, long actor, String session, String turn, String rootRun,
                                  String currentRun, long rootMessage, Long finalAnswer, boolean provisional) {
        if (actor <= 0 || session == null || session.isBlank() || turn == null || turn.isBlank()
                || rootRun == null || rootRun.isBlank() || currentRun == null || currentRun.isBlank()
                || rootMessage <= 0 || finalAnswer != null && finalAnswer <= rootMessage) return null;
        var attempts = attempts(jdbc, actor, session, turn, currentRun);
        String expected = rootRun;
        long order = 0;
        for (var attempt : attempts) {
            if (attempt == null || !attempt.run().equals(expected) || attempt.order() <= order) return null;
            expected = attempt.successor();
            order = attempt.order();
        }
        if (expected != null) return null;

        // Read the transcript independently: a missing, moved or foreign ledger row must not hide a user.
        var messages = jdbc.query("""
                SELECT m.id,m.session_id,m.role,m.content,m.tool_name,m.tool_call_id,m.process_data,
                       m.server_target_refs_json,i.id AS input_id,s.revision,e.source_session_id,
                       EXISTS(SELECT 1 FROM ai_chat_attachment f WHERE f.message_id=m.id) AS attached
                FROM ai_chat_message m LEFT JOIN ai_chat_input i ON i.message_id=m.id
                LEFT JOIN ai_chat_context_state s ON s.session_id=m.session_id
                LEFT JOIN ai_chat_context_entry e ON e.session_id=s.session_id AND e.revision=s.revision
                    AND e.source_session_id=m.session_id AND e.source_message_id=m.id
                WHERE m.session_id=? AND m.id BETWEEN ? AND ? AND m.role IN ('user','background') ORDER BY m.id
                """, (rs, n) -> {
            String text = rs.getString("content");
            if (!session.equals(rs.getString("session_id")) || !"user".equals(rs.getString("role"))
                    || rs.getString("tool_name") != null || rs.getString("tool_call_id") != null
                    || text == null || text.isBlank() || rs.getBoolean("attached")
                    || rs.getObject("revision") != null && !session.equals(rs.getString("source_session_id"))) return null;
            if (n > 0 && (rs.getString("process_data") != null || rs.getString("server_target_refs_json") != null
                    || text.length() > ChatSteerService.MAX_MESSAGE_CHARS || ChatResourceSelection.parse(text).selected())) {
                return null;
            }
            return new Human(rs.getLong("id"), rs.getLong("input_id"), text);
        }, session, rootMessage, finalAnswer == null ? Long.MAX_VALUE : finalAnswer - 1);
        if (messages.isEmpty() || messages.get(0) == null || messages.get(0).id() != rootMessage) return null;
        return jdbc.query("""
                SELECT i.*,q.session_id AS queue_session,q.user_id AS queue_actor,q.delivery AS queue_delivery,
                       q.state AS queue_state,q.offered_as AS queue_offer,q.send_now AS queue_send,q.request_json,
                       EXISTS(SELECT 1 FROM ai_chat_subagent_notification n WHERE n.queue_item_id=i.queue_item_id) AS report
                FROM ai_chat_run_attempt a JOIN ai_chat_input i ON i.run_id=a.run_id
                LEFT JOIN ai_chat_queued_message q ON q.id=i.queue_item_id
                WHERE a.turn_id=? ORDER BY i.id
                """, rs -> {
            return ledger(rs, actor, session, attempts, messages, provisional && finalAnswer == null);
        }, turn);
    }

    private record Human(long id, long input, String text) {}

    // Each decision closes one attempt. Ordering by the append-only input id also rejects a steer
    // moved from before an answer to its successor, even if the message text is identical.
    private static Verified ledger(ResultSet rs, long actor, String session, List<Attempt> attempts,
                                   List<Human> messages, boolean provisional) throws SQLException {
        var inputs = new ArrayList<String>();
        var steers = new ArrayList<Long>();
        int run = 0, message = 0;
        while (rs.next()) {
            var attempt = attempts.get(run);
            if (!attempt.run().equals(rs.getString("run_id")) || !session.equals(rs.getString("session_id"))
                    || actor != rs.getLong("execution_user_id") || actor != rs.getLong("requested_by")
                    || rs.getBoolean("report")) return null;
            if ("DECISION".equals(rs.getString("delivery"))) {
                if (message == 0 || attempt.successor() == null || !"ASK".equals(rs.getString("input_kind"))
                        || !"ANSWERED".equals(rs.getString("decision")) || !plain(rs)
                        || !attempt.question().equals(rs.getString("source_ref"))
                        || !attempt.continuation().equals(rs.getString("continuation_id"))) return null;
                inputs.addAll(attempt.answers());
                run++;
                continue;
            }
            if (message >= messages.size()) return null;
            var human = messages.get(message);
            if (human == null || human.input() != rs.getLong("id") || human.id() != rs.getLong("message_id")
                    || !"CHAT".equals(rs.getString("input_kind")) || rs.getString("source_ref") != null) return null;
            if (message == 0) {
                if (!"DIRECT".equals(rs.getString("delivery")) || !plain(rs)) return null;
            } else {
                if (!steer(rs, actor, session, attempt, human.text(), provisional)) return null;
                steers.add(human.id());
            }
            inputs.add(human.text());
            message++;
        }
        if (message == 0 && attempts.size() == 1 && messages.size() == 1 && messages.get(0).input() == 0) {
            return new Verified(List.of(messages.get(0).text()), List.of());
        }
        if (run != attempts.size() - 1 || message != messages.size()) return null;
        return new Verified(List.copyOf(inputs), List.copyOf(steers));
    }

    private static boolean plain(ResultSet rs) throws SQLException {
        return rs.getObject("queue_item_id") == null && rs.getString("offered_as") == null
                && rs.getObject("send_now") == null && rs.getString("delivered_digest") == null;
    }

    private static boolean steer(ResultSet rs, long actor, String session, Attempt attempt, String text,
                                 boolean provisional) throws SQLException {
        if (!"STEER".equals(rs.getString("delivery")) || rs.getLong("queue_item_id") <= 0
                || !"steer".equals(rs.getString("offered_as"))
                || !Boolean.FALSE.equals(rs.getObject("send_now", Boolean.class))) {
            return false;
        }
        String digest = rs.getString("delivered_digest");
        if (digest != null) {
            return rs.getString("queue_state") == null
                    && digest.equals(AiChatSubmissionService.digest(text.getBytes(StandardCharsets.UTF_8)));
        }
        if (!provisional || attempt.successor() != null || !session.equals(rs.getString("queue_session"))
                || actor != rs.getLong("queue_actor") || !"SENDING".equals(rs.getString("queue_state"))
                || !"steer".equals(rs.getString("queue_delivery")) || !"steer".equals(rs.getString("queue_offer"))
                || !Boolean.FALSE.equals(rs.getObject("queue_send", Boolean.class))) return false;
        return AiChatQueueRepository.matchesHumanSteer(rs.getString("request_json"), session, attempt.run(), text);
    }

    private static List<Attempt> attempts(JdbcTemplate jdbc, long actor, String session, String turn, String current) {
        // Do not filter invalid edges out of the join: duplicate outgoing edges must break contiguity.
        return jdbc.query("""
                SELECT a.*,t.id AS owner_turn,t.session_id AS owner_session,
                       r.run_id AS snapshot_run,r.session_id AS snapshot_session,r.run_order,
                       r.status AS snapshot_status,r.finished,r.assistant_message_id AS snapshot_message,
                       c.id AS continuation,c.session_id AS origin_session,c.user_id,c.suspended_run_id,c.successor_run_id,
                       c.state AS handoff,c.loop_kind,c.wait_kind,c.wait_ref,c.pending_tool_name,c.pending_tool_call_id,
                       c.parent_continuation_id,c.parent_link_required,c.payload_version,c.resolved_at,c.expires_at,
                       c.answer_json AS envelope,q.id AS question,q.session_id AS question_session,q.run_id AS question_run,
                       q.state,q.request_type,q.request_version,q.requested_by,q.resolved_by,q.resolved_at AS answered,
                       q.expires_at AS deadline,q.answer_json
                FROM ai_chat_run_attempt a
                JOIN ai_chat_turn t ON t.id=a.turn_id AND t.user_id=?
                LEFT JOIN ai_chat_run_snapshot r ON r.run_id=a.run_id
                LEFT JOIN ai_chat_continuation c ON c.session_id=a.session_id AND c.suspended_run_id=a.run_id
                LEFT JOIN ai_chat_question q ON q.id=c.wait_ref
                WHERE a.turn_id=?
                  AND NOT EXISTS (SELECT 1 FROM ai_ops_start o WHERE o.run_id=a.run_id)
                  AND NOT EXISTS (SELECT 1 FROM host_security_scan scan WHERE scan.ai_run_id=a.run_id)
                  AND (a.attempt_no=1 OR NOT EXISTS (SELECT 1 FROM ai_chat_submission k WHERE k.run_id=a.run_id))
                  AND (a.attempt_no<>1 OR NOT EXISTS (
                    SELECT 1 FROM ai_chat_continuation incoming WHERE incoming.successor_run_id=a.run_id))
                ORDER BY a.attempt_no
                """, (rs, n) -> {
            String run = rs.getString("run_id");
            if (n + 1 != rs.getInt("attempt_no") || run.isBlank() || !turn.equals(rs.getString("turn_id"))
                    || !turn.equals(rs.getString("owner_turn")) || !session.equals(rs.getString("owner_session"))
                    || !session.equals(rs.getString("session_id")) || !run.equals(rs.getString("snapshot_run"))
                    || !session.equals(rs.getString("snapshot_session"))) return null;
            String continuation = rs.getString("continuation");
            long order = rs.getLong("run_order");
            if (current.equals(run)) {
                return continuation == null ? new Attempt(run, order, null, null, null, List.of()) : null;
            }
            if (continuation == null || continuation.isBlank() || !"SUSPENDED".equals(rs.getString("status"))
                    || !"SUPERSEDED_BY_RESUME".equals(rs.getString("last_error")) || rs.getObject("finished_at") != null
                    || !rs.getBoolean("finished") || !"WAITING_INPUT".equals(rs.getString("snapshot_status"))
                    || !Objects.equals(rs.getObject("assistant_message_id", Long.class), rs.getObject("snapshot_message", Long.class))
                    || !run.equals(rs.getString("suspended_run_id")) || !session.equals(rs.getString("origin_session"))
                    || actor != rs.getLong("user_id") || !"RESUMED".equals(rs.getString("handoff"))
                    || !"MAIN".equals(rs.getString("loop_kind")) || !"QUESTION".equals(rs.getString("wait_kind"))
                    || !"askUser".equals(rs.getString("pending_tool_name")) || rs.getString("pending_tool_call_id").isBlank()
                    || rs.getString("parent_continuation_id") != null || rs.getBoolean("parent_link_required")
                    || rs.getObject("resolved_at") == null || rs.getString("successor_run_id") == null
                    || rs.getInt("payload_version") != 1 && rs.getInt("payload_version") != ContinuationPayload.CURRENT_VERSION) {
                return null;
            }
            var answers = answer(rs, actor, session, run);
            return answers == null ? null : new Attempt(run, order, rs.getString("successor_run_id"), continuation,
                    rs.getString("question"), answers);
        }, actor, turn);
    }

    private static List<String> answer(ResultSet rs, long actor, String session, String run) throws SQLException {
        String question = rs.getString("question");
        String stored = rs.getString("answer_json");
        String envelope = rs.getString("envelope");
        if (question == null || question.isBlank() || !question.equals(rs.getString("wait_ref"))
                || !session.equals(rs.getString("question_session")) || !run.equals(rs.getString("question_run"))
                || !"ASK".equals(rs.getString("request_type")) || rs.getLong("request_version") != 1
                || actor != rs.getLong("requested_by") || actor != rs.getLong("resolved_by")
                || rs.getObject("answered") == null || !rs.getTimestamp("answered").before(rs.getTimestamp("deadline"))
                || !rs.getTimestamp("expires_at").equals(rs.getTimestamp("deadline"))
                || !"ANSWERED".equals(rs.getString("state")) || envelope == null
                || !ChatAskSuspensions.matchesDecision(JSON, question, "ANSWERED", stored, envelope)) return null;
        try {
            var answer = JSON.readTree(stored);
            var inputs = new ArrayList<String>();
            String text = answer.get("text").textValue();
            if (!text.isBlank()) inputs.add(text);
            for (var value : answer.get("values")) inputs.add(value.textValue());
            return inputs;
        } catch (JsonProcessingException malformed) {
            return null;
        }
    }
}

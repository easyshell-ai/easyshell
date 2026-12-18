package com.easyshell.server.ai.orchestrator;

import com.easyshell.server.ai.config.PromptSettings;
import com.easyshell.server.ai.ops.ConfigurationTask;
import com.easyshell.server.ai.ops.OpsStartOrigin;
import com.easyshell.server.ai.orchestrator.RequestEvidence.Kind;
import com.easyshell.server.ai.orchestrator.RequestEvidence.Reference;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.ai.service.ChatSessionLinks;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Resolve captured user messages only within the producing turn, including its earlier attempts. */
@Component
final class RequestInputs {
    record Input(String kind, String status, String text) {}

    private static final int MAX_REFERENCES = 512;
    private static final int MAX_MESSAGES = 32;
    private static final int MAX_CHARS = 32_768;
    private static final Input HIDDEN = withheld("MESSAGE");
    private static final Input MISSING = new Input("MESSAGE", "UNAVAILABLE", null);
    private final NamedParameterJdbcTemplate jdbc;
    private final SensitiveDataFilter filter;

    RequestInputs(JdbcTemplate jdbc, SensitiveDataFilter filter) {
        this.jdbc = new NamedParameterJdbcTemplate(jdbc);
        this.filter = filter;
    }

    List<Input> project(String session, long actor, String turnId, int attemptNo, RequestEvidence.Snapshot snapshot) {
        var refs = snapshot.inputs();
        var audience = snapshot.audience();
        var candidates = new HashMap<Long, Reference>();
        // Keep the recent end of long prompts. Earlier turns cannot crowd out the task.
        for (int n = refs.size() - 1; n >= 0; n--) {
            var ref = refs.get(n);
            if (ref == null || ref.kind() == null || ref.attachments() == null) throw RequestEvidence.invalid();
            if (ref.kind() != Kind.MESSAGE) continue;
            Long id = ref.messageId();
            if (id == null || id <= 0 || ref.textDigest() == null || ref.checkpointId() != null || ref.keepFrom() != null) {
                throw RequestEvidence.invalid();
            }
            if (candidates.containsKey(id)) throw RequestEvidence.invalid();
            if (candidates.size() < MAX_REFERENCES && session.equals(ref.sessionId())) candidates.put(id, ref);
        }
        var verified = new HashMap<Long, Input>();
        // Text attachments have a separate reference; media travels on the message itself.
        for (var ref : refs) {
            if (ref.kind() == Kind.ATTACHMENT || !ref.attachments().isEmpty()) {
                if (candidates.remove(ref.messageId()) != null) verified.put(ref.messageId(), withheld("ATTACHMENT"));
            }
        }
        if (!candidates.isEmpty() && !audience.delegated()
                && (ChatSessionLinks.NONE.equals(audience.links()) || audience.links().configuration())) {
            jdbc.query(SOURCES, Map.of("session", session, "actor", actor, "turn", turnId, "attempt", attemptNo,
                    "ids", candidates.keySet(), "limit", MAX_MESSAGES, "chars", MAX_CHARS), rs -> {
                long id = rs.getLong("message_id");
                verified.put(id, resolve(rs, session, actor, turnId, audience.links(), candidates.get(id)));
            });
        }
        var result = new ArrayList<Input>();
        var hidden = new HashMap<String, Integer>();
        int remaining = MAX_CHARS;
        for (var ref : refs) {
            Input input = switch (ref.kind()) {
                case MESSAGE -> session.equals(ref.sessionId()) ? verified.getOrDefault(ref.messageId(), HIDDEN) : HIDDEN;
                case UNAVAILABLE -> new Input("UNAVAILABLE", "UNAVAILABLE", null);
                default -> withheld(ref.kind().name());
            };
            if (input.text() != null && input.text().length() > remaining) input = withheld(input.kind());
            if (input.text() != null) remaining -= input.text().length();
            else {
                Integer previous = hidden.putIfAbsent(input.kind(), result.size());
                if (previous != null) {
                    if ("UNAVAILABLE".equals(input.status())) result.set(previous, input);
                    continue;
                }
            }
            result.add(input);
        }
        return List.copyOf(result);
    }

    private static final String SOURCES = """
            SELECT i.message_id,i.session_id,i.run_id,i.input_kind,i.delivery,i.source_ref,i.delivered_digest,
                   i.offered_as,i.send_now,i.queue_item_id,
                   a.session_id AS attempt_session,a.turn_id,a.run_id AS attempt_run,a.attempt_no,
                   t.session_id AS turn_session,t.id AS owner_turn,m.session_id AS message_session,m.role,
                   c.session_id AS managed,e.session_id AS active_session,e.source_session_id,
                   EXISTS(SELECT 1 FROM ai_chat_attachment f WHERE f.message_id=i.message_id) AS attached,
                   CASE WHEN CHAR_LENGTH(m.content)<=:chars THEN m.content END AS content
            FROM ai_chat_turn t JOIN ai_chat_run_attempt a ON a.turn_id=t.id AND a.session_id=t.session_id
            JOIN ai_chat_input i ON i.run_id=a.run_id AND i.session_id=t.session_id
            LEFT JOIN ai_chat_message m ON m.id=i.message_id AND m.session_id=t.session_id
                AND m.tool_call_id IS NULL AND m.tool_name IS NULL
            LEFT JOIN ai_chat_context_state c ON c.session_id=t.session_id
            LEFT JOIN ai_chat_context_entry e ON e.session_id=c.session_id AND e.revision=c.revision
                AND e.source_message_id=i.message_id
            WHERE t.id=:turn AND t.session_id=:session AND t.user_id=:actor AND a.attempt_no BETWEEN 1 AND :attempt
              AND i.message_id IN (:ids) AND i.execution_user_id=:actor AND i.requested_by=:actor
              AND i.input_kind IN ('CHAT','OPS_CONFIGURE','OPS_MANUAL')
              AND NOT EXISTS (SELECT 1 FROM ai_chat_subagent_notification n WHERE n.queue_item_id=i.queue_item_id)
            ORDER BY a.attempt_no,i.id LIMIT :limit
            """;

    private Input resolve(ResultSet rs, String session, long actor, String turn, ChatSessionLinks links,
                          Reference ref) throws SQLException {
        String run = rs.getString("run_id");
        if (!session.equals(rs.getString("session_id")) || !session.equals(rs.getString("attempt_session"))
                || !session.equals(rs.getString("turn_session")) || !session.equals(rs.getString("message_session"))
                || !turn.equals(rs.getString("turn_id")) || !turn.equals(rs.getString("owner_turn"))
                || run.isBlank() || !run.equals(rs.getString("attempt_run")) || !"user".equals(rs.getString("role"))
                || rs.getString("managed") != null && (!session.equals(rs.getString("managed"))
                || !session.equals(rs.getString("active_session")) || !session.equals(rs.getString("source_session_id")))) {
            return MISSING;
        }
        if (rs.getBoolean("attached")) return withheld("ATTACHMENT");
        String stored = rs.getString("content");
        if (stored == null) return MISSING;
        String kind = rs.getString("input_kind");
        String delivery = rs.getString("delivery");
        String source = rs.getString("source_ref");
        if (!verifiedDelivery(rs, delivery, stored)) return MISSING;
        if ("CHAT".equals(kind)) {
            if (!ChatSessionLinks.NONE.equals(links) || source != null) return HIDDEN;
            boolean steer = "STEER".equals(delivery);
            var selection = ChatResourceSelection.parse(filter.filter(stored));
            if (selection.invalidReference() || selection.referenceSelected() || steer && selection.selected()) return HIDDEN;
            String prompt = selection.query();
            if (!RequestEvidence.digest(prompt).equals(ref.textDigest())) return MISSING;
            return safe("MESSAGE", ChatResourceSelection.parse(stored).query(), prompt);
        }
        var start = links.operations();
        if (start == null || !links.configuration() || !"DIRECT".equals(delivery)
                || start.actorId() != actor || !run.equals(start.firstRunId()) || start.planVersion() == null
                || !Long.toString(start.planId()).equals(source) || start.origin() == null
                || !start.origin().validFor(actor, null)) return MISSING;
        var origin = start.origin();
        if (!("OPS_MANUAL".equals(kind) && origin.kind() == OpsStartOrigin.Kind.MANUAL_RUN
                || "OPS_CONFIGURE".equals(kind) && origin.kind() == OpsStartOrigin.Kind.AUTO_CONFIGURE)) return MISSING;
        String prompt = filter.filter(stored);
        if (!RequestEvidence.digest(prompt).equals(ref.textDigest())) return MISSING;
        return safe("CONFIGURATION_OBJECTIVE",
                ConfigurationTask.displayObjective(stored, start.planId(), start.planVersion(), origin),
                ConfigurationTask.displayObjective(prompt, start.planId(), start.planVersion(), origin));
    }

    private static boolean verifiedDelivery(ResultSet rs, String delivery, String stored) throws SQLException {
        String offer = rs.getString("offered_as");
        Boolean sendNow = rs.getObject("send_now", Boolean.class);
        String receipt = rs.getString("delivered_digest");
        boolean first = rs.getInt("attempt_no") == 1;
        return switch (delivery) {
            case "DIRECT" -> first && offer == null && sendNow == null && receipt == null;
            case "QUEUE" -> first && rs.getLong("queue_item_id") > 0 && sendNow != null && receipt == null
                    && ("queue".equals(offer) || "steer".equals(offer));
            case "STEER" -> rs.getLong("queue_item_id") > 0 && "steer".equals(offer) && Boolean.FALSE.equals(sendNow)
                    && RequestEvidence.digest(stored).equals(receipt);
            default -> false;
        };
    }

    private static Input safe(String kind, String original, String prompt) {
        if (prompt.isBlank()) return MISSING;
        String safe = PromptSettings.safeText(original);
        if ("***".equals(safe) || !prompt.equals(safe) || !prompt.equals(PromptSettings.safeText(prompt))) {
            return withheld(kind);
        }
        return new Input(kind, "INCLUDED", prompt);
    }

    private static Input withheld(String kind) { return new Input(kind, "WITHHELD", null); }
}

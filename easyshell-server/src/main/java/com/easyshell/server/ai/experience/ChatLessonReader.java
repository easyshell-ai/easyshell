package com.easyshell.server.ai.experience;

import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.common.time.StorageTime;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.*;
import java.util.function.Consumer;

/**
 * A site lesson is reconstructed from the investigation's public facts, not from private
 * summary prose. Even a readable chat is not permission to index the transcript.
 */
@Component
@RequiredArgsConstructor
class ChatLessonReader {
    private final JdbcTemplate jdbc;
    private final SensitiveDataFilter filter;
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String ELIGIBLE = """
              LEFT JOIN ai_chat_context_state c ON c.session_id=h.id
              LEFT JOIN ai_session_summary u ON u.session_id=h.id AND u.user_id=h.user_id
             WHERE h.archived_at IS NULL AND h.parent_session_id IS NULL AND h.resource_agent_id IS NULL
               AND h.workspace_cluster_id IS NULL AND c.branch_source_session_id IS NULL
               AND (h.summary_generated IS NULL OR h.summary_generated=FALSE OR u.id IS NOT NULL)
               AND u.pinned_at IS NULL AND u.origin_session_id IS NULL
               AND NOT EXISTS (SELECT 1 FROM ai_chat_attachment f WHERE f.session_id=h.id AND f.message_id IS NOT NULL)
               AND (c.session_id IS NULL OR EXISTS (
                   SELECT 1 FROM ai_chat_context_entry x WHERE x.session_id=h.id AND x.revision=c.revision
                     AND x.source_session_id=h.id AND x.source_message_id=m.id))
            """;
    private static final String INVESTIGATIONS = """
            SELECT i.id,c.revision,MAX(m.id) AS last_message,MAX(m.updated_at) AS edited,
                   (SELECT MAX(k.id) FROM ai_chat_compaction k
                     WHERE k.session_id=h.id AND k.status='COMPLETED') AS checkpoint_id
              FROM ai_ops_incident i
              JOIN ai_ops_start s ON s.incident_id=i.id AND s.session_id=i.session_id AND s.actor_id=i.actor_id
                   AND s.plan_id=i.plan_id AND s.run_id IS NOT NULL
              JOIN ai_chat_session h ON h.id=s.session_id AND h.user_id=s.actor_id
              JOIN ai_chat_message m ON m.session_id=h.id AND m.role IN ('assistant','user')
            """ + ELIGIBLE + " AND s.status IN ('COMPLETED','INTERRUPTED','FAILED','CANCELLED') ";
    private static final String REVIEWS = """
            SELECT e.id,e.card_json,c.revision,m.id AS message_id,
                   (SELECT MAX(k.id) FROM ai_chat_compaction k
                     WHERE k.session_id=h.id AND k.status='COMPLETED') AS checkpoint_id
              FROM ai_chat_evidence_ref e
              JOIN ai_chat_session h ON h.id=e.session_id
              JOIN ai_chat_message m ON m.session_id=h.id AND m.id=e.message_id AND m.role='assistant'
            """ + ELIGIBLE + " AND e.kind='DETAIL' AND e.answer_final=TRUE AND CHAR_LENGTH(e.card_json)<=4096";
    private static final String FACTS = """
            SELECT i.id,i.status,i.agent_id,i.generation,i.started_at,i.recovered_at,i.probe_id,
                   CASE WHEN CHAR_LENGTH(i.trigger_json)<=65536 THEN i.trigger_json END AS trigger_json,
                   i.updated_at,p.name,s.status AS investigation,a.id AS attempt,a.state AS repair
              FROM ai_ops_incident i
              LEFT JOIN ai_ops_start s ON s.incident_id=i.id AND s.session_id=i.session_id AND s.actor_id=i.actor_id
                   AND s.plan_id=i.plan_id
              LEFT JOIN ai_ops_plan p ON p.id=i.plan_id AND p.actor_id=i.actor_id
              LEFT JOIN ai_ops_repair_attempt a ON a.id=(
                   SELECT MAX(r.id) FROM ai_ops_repair_attempt r
                    WHERE r.incident_id=i.id AND r.plan_id=i.plan_id AND r.actor_id=i.actor_id
                      AND r.session_id=i.session_id AND r.agent_id=i.agent_id AND r.generation=i.generation)
             WHERE i.id IN (:ids)
            """;

    void visit(Long incident, Consumer<ExperienceBlock> consumer) {
        var anchors = new LinkedHashMap<Long, String>();
        ExperienceScan.rows(jdbc, INVESTIGATIONS + (incident == null ? "" : " AND i.id=?")
                + " GROUP BY i.id,h.id,c.revision", incident, rs -> {
            anchors.put(rs.getLong("id"), rs.getString("revision") + ":" + rs.getString("checkpoint_id")
                    + ":" + rs.getLong("last_message") + ":" + rs.getString("edited"));
        });
        // A completed review may be the only answer for a short incident. Use only its business
        // reference; everything displayed comes from the live operational record.
        if (incident == null || !anchors.containsKey(incident)) {
            ExperienceScan.rows(jdbc, REVIEWS + (incident == null ? "" : " AND e.card_json LIKE ?") + " ORDER BY e.id",
                    incident == null ? null : "%\"ops:" + incident + "\"%", rs -> {
                Long id = detailRef(rs.getString("card_json"));
                if (id == null || incident != null && !incident.equals(id)) return;
                String review = rs.getLong("id") + ":" + rs.getLong("message_id") + ":"
                        + rs.getString("revision") + ":" + rs.getString("checkpoint_id");
                anchors.putIfAbsent(id, review);
            });
        }
        var ids = List.copyOf(anchors.keySet());
        var sql = new NamedParameterJdbcTemplate(jdbc);
        for (int index = 0; index < ids.size(); index += 256) {
            sql.query(FACTS, Map.of("ids", ids.subList(index, Math.min(index + 256, ids.size()))),
                    (RowCallbackHandler) rs -> consumer.accept(block(rs, anchors.get(rs.getLong("id")))));
        }
    }

    private Long detailRef(String card) {
        if (card == null || card.length() > 4096) return null;
        try {
            String ref = JSON.readTree(card).path("ref").asText("");
            return ref.matches("ops:[1-9][0-9]{0,18}") ? Long.valueOf(ref.substring(4)) : null;
        } catch (JsonProcessingException | NumberFormatException invalid) {
            return null;
        }
    }

    private ExperienceBlock block(ResultSet rs, String anchor) throws SQLException {
        long id = rs.getLong("id");
        var event = "ops:" + id;
        var started = StorageTime.iso(rs.getObject("started_at", LocalDateTime.class));
        var recovered = StorageTime.iso(rs.getObject("recovered_at", LocalDateTime.class));
        var investigation = Objects.requireNonNullElse(ExperienceBlock.key(rs.getString("investigation"), filter),
                "NOT_RECORDED");
        var repair = ExperienceBlock.key(rs.getString("repair"), filter);
        var host = ExperienceBlock.key(rs.getString("agent_id"), filter);
        var generation = rs.getObject("generation", Long.class);
        var name = ExperienceBlock.label(rs.getString("name"), filter);
        var facts = new LinkedHashMap<String, Object>();
        facts.put("eventRef", event);
        facts.put("verification", "UNVERIFIED");
        facts.put("investigationStatus", investigation);
        facts.put("incidentStatus", rs.getString("status"));
        facts.put("startedAt", started);
        if (host != null) facts.put("hostId", host);
        if (generation != null) facts.put("generation", generation);
        if (repair != null) facts.put("repairStatus", repair);
        if (recovered != null) facts.put("recoveredAt", recovered);
        String subject = host == null ? "Probe " + rs.getLong("probe_id") : host;
        var lesson = new ExperienceLesson("Session summary — " + (name == null ? subject : name),
                subject + (generation == null ? "" : " generation " + generation),
                trigger(rs.getString("trigger_json")), "Incident " + rs.getString("status"),
                "Started " + started + (recovered == null ? "" : "; recovered " + recovered),
                "Investigation " + investigation,
                repair == null ? "No recorded repair" : "Latest repair attempt " + rs.getLong("attempt") + ": " + repair,
                "Session review only. Recovery does not prove a repair. Check the original retest evidence.",
                List.of("investigation", investigation));
        String version = anchor + ":" + rs.getString("updated_at");
        return ExperienceBlock.of("chat", id, lesson, event, version, facts);
    }

    private String trigger(String value) {
        if (value == null) return "Monitor alert";
        try {
            var node = JSON.readTree(value);
            var metric = ExperienceBlock.key(node.path("metric").asText(""), filter);
            if (metric != null && node.path("value").isNumber() && Double.isFinite(node.path("value").doubleValue())) {
                return metric + " " + node.path("value").asText();
            }
        } catch (JsonProcessingException ignored) {
            // Never fall back to raw monitor evidence.
        }
        return "Monitor alert";
    }
}

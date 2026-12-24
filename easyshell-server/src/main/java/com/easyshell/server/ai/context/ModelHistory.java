package com.easyshell.server.ai.context;

import com.easyshell.server.ai.extension.skill.SkillScriptTools;
import com.easyshell.server.ai.model.entity.AiChatMessage;
import com.easyshell.server.ai.orchestrator.ChatResourceSelection;
import com.easyshell.server.ai.service.ChatMessageServerSegments;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.HashSet;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Model-only exclusions. Display history and evidence navigation retain the original messages. */
@Component
public class ModelHistory {
    private final NamedParameterJdbcTemplate jdbc;
    private final AiMessageContextRepository revisions;

    public ModelHistory(JdbcTemplate jdbc, AiMessageContextRepository revisions) {
        this.jdbc = new NamedParameterJdbcTemplate(jdbc);
        this.revisions = revisions;
    }

    public record Projection(List<AiChatMessage> messages, boolean restricted) { }

    public static Projection select(ModelHistory sources, List<AiChatMessage> active) {
        var excluded = sources.excluded(active);
        if (excluded.isEmpty()) return new Projection(active, false);
        return new Projection(active.stream().filter(message -> !excluded.contains(message.getId())).toList(), true);
    }

    // The evidence FK survives connector revocation, cache expiry and run-event eviction. A steer can
    // bind the reads to an early segment; later segments may have only a trace or an attempt binding.
    private static final String MATERIAL_ANSWERS = """
            SELECT e.message_id
              FROM ai_chat_message m JOIN ai_chat_evidence_ref e ON e.message_id=m.id
             WHERE m.session_id IN (:sources)
               AND (e.kind NOT IN ('TRACE','ACTION') OR EXISTS (
                   SELECT 1 FROM ai_chat_evidence_ref r
                    WHERE r.run_id=e.run_id AND r.session_id=e.session_id AND r.kind NOT IN ('TRACE','ACTION')))
            UNION
            SELECT a.assistant_message_id
              FROM ai_chat_run_attempt a
              JOIN ai_chat_run_attempt sibling ON sibling.turn_id=a.turn_id AND sibling.session_id=a.session_id
              JOIN ai_chat_evidence_ref r ON r.run_id=sibling.run_id AND r.session_id=sibling.session_id
             WHERE a.session_id IN (:sources) AND a.assistant_message_id IS NOT NULL
               AND r.kind NOT IN ('TRACE','ACTION')
            """;

    /** Use original source identities even for inherited answers. Never consult a visible-card projection. */
    public Set<Long> excluded(List<AiChatMessage> active) {
        var sources = new HashSet<String>();
        for (var message : active) {
            if (!"user".equals(message.getRole()) && message.getSessionId() != null) sources.add(message.getSessionId());
        }
        var bound = new HashSet<Long>();
        if (!sources.isEmpty()) {
            bound.addAll(jdbc.queryForList(MATERIAL_ANSWERS, Map.of("sources", sources), Long.class));
        }
        // A fork can inherit just a prefix. Changes beyond it are not part of this projection.
        var selections = materialSelections(active);
        var excluded = new HashSet<Long>();
        boolean material = false;
        for (var message : active) {
            if ("user".equals(message.getRole())) {
                material = selections.contains(message);
                continue;
            }
            // A child outcome is an independent reference, not part of a prior material answer.
            if (AiChatMessage.BACKGROUND.equals(message.getRole())) continue;
            // A legacy tool result may precede its assistant reply in a separate row.
            material = material || message.getSessionId() == null || message.getId() == null
                    || bound.contains(message.getId()) || materialTool(message.getToolName())
                    || materialTrace(message.getProcessData());
            if (material) excluded.add(message.getId());
        }
        return excluded;
    }

    /** Legacy scheduled objectives could begin with a resource marker. Only the input ledger identifies launches. */
    private Set<AiChatMessage> materialSelections(List<AiChatMessage> active) {
        var selected = new HashSet<AiChatMessage>();
        var candidates = new ArrayList<AiMessageContextRepository.Entry>();
        for (var message : active) {
            if (!"user".equals(message.getRole())) continue;
            var selection = ChatResourceSelection.parse(message.getContent());
            if (!selection.referenceSelected() && selection.knowledgeId() == null && selection.skillId() == null) continue;
            selected.add(message);
            if (message.getSessionId() != null && message.getId() != null) {
                candidates.add(new AiMessageContextRepository.Entry(message.getSessionId(), message.getId()));
            }
        }
        if (!candidates.isEmpty()) {
            var launches = revisions.launches(candidates);
            selected.removeIf(message -> {
                if (message.getId() == null) return false;
                var launch = launches.get(new AiMessageContextRepository.Entry(message.getSessionId(), message.getId()));
                return launch != null && switch (launch.origin()) {
                    case SCAN_MANUAL, SCAN_TIMER, SCAN_IMMEDIATE, SCAN_RETRY -> true;
                    default -> false;
                };
            });
        }
        return selected;
    }

    private static boolean materialTrace(String data) {
        return ChatMessageServerSegments.displayOnly(data)
                || ChatMessageServerSegments.readServerSegments(data).stream()
                .anyMatch(segment -> materialTool(segment.getToolName()));
    }

    private static boolean materialTool(String name) {
        return ChatMessageServerSegments.evidenceTool(name)
                || "listProjectKnowledge".equals(name) || "loadDocumentSkill".equals(name)
                || SkillScriptTools.NAME.equals(name);
    }

    /** A legacy checkpoint has only range endpoints, so it cannot prove which branch it summarized. */
    boolean changedBranch(String sessionId) {
        return revisions.hasChangedHistory(sessionId);
    }
}

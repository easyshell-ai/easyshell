package com.easyshell.server.ai.service;

import com.easyshell.server.ai.model.vo.AiChatSessionVO;
import com.easyshell.server.ai.model.vo.AiChatSessionVO.OpsSession;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Display facts for already readable transcripts. Neither a grant nor a substitute for admission checks. */
@Component
@RequiredArgsConstructor
class ChatBusinessProjection {
    private static final int BATCH = 500;
    private static final String READ = """
            SELECT s.id, o.session_id AS started,
                   EXISTS (SELECT 1 FROM host_security_script_generation g WHERE g.session_id=s.id) AS generation,
                   (o.incident_id IS NOT NULL OR EXISTS (
                       SELECT 1 FROM ai_ops_follow_up f JOIN ai_ops_incident i ON i.id=f.incident_id
                       WHERE f.session_id=s.id AND f.state='ADMITTED' AND i.actor_id=s.user_id
                         AND s.review_incident_ref=CONCAT('ops:',i.id)) OR EXISTS (
                       SELECT 1 FROM ai_ops_incident i WHERE i.session_id=s.id)) AS incident,
                   (EXISTS (SELECT 1 FROM host_security_scan h WHERE h.ai_session_id=s.id)
                    OR EXISTS (SELECT 1 FROM host_security_scan h WHERE h.active_session_id=s.id)
                    OR EXISTS (SELECT 1 FROM ai_chat_scan_action d WHERE d.investigation_session_id=s.id)) AS investigation
            FROM ai_chat_session s LEFT JOIN ai_ops_start o ON o.session_id=s.id
            WHERE s.id IN (%s)
            """;
    private final JdbcTemplate jdbc;

    record View(OpsSession opsSession, boolean securityInvestigation, boolean findingGeneration) {
        View(OpsSession opsSession, boolean securityInvestigation) {
            this(opsSession, securityInvestigation, false);
        }
        static final View NONE = new View(null, false);

        AiChatSessionVO apply(AiChatSessionVO session) {
            session.setOpsSession(opsSession);
            session.setSecurityInvestigation(securityInvestigation);
            session.setFindingGeneration(findingGeneration);
            return session;
        }
    }

    View read(String sessionId) {
        return readAll(List.of(sessionId)).getOrDefault(sessionId, View.NONE);
    }

    Map<String, View> readAll(List<String> ids) {
        var result = new HashMap<String, View>();
        for (int offset = 0; offset < ids.size(); offset += BATCH) {
            var batch = ids.subList(offset, Math.min(ids.size(), offset + BATCH));
            var sql = READ.formatted(String.join(",", Collections.nCopies(batch.size(), "?")));
            jdbc.query(sql, rs -> {
                var ops = rs.getBoolean("incident") ? OpsSession.INCIDENT
                        : rs.getString("started") != null ? OpsSession.CONFIGURATION : null;
                result.put(rs.getString("id"), new View(ops, rs.getBoolean("investigation"), rs.getBoolean("generation")));
            }, batch.toArray());
        }
        return result;
    }
}

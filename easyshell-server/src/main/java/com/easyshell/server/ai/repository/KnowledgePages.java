package com.easyshell.server.ai.repository;

import com.easyshell.server.ai.model.entity.AiSessionSummary;
import com.easyshell.server.ai.model.entity.AiSopTemplate;
import com.easyshell.server.common.query.EntityPage;
import com.easyshell.server.common.query.ListQuery;
import jakarta.persistence.EntityManager;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.util.Map;
import java.util.Set;

@Repository
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class KnowledgePages {
    private final EntityManager em;

    public Page<AiSessionSummary> memories(long actor, Pageable page, Map<String, String> params) {
        var grid = ListQuery.of(params, Map.of("summary", "r.summary", "outcome", "r.outcome", "hostsInvolved", "r.hosts_involved"),
                Map.of("createdAt", "r.created_at"), Set.of("outcome"));
        return new EntityPage<>(AiSessionSummary.class, "ai_session_summary r")
                .filter("r.user_id=:actor", "actor", actor).read(em, page, grid, "r.created_at DESC,");
    }

    public Page<AiSopTemplate> procedures(long actor, String category, boolean recent, Pageable page, Map<String, String> params) {
        var grid = ListQuery.of(params, Map.of("id", "r.id", "title", "r.title", "category", "r.category",
                "confidence", "ROUND(r.confidence * 100)", "enabled", "CASE WHEN r.enabled THEN 1 ELSE 0 END",
                "totalCount", "r.total_count"), Map.of("createdAt", "r.created_at"), Set.of("id", "enabled", "totalCount", "confidence"));
        return new EntityPage<>(AiSopTemplate.class, "ai_sop_template r")
                .filter("r.user_id IS NULL OR r.user_id=:actor", "actor", actor)
                .filter("r.category=:category", "category", category)
                .read(em, page, grid, recent ? "r.created_at DESC," : "r.confidence DESC,");
    }
}

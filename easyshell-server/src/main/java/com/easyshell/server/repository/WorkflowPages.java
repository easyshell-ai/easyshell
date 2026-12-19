package com.easyshell.server.repository;

import com.easyshell.server.common.query.EntityPage;
import com.easyshell.server.common.query.ListQuery;
import com.easyshell.server.model.entity.Workflow;
import com.easyshell.server.model.entity.WorkflowRun;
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
public class WorkflowPages {
    private final EntityManager em;

    public Page<Workflow> definitions(String status, String keyword, String category, Pageable page, Map<String, String> params) {
        var grid = ListQuery.of(params, Map.of("name", "r.name", "status", "r.status", "category", "r.category",
                "currentVersion", "v.version", "runs", "r.run_count"),
                Map.of("createdAt", "r.created_at", "lastRunAt", "r.last_run_at"), Set.of("status", "currentVersion", "runs"));
        return new EntityPage<>(Workflow.class, "workflow r LEFT JOIN workflow_version v ON v.id=r.current_version_id")
                .filter("(:status='active' AND r.status<>'archived') OR r.status=:status", "status", status)
                .filter("LOCATE(LOWER(:keyword),LOWER(r.name))>0", "keyword", keyword)
                .filter("r.category=:category", "category", category)
                .read(em, page, grid, "r.created_at DESC,");
    }

    public Page<WorkflowRun> runs(String status, Long workflowId, Pageable page, Map<String, String> params) {
        var grid = ListQuery.of(params, Map.of("id", "r.id", "workflowId", "r.workflow_id", "versionNo", "r.version_no",
                "status", "r.status", "triggerType", "r.trigger_type"), Map.of("createdAt", "r.created_at"),
                Set.of("status", "workflowId", "versionNo"));
        return new EntityPage<>(WorkflowRun.class, "workflow_run r")
                .filter("r.status=:status", "status", status).filter("r.workflow_id=:workflowId", "workflowId", workflowId)
                .read(em, page, grid, "r.created_at DESC,");
    }
}

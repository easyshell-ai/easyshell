package com.easyshell.server.repository;

import com.easyshell.server.common.query.EntityPage;
import com.easyshell.server.common.query.ListQuery;
import com.easyshell.server.model.entity.AuditLog;
import com.easyshell.server.model.entity.AuditResult;
import jakarta.persistence.EntityManager;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.Map;
import java.util.Set;

@Repository
@RequiredArgsConstructor
public class AuditPages {
    private final EntityManager em;

    @Transactional(readOnly = true)
    public Page<AuditLog> search(Long userId, String resource, String action, String result, String keyword,
                                 LocalDateTime from, LocalDateTime to, Pageable page, Map<String, String> params) {
        var filters = new java.util.HashMap<>(params);
        filters.computeIfPresent("grid.result", (key, value) -> AuditResult.canonical(value.strip()));
        var grid = ListQuery.of(filters, Map.of("username", "r.username", "action", "r.action", "detail", "r.detail",
                "resource", "CONCAT(COALESCE(r.resource_type,''),' ',COALESCE(r.resource_id,''))", "ip", "r.ip", "result", AuditResult.SQL),
                Map.of("createdAt", "r.created_at"), Set.of("result"));
        return new EntityPage<>(AuditLog.class, "audit_log r")
                .filter("r.user_id=:userId", "userId", userId).filter("r.resource_type=:resource", "resource", resource)
                .filter("r.action=:action", "action", action)
                .filter(AuditResult.SQL + "=LOWER(:result)", "result", result == null ? null : AuditResult.canonical(result.strip()))
                .filter("LOCATE(LOWER(:q),LOWER(r.username))>0 OR LOCATE(LOWER(:q),LOWER(r.resource_id))>0 OR LOCATE(:q,r.detail)>0", "q", keyword)
                .filter("r.created_at>=:fromTime", "fromTime", from).filter("r.created_at<:toTime", "toTime", to)
                .read(em, page, grid, "r.created_at DESC,");
    }
}

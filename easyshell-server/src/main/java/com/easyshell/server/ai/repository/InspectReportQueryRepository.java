package com.easyshell.server.ai.repository;

import com.easyshell.server.ai.model.entity.AiInspectReport;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.common.query.ListQuery;
import jakarta.persistence.EntityManager;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

/** Reading stored history does not confer permission to execute or update host assets. */
@Repository
@RequiredArgsConstructor
public class InspectReportQueryRepository {
    private final EntityManager em;

    @Transactional(readOnly = true)
    public Page<AiInspectReport> page(long actor, int page, int size) {
        return page(actor, page, size, ListQuery.EMPTY);
    }

    @SuppressWarnings("unchecked")
    @Transactional(readOnly = true)
    public Page<AiInspectReport> page(long actor, int page, int size, ListQuery grid) {
        var active = em.createNativeQuery("SELECT id FROM sys_user WHERE id=:actor AND status=1")
                .setParameter("actor", actor).getResultList();
        if (active.size() != 1) throw BusinessException.coded(403, "ACCESS_DENIED");
        var pageable = PageRequest.of(page,size);
        String scope = grid.where().isEmpty() ? "" : " WHERE 1=1" + grid.where();
        var count = em.createNativeQuery("SELECT COUNT(*) FROM ai_inspect_report r" + scope);
        var data = em.createNativeQuery("SELECT r.* FROM ai_inspect_report r" + scope + " ORDER BY "
                + (grid.order().isEmpty() ? "r.created_at DESC," : grid.order()) + "r.id DESC", AiInspectReport.class);
        grid.values().forEach((key, value) -> { count.setParameter(key, value); data.setParameter(key, value); });
        long total = ((Number) count.getSingleResult()).longValue();
        var rows=data
                .setFirstResult(Math.toIntExact(pageable.getOffset())).setMaxResults(size).getResultList();
        return new PageImpl<>(rows,pageable,total);
    }
}

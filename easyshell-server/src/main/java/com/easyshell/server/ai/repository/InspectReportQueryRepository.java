package com.easyshell.server.ai.repository;

import com.easyshell.server.ai.model.entity.AiInspectReport;
import com.easyshell.server.common.exception.BusinessException;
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

    @SuppressWarnings("unchecked")
    @Transactional(readOnly = true)
    public Page<AiInspectReport> page(long actor, int page, int size) {
        var active = em.createNativeQuery("SELECT id FROM sys_user WHERE id=:actor AND status=1")
                .setParameter("actor", actor).getResultList();
        if (active.size()!=1) throw new BusinessException(403,"Active user required");
        var pageable = PageRequest.of(page,size);
        long total=((Number)em.createNativeQuery("SELECT COUNT(*) FROM ai_inspect_report").getSingleResult()).longValue();
        var rows=em.createNativeQuery("SELECT r.* FROM ai_inspect_report r ORDER BY r.created_at DESC,r.id DESC",AiInspectReport.class)
                .setFirstResult(Math.toIntExact(pageable.getOffset())).setMaxResults(size).getResultList();
        return new PageImpl<>(rows,pageable,total);
    }
}

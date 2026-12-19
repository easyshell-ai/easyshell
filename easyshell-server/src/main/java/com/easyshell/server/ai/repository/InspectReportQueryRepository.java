package com.easyshell.server.ai.repository;

import com.easyshell.server.ai.model.entity.AiInspectReport;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.common.query.ListQuery;
import com.easyshell.server.common.query.EntityPage;
import jakarta.persistence.EntityManager;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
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

    @Transactional(readOnly = true)
    public Page<AiInspectReport> page(long actor, int page, int size, ListQuery grid) {
        var active = em.createNativeQuery("SELECT id FROM sys_user WHERE id=:actor AND status=1")
                .setParameter("actor", actor).getResultList();
        if (active.size() != 1) throw BusinessException.coded(403, "ACCESS_DENIED");
        return new EntityPage<>(AiInspectReport.class, "ai_inspect_report r")
                .read(em, PageRequest.of(page, size), grid, "r.created_at DESC,");
    }
}

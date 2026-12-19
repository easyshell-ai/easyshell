package com.easyshell.server.ai.repository;

import com.easyshell.server.ai.model.entity.AiInspectReport;
import com.easyshell.server.common.exception.BusinessException;
import jakarta.persistence.EntityManager;
import jakarta.persistence.Query;
import org.junit.jupiter.api.Test;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class InspectReportQueryRepositoryTest {
    @Test void bothActiveAccountsReadUnboundHistoricalReportsWithConsistentPagination() {
        var em=mock(EntityManager.class);
        var active=mock(Query.class);var count=mock(Query.class);var data=mock(Query.class);
        when(em.createNativeQuery("SELECT id FROM sys_user WHERE id=:actor AND status=1")).thenReturn(active);
        when(active.setParameter(eq("actor"),any())).thenReturn(active);
        when(active.getResultList()).thenReturn(List.of(1L));
        when(em.createNativeQuery("SELECT COUNT(*) FROM ai_inspect_report r WHERE 1=1")).thenReturn(count);
        when(count.getSingleResult()).thenReturn(3L);
        when(em.createNativeQuery("SELECT r.* FROM ai_inspect_report r WHERE 1=1 ORDER BY r.created_at DESC,r.id DESC",AiInspectReport.class)).thenReturn(data);
        when(data.setFirstResult(anyInt())).thenReturn(data);when(data.setMaxResults(anyInt())).thenReturn(data);
        var report=new AiInspectReport();report.setCreatedBy(99L);
        when(data.getResultList()).thenReturn(List.of(report));
        var repository=new InspectReportQueryRepository(em);
        for(long actor:List.of(1L,2L)) {
            var page=repository.page(actor,1,2);
            assertEquals(3,page.getTotalElements());assertSame(report,page.getContent().get(0));
            verify(active).setParameter("actor",actor);
        }
        verify(data,times(2)).setFirstResult(2);
        verify(data,times(2)).setMaxResults(2);
        verify(count,times(2)).getSingleResult();
    }

    @Test void inactiveIdentityAndDatabaseFailureCannotMasqueradeAsEmptyHistory() {
        var em=mock(EntityManager.class);var active=mock(Query.class);
        when(em.createNativeQuery(anyString())).thenReturn(active);
        when(active.setParameter(eq("actor"),any())).thenReturn(active);
        when(active.getResultList()).thenReturn(List.of());
        var repository=new InspectReportQueryRepository(em);
        assertEquals(403,assertThrows(BusinessException.class,()->repository.page(3,0,10)).getCode());
        when(active.getResultList()).thenThrow(new IllegalStateException("database unavailable"));
        assertThrows(IllegalStateException.class,()->repository.page(1,0,10));
        verify(em,times(2)).createNativeQuery(anyString());
    }
}

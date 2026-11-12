package com.easyshell.server.ai.service;

import com.easyshell.server.ai.model.entity.AiInspectReport;
import com.easyshell.server.ai.repository.*;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.entity.User;
import com.easyshell.server.repository.*;
import com.easyshell.server.service.HostAclService;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import java.util.Optional;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class InspectReportAccessServiceTest {
    @Test void historicalReportSurvivesRetiredHostAndMissingExecutionEvidence() {
        var reports=mock(AiInspectReportRepository.class);var users=mock(UserRepository.class);
        var jdbc=mock(JdbcTemplate.class);var tasks=mock(TaskRepository.class);var jobs=mock(JobRepository.class);
        var snapshots=mock(TaskTargetSnapshotRepository.class);var acl=mock(HostAclService.class);
        var service=new InspectReportAccessService(reports,jdbc,tasks,jobs,snapshots,acl,mock(InspectReportQueryRepository.class),users);
        var report=new AiInspectReport();report.setId(7L);report.setCreatedBy(99L);
        when(reports.findById(7L)).thenReturn(Optional.of(report));
        var actor=new User();actor.setStatus(1);actor.setRole("viewer");when(users.findById(2L)).thenReturn(Optional.of(actor));
        assertThat(service.detail(7L,2L,false)).isSameAs(report);
        verifyNoInteractions(jdbc,tasks,jobs,snapshots,acl);
        actor.setStatus(0);assertThatThrownBy(()->service.detail(7L,2L,true)).isInstanceOf(BusinessException.class);
        when(reports.findById(8L)).thenReturn(Optional.empty());
        assertThatThrownBy(()->service.detail(8L,2L,true)).isInstanceOf(BusinessException.class);
    }
}

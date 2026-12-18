package com.easyshell.server.ai.service;

import com.easyshell.server.ai.model.entity.AiInspectReport;
import com.easyshell.server.ai.repository.AiInspectReportRepository;
import com.easyshell.server.ai.repository.InspectReportQueryRepository;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.entity.User;
import com.easyshell.server.repository.UserRepository;
import org.junit.jupiter.api.Test;

import java.util.Optional;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class InspectReportAccessServiceTest {
    @Test
    void historicalReportSurvivesRetiredHostAndMissingExecutionEvidence() {
        var reports = mock(AiInspectReportRepository.class);
        var users = mock(UserRepository.class);
        var service = new InspectReportAccessService(reports, mock(InspectReportQueryRepository.class), users);
        var report = new AiInspectReport();
        report.setId(7L);
        report.setCreatedBy(99L);
        when(reports.findById(7L)).thenReturn(Optional.of(report));
        var actor = new User();
        actor.setStatus(1);
        when(users.findById(2L)).thenReturn(Optional.of(actor));
        assertThat(service.detail(7L, 2L)).isSameAs(report);
        assertThatThrownBy(() -> service.detail(8L, 2L)).isInstanceOf(BusinessException.class)
                .hasFieldOrPropertyWithValue("errorCode", "REPORT_NOT_FOUND");
        actor.setStatus(0);
        assertThatThrownBy(() -> service.detail(9L, 2L)).isInstanceOf(BusinessException.class)
                .hasFieldOrPropertyWithValue("errorCode", "ACCESS_DENIED");
        verify(reports, never()).findById(9L);
    }
}

package com.easyshell.server.ai.service;

import com.easyshell.server.ai.repository.*;
import com.easyshell.server.ai.model.entity.*;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.jdbc.core.JdbcTemplate;
import java.util.Optional;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

class ScheduledReportPostprocessorTest {
    @Test void durableClaimPreventsDuplicateNotificationAndNeverReplaysUnknown() {
        var jdbc=mock(JdbcTemplate.class);var reports=mock(AiInspectReportRepository.class);
        var schedules=mock(AiScheduledTaskRepository.class);var notifier=mock(ScheduledTaskNotifier.class);
        var report=new AiInspectReport();report.setId(7L);report.setScheduledTaskId(3L);
        var task=new AiScheduledTask();task.setNotifyChannels("telegram");task.setNotifyStrategy("always");
        when(jdbc.update(anyString(),eq(7L))).thenReturn(1,1,0);
        report.setScriptOutput("scheduled script finished");
        report.setPostprocessConfigJson(ScheduledPostprocessConfig.snapshot(task));
        task.setNotifyChannels("changed-destination");task.setNotifyAiPrompt("changed-prompt");
        when(reports.findById(7L)).thenReturn(Optional.of(report));
        when(notifier.notifyWithOutcome(any(),eq(report),eq("always"),any())).thenReturn("delivered");
        var models = mock(ChatModelFactory.class);
        var service=new ScheduledReportPostprocessor(jdbc,reports,schedules,models,notifier,new SensitiveDataFilter());
        service.process(7L);service.process(7L);
        verify(notifier,times(1)).notifyWithOutcome(any(),eq(report),eq("always"),eq(java.util.List.of("telegram")));
        assertEquals("completed_delivered",report.getPostprocessState());
        assertEquals("scheduled script finished", report.getScriptOutput());
        assertNull(report.getAiAnalysis());
        verifyNoInteractions(schedules, models);
    }

    @Test void networkFailureIsExplicitUnknownAndDoesNotAutomaticallyReclaim() {
        var jdbc=mock(JdbcTemplate.class);var reports=mock(AiInspectReportRepository.class);var schedules=mock(AiScheduledTaskRepository.class);
        var notifier=mock(ScheduledTaskNotifier.class);var report=new AiInspectReport();report.setScheduledTaskId(3L);
        var task=new AiScheduledTask();task.setNotifyChannels("telegram");task.setNotifyStrategy("always");
        when(jdbc.update(anyString(),eq(7L))).thenReturn(1,1,0);when(reports.findById(7L)).thenReturn(Optional.of(report));
        report.setPostprocessConfigJson(ScheduledPostprocessConfig.snapshot(task));
        doThrow(new IllegalStateException()).when(notifier).notifyWithOutcome(any(),any(),any(),any());
        var service=new ScheduledReportPostprocessor(jdbc,reports,schedules,mock(ChatModelFactory.class),notifier,new SensitiveDataFilter());
        service.process(7L);service.process(7L);assertEquals("failed_unknown",report.getPostprocessState());
        verify(notifier,times(1)).notifyWithOutcome(any(),any(),any(),any());
    }

    @ParameterizedTest
    @CsvSource({"unknown, notification_unknown", "partial, completed_notification_partial"})
    void savesReceiptStateWithoutReclaiming(String outcome, String state) {
        var jdbc = mock(JdbcTemplate.class);
        var reports = mock(AiInspectReportRepository.class);
        var notifier = mock(ScheduledTaskNotifier.class);
        var report = new AiInspectReport();
        var task = new AiScheduledTask();
        task.setNotifyChannels("telegram");
        task.setNotifyStrategy("always");
        report.setPostprocessConfigJson(ScheduledPostprocessConfig.snapshot(task));
        when(jdbc.update(anyString(), eq(7L))).thenReturn(1, 1, 0);
        when(reports.findById(7L)).thenReturn(Optional.of(report));
        when(notifier.notifyWithOutcome(any(), eq(report), eq("always"), any())).thenReturn(outcome);

        var service = new ScheduledReportPostprocessor(jdbc, reports, mock(AiScheduledTaskRepository.class),
                mock(ChatModelFactory.class), notifier, new SensitiveDataFilter());
        service.process(7L);
        service.process(7L);

        assertEquals(state, report.getPostprocessState());
        verify(notifier).notifyWithOutcome(any(), eq(report), eq("always"), any());
    }
}

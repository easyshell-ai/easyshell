package com.easyshell.server.ai.service;

import com.easyshell.server.ai.channel.ChannelMessageRouter;
import com.easyshell.server.ai.channel.PushOutcome;
import com.easyshell.server.ai.model.entity.AiInspectReport;
import com.easyshell.server.ai.model.entity.AiScheduledTask;
import com.easyshell.server.ai.repository.AiInspectReportRepository;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.repository.UserRepository;
import com.easyshell.server.service.AuditLogService;
import com.easyshell.server.support.TemplateH2Database;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertTimeout;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

class ScheduledReportPostprocessorTest {
    private final AiInspectReportRepository reports = mock(AiInspectReportRepository.class);
    private final ChatModelFactory models = mock(ChatModelFactory.class);
    private final ScheduledModelCalls calls = spy(new ScheduledModelCalls(models));
    private final ScheduledTaskNotifier notifier = mock(ScheduledTaskNotifier.class);
    private final ChannelMessageRouter channels = mock(ChannelMessageRouter.class);
    private JdbcTemplate jdbc;
    private ScheduledReportPostprocessor service;

    @BeforeEach
    void setup() {
        jdbc = new JdbcTemplate(new DriverManagerDataSource(TemplateH2Database.newUrl(), "sa", ""));
        service = new ScheduledReportPostprocessor(jdbc, reports, calls, notifier, new SensitiveDataFilter(),
                mock(AuditLogService.class), mock(UserRepository.class));
    }

    @AfterEach
    void stop() {
        service.shutdown();
        calls.shutdown();
    }

    @ParameterizedTest
    @CsvSource({"unknown,notification_unknown", "partial,completed_notification_partial",
            "delivered,completed_delivered", "skipped,completed_skipped", "failed,completed_notification_failed"})
    void onlyOneDeliveryToTheFrozenAudienceEvenForUnknownReceipts(String outcome, String state) {
        var report = pending(7);
        when(notifier.notifyWithOutcome(any(), eq(report), eq("always"), any())).thenAnswer(call -> {
            assertThat(state(7)).isEqualTo("notification_unknown");
            return outcome;
        });
        service.process(7L);
        service.process(7L);
        verify(notifier).notifyWithOutcome(any(), eq(report), eq("always"), eq(List.of("telegram")));
        assertThat(state(7)).isEqualTo(state);
        verifyNoInteractions(models);
        verify(reports, never()).save(any());
    }

    @ParameterizedTest
    @CsvSource({
            "success,always,timeout,DELIVERED,DELIVERED,analysis_failed_notify_delivered",
            "failed,on_failure,blank,DELIVERED,DELIVERED,analysis_failed_notify_delivered",
            "failed,always,error,DELIVERED,UNKNOWN,analysis_failed_notify_partial",
            "failed,on_failure,timeout,UNKNOWN,UNKNOWN,analysis_failed_notify_unknown",
            "success,always,null,PUSH_FAILED,PUSH_FAILED,analysis_failed_notify_failed"
    })
    void failedAnalysisStillSendsMaskedOutputOnceAndKeepsTheReceipt(String status, String strategy,
            String failure, PushOutcome outcome, PushOutcome secondTarget, String expected) throws Exception {
        var report = pendingAnalysis(status, strategy);
        useRealNotifier();
        doAnswer(call -> switch (failure) {
            case "timeout" -> throw new TimeoutException();
            case "error" -> throw new ExecutionException(new IllegalStateException());
            case "blank" -> "  \n";
            case "null" -> null;
            default -> throw new AssertionError(failure);
        }).when(calls).call(any(), anyString(), eq(180));
        when(channels.pushMessageDetailed(eq("telegram"), anyString())).thenAnswer(call -> {
            assertThat(state(1)).isEqualTo("analysis_failed_notify_unknown");
            assertThat(jdbc.queryForObject("SELECT ai_analysis FROM ai_inspect_report WHERE id=1", String.class))
                    .isNull();
            String text = call.getArgument(1);
            assertThat(text).contains("AI analysis unavailable", "result password=***",
                            "failed".equals(status) ? "Failed /" : "Success /")
                    .doesNotContain("hidden-output", "stale", "AI Analysis /");
            return new ChannelMessageRouter.PushReceipt(outcome, Map.of("target-1", outcome, "target-2", secondTarget));
        });
        service.process(1L);
        service.process(1L);
        assertThat(state(1)).isEqualTo(expected);
        assertThat(report.getStatus()).isEqualTo(status);
        assertThat(report.getAiAnalysis()).isNull();
        verify(channels).pushMessageDetailed(eq("telegram"), anyString());
        verifyNoMoreInteractions(channels);
        verify(calls).call(any(), anyString(), eq(180));
        verifyNoMoreInteractions(calls);
    }

    @ParameterizedTest
    @CsvSource({"success,on_failure", "failed,on_alert", "failed,ai_decide", "failed,none"})
    void failedAnalysisNeverSuppliesAStatusOrAnAlert(String status, String strategy) throws Exception {
        pendingAnalysis(status, strategy);
        useRealNotifier();
        doThrow(new TimeoutException()).when(calls).call(any(), anyString(), eq(180));
        service.process(1L);
        service.process(1L);
        assertThat(state(1)).isEqualTo("analysis_failed_notify_skipped");
        verifyNoInteractions(channels);
        verify(calls).call(any(), anyString(), eq(180));
        verifyNoMoreInteractions(calls);
    }

    @Test
    void exceptionAfterTheFallbackClaimCannotEraseAnalysisFailureOrReplayDelivery() throws Exception {
        pendingAnalysis("failed", "always");
        doReturn("").when(calls).call(any(), anyString(), eq(180));
        when(notifier.notifyWithOutcome(any(), any(), any(), any())).thenThrow(new IllegalStateException());
        service.process(1L);
        service.process(1L);
        assertThat(state(1)).isEqualTo("analysis_failed_notify_unknown");
        verify(notifier).notifyWithOutcome(any(), any(), any(), any());
    }

    @Test
    void interruptionDoesNotStartFallbackDelivery() throws Exception {
        pendingAnalysis("failed", "always");
        doThrow(new InterruptedException()).when(calls).call(any(), anyString(), eq(180));
        try {
            service.process(1L);
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
        } finally {
            Thread.interrupted();
        }
        service.process(1L);
        assertThat(state(1)).isEqualTo("failed_unknown");
        verifyNoInteractions(notifier);
    }

    @Test
    void maskedAnalysisRunsOnADedicatedWorkerAndIsPersistedBeforeNotification() {
        var report = pending(1);
        var config = new AiScheduledTask();
        config.setAiPrompt("review token=hidden-prompt");
        config.setNotifyStrategy("always");
        config.setNotifyChannels("telegram");
        report.setPostprocessConfigJson(ScheduledPostprocessConfig.snapshot(config));
        report.setScriptOutput("password=hidden-output");
        var model = mock(ChatModel.class);
        when(models.getChatModel(null, null)).thenReturn(model);
        when(model.call(any(Prompt.class))).thenAnswer(call -> {
            assertThat(Thread.currentThread().getName()).isEqualTo("scheduled-analysis");
            Prompt prompt = call.getArgument(0);
            assertThat(prompt.getInstructions().get(0).getText()).contains("review", "password=***")
                    .doesNotContain("hidden-prompt", "hidden-output");
            return new ChatResponse(List.of(new Generation(new AssistantMessage("token=hidden-analysis"))));
        });
        when(notifier.notifyWithOutcome(any(), eq(report), any(), any())).thenAnswer(call -> {
            assertThat(jdbc.queryForObject("SELECT ai_analysis FROM ai_inspect_report WHERE id=1", String.class))
                    .isEqualTo("token=***");
            return "delivered";
        });
        service.process(1L);
        assertThat(state(1)).isEqualTo("completed_delivered");
    }

    @Test
    void analysisAndNotificationUseTheFrozenModelWithoutMutatingItsDefaults() {
        var report = pending(1);
        var schedule = new AiScheduledTask();
        schedule.setAiProvider("connection-a");
        schedule.setAiModel("selected");
        schedule.setReasoningEffort("high");
        schedule.setAiPrompt("review");
        schedule.setNotifyStrategy("ai_decide");
        schedule.setNotifyChannels("telegram");
        report.setPostprocessConfigJson(ScheduledPostprocessConfig.snapshot(schedule));
        schedule.setAiModel("edited");
        schedule.setReasoningEffort("low");
        var model = mock(ChatModel.class);
        var defaults = OpenAiChatOptions.builder().model("selected").build();
        when(model.getDefaultOptions()).thenReturn(defaults);
        when(models.getChatModel("connection-a", "selected")).thenReturn(model);
        when(model.call(any(Prompt.class))).thenReturn(
                new ChatResponse(List.of(new Generation(new AssistantMessage("healthy")))),
                new ChatResponse(List.of(new Generation(new AssistantMessage("NO")))));
        useRealNotifier();
        service.process(1L);
        assertThat(state(1)).isEqualTo("completed_skipped");
        var sent = org.mockito.ArgumentCaptor.forClass(Prompt.class);
        verify(model, times(2)).call(sent.capture());
        for (Prompt prompt : sent.getAllValues()) {
            var options = (OpenAiChatOptions) prompt.getOptions();
            assertThat(options.getModel()).isEqualTo("selected");
            assertThat(options.getReasoningEffort()).isEqualTo("high");
        }
        assertThat(defaults.getReasoningEffort()).isNull();
    }

    @Test
    void failedNotificationIsNotReplayedAndOtherReportsAreIndependent() {
        var first = pending(1);
        var second = pending(2);
        when(notifier.notifyWithOutcome(any(), eq(first), any(), any())).thenThrow(new IllegalStateException());
        when(notifier.notifyWithOutcome(any(), eq(second), any(), any())).thenReturn("delivered");
        service.processPending();
        verify(notifier, timeout(5000)).notifyWithOutcome(any(), eq(second), any(), any());
        assertThat(state(1)).isEqualTo("failed_unknown");
        service.process(1L);
        verify(notifier).notifyWithOutcome(any(), eq(first), any(), any());
    }

    @Test
    void lostProcessingClaimAndUnsettledLegacyFailureCannotNotify() {
        var report = pending(1);
        when(reports.findById(1L)).thenAnswer(call -> {
            jdbc.update("UPDATE ai_inspect_report SET postprocess_state='failed_unknown' WHERE id=1");
            return Optional.of(report);
        });
        pending(2);
        jdbc.update("UPDATE ai_inspect_report SET status='failed' WHERE id=2");
        jdbc.update("""
                INSERT INTO ai_schedule_occurrence(id,scheduled_task_id,slot_key,state,report_id)
                VALUES('legacy',2,'slot:2','SENT',2)
                """);
        service.process(1L);
        service.process(2L);
        assertThat(state(1)).isEqualTo("failed_unknown");
        assertThat(state(2)).isEqualTo("pending");
        verifyNoInteractions(notifier);
    }

    @Test
    void saturatedWorkersLeaveWorkPendingAndNeverBlockTheTimer() throws Exception {
        var entered = new CountDownLatch(2);
        var release = new CountDownLatch(1);
        when(notifier.notifyWithOutcome(any(), any(), any(), any())).thenAnswer(call -> {
            entered.countDown();
            release.await(10, TimeUnit.SECONDS);
            return "delivered";
        });
        try {
            pending(1);
            pending(2);
            assertTimeout(Duration.ofSeconds(1), () -> {
                service.processPending();
                service.processPending();
            });
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            pending(3);
            assertTimeout(Duration.ofSeconds(1), () -> {
                for (int i = 0; i < 100; i++) service.processPending();
            });
            assertThat(state(3)).isEqualTo("pending");
            verify(reports, never()).findById(3L);
        } finally {
            release.countDown();
        }
    }

    private void useRealNotifier() {
        var sender = new ScheduledTaskNotifier(channels, calls);
        ReflectionTestUtils.setField(sender, "sensitiveDataFilter", new SensitiveDataFilter());
        ReflectionTestUtils.setField(sender, "audit", mock(AuditLogService.class));
        ReflectionTestUtils.setField(sender, "users", mock(UserRepository.class));
        when(notifier.notifyWithOutcome(any(), any(), any(), any())).thenAnswer(call ->
                sender.notifyWithOutcome(call.getArgument(0), call.getArgument(1), call.getArgument(2), call.getArgument(3)));
    }

    private AiInspectReport pendingAnalysis(String status, String strategy) {
        var report = pending(1);
        report.setStatus(status);
        report.setAiAnalysis("critical stale analysis");
        report.setScriptOutput("result password=hidden-output");
        jdbc.update("UPDATE ai_inspect_report SET status=?,ai_analysis=? WHERE id=1", status, report.getAiAnalysis());
        var schedule = new AiScheduledTask();
        schedule.setName("inspection");
        schedule.setAiPrompt("Review");
        schedule.setNotifyStrategy(strategy);
        schedule.setNotifyChannels("telegram, Telegram ");
        report.setPostprocessConfigJson(ScheduledPostprocessConfig.snapshot(schedule));
        return report;
    }

    private AiInspectReport pending(long id) {
        var report = new AiInspectReport();
        report.setId(id);
        report.setStatus("success");
        report.setExecutionTaskId("task-" + id);
        report.setScriptOutput("scheduled script finished");
        var schedule = new AiScheduledTask();
        schedule.setNotifyChannels("telegram");
        schedule.setNotifyStrategy("always");
        report.setPostprocessConfigJson(ScheduledPostprocessConfig.snapshot(schedule));
        schedule.setNotifyChannels("changed-destination");
        jdbc.update("""
                INSERT INTO ai_inspect_report(id,scheduled_task_id,execution_task_id,status,postprocess_state)
                VALUES(?,?,?,'success','pending')
                """, id, id, report.getExecutionTaskId());
        when(reports.findById(id)).thenReturn(Optional.of(report));
        return report;
    }

    private String state(long id) {
        return jdbc.queryForObject("SELECT postprocess_state FROM ai_inspect_report WHERE id=?", String.class, id);
    }
}

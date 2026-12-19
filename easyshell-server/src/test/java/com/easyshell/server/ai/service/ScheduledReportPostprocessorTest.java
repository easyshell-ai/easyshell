package com.easyshell.server.ai.service;

import com.easyshell.server.ai.channel.ChannelMessageRouter;
import com.easyshell.server.ai.channel.PushOutcome;
import com.easyshell.server.ai.model.entity.AiInspectReport;
import com.easyshell.server.ai.model.entity.AiScheduledTask;
import com.easyshell.server.ai.repository.AiInspectReportRepository;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.fasterxml.jackson.databind.ObjectMapper;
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
import org.springframework.jdbc.datasource.DataSourceTransactionManager;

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
    private InspectionJournal journal;
    private final AuditLogService audit = mock(AuditLogService.class);
    private ScheduledReportPostprocessor service;

    @BeforeEach
    void setup() {
        var db = new DriverManagerDataSource(TemplateH2Database.newUrl(), "sa", "");
        jdbc = new JdbcTemplate(db);
        jdbc.update("INSERT INTO sys_user(id,username,password,role,status) VALUES(701,'operator','unused','USER',1)");
        journal = new InspectionJournal(jdbc, new DataSourceTransactionManager(db), new ObjectMapper());
        service = new ScheduledReportPostprocessor(jdbc, reports, calls, notifier, new SensitiveDataFilter(),
                audit, journal);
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
        useRealNotifier();
        when(channels.pushMessageDetailed(eq("telegram"), anyString())).thenAnswer(call -> {
            assertThat(state(7)).isEqualTo("notification_unknown");
            return switch (outcome) {
                case "partial" -> new ChannelMessageRouter.PushReceipt(PushOutcome.DELIVERED,
                        Map.of("target-1", PushOutcome.DELIVERED, "target-2", PushOutcome.UNKNOWN));
                case "delivered" -> new ChannelMessageRouter.PushReceipt(PushOutcome.DELIVERED, Map.of("target-1", PushOutcome.DELIVERED));
                case "failed" -> new ChannelMessageRouter.PushReceipt(PushOutcome.PUSH_FAILED, Map.of("target-1", PushOutcome.PUSH_FAILED));
                case "skipped" -> new ChannelMessageRouter.PushReceipt(PushOutcome.NO_TARGETS, Map.of());
                default -> new ChannelMessageRouter.PushReceipt(PushOutcome.DELIVERED, Map.of());
            };
        });
        service.process(7L);
        service.process(7L);
        verify(notifier).notifyWithOutcome(any(), eq(report), argThat(v -> v.decision() == InspectionJournal.Decision.SEND), eq(List.of("telegram")));
        assertThat(state(7)).isEqualTo(state);
        verifyNoInteractions(models);
        verify(channels).pushMessageDetailed(eq("telegram"), anyString());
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
            assertThat(text).contains("severity=UNKNOWN", "output: result password=***", "status=" + status)
                    .doesNotContain("hidden-output", "stale", "summary:");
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
        boolean uncertain = "on_alert".equals(strategy) || "ai_decide".equals(strategy);
        assertThat(state(1)).isEqualTo(uncertain ? "decision_unknown" : "analysis_failed_notify_skipped");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ai_chat_notification WHERE user_id=701 AND kind='INSPECTION_DECISION_UNKNOWN'",
                Integer.class)).isEqualTo(uncertain ? 1 : 0);
        verifyNoInteractions(channels);
        verify(calls).call(any(), anyString(), eq(180));
        verifyNoMoreInteractions(calls);
    }

    @Test
    void expiredAnalysisAndMissingEvidenceKeepSeparateOwnerIssuesWithoutDelivery() {
        pendingAnalysis("success", "on_alert");
        jdbc.update("UPDATE ai_inspect_report SET postprocess_state='processing_unknown',analysis_deadline=CURRENT_TIMESTAMP(6) WHERE id=1");
        journal.invalidate(1L, false);
        assertThat(state(1)).isEqualTo("processing_unknown");
        service.recover(1L);
        service.recover(1L);
        assertThat(state(1)).isEqualTo("decision_unknown");
        pendingMissingEvidence(2, "success", null);
        service.process(2L);
        service.process(2L);
        assertThat(state(2)).isEqualTo("decision_unknown");
        assertThat(jdbc.queryForList("""
                SELECT request_id FROM ai_chat_notification WHERE user_id=701 AND body='1'
                AND kind='INSPECTION_DECISION_UNKNOWN' AND session_id IS NULL
                """, String.class)).containsExactlyInAnyOrder("1", "2");
        verifyNoInteractions(calls, models, notifier, channels, audit);
    }

    @Test
    void repeatedVerifiedFailureKeepsOneReadIssueButAnotherExecutionGetsItsOwn() {
        pendingMissingEvidence(1, "failed", "JOBS_FAILED");
        pendingMissingEvidence(2, "failed", "JOBS_FAILED");
        // The binding is one-to-one. Seed the first receipt to exercise a duplicate at the unique key itself.
        String key = "inspection-decision:701:1:JOBS_FAILED:" + cn.hutool.crypto.digest.DigestUtil.sha256Hex("task-1");
        seedReadIssue(key);
        for (long id : List.of(1L, 2L)) {
            service.process(id);
            service.process(id);
            service.recover(id);
            assertThat(state(id)).isEqualTo("decision_unknown");
        }
        assertThat(jdbc.queryForList("""
                SELECT request_id FROM ai_chat_notification WHERE user_id=701 AND body='1'
                  AND kind='INSPECTION_DECISION_UNKNOWN'
                """, String.class)).containsExactlyInAnyOrder("1", "2");
        assertThat(jdbc.queryForObject("""
                SELECT request_id FROM ai_chat_notification WHERE id='existing' AND dedupe_key=? AND state='READ' AND read_at IS NOT NULL
                """, String.class, key)).isEqualTo("1");
        assertThat(jdbc.queryForObject("SELECT dedupe_key FROM ai_chat_notification WHERE request_id='2' AND state='UNREAD'",
                String.class)).startsWith("inspection-decision:701:1:JOBS_FAILED:").isNotEqualTo(key);
        verifyNoInteractions(calls, models, notifier, channels, audit);
    }

    @Test
    void missingOrContradictoryFaultProofFallsBackToIndividualReports() {
        pendingMissingEvidence(1, "failed", null);
        pendingMissingEvidence(2, "failed", "JOBS_FAILED: task-1");
        pendingMissingEvidence(3, "success", "JOBS_FAILED");
        for (long id : List.of(1L, 2L, 3L)) service.process(id);
        assertThat(jdbc.queryForList("""
                SELECT dedupe_key FROM ai_chat_notification WHERE user_id=701 AND kind='INSPECTION_DECISION_UNKNOWN'
                ORDER BY request_id
                """, String.class)).containsExactly("inspection-decision:701:1:report:1", "inspection-decision:701:1:report:2",
                "inspection-decision:701:1:report:3");
        verifyNoInteractions(calls, models, notifier, channels, audit);
    }

    @Test
    void newFaultDoesNotReclassifyOrReopenAnOlderScheduleOnlyIssue() {
        pendingMissingEvidence(1, "failed", "JOBS_FAILED");
        jdbc.update("""
                UPDATE ai_inspect_report SET postprocess_state='decision_unknown',inspection_verdict='{}',notification_receipts='{}'
                WHERE id=1
                """);
        seedReadIssue("inspection-decision:1");
        pendingMissingEvidence(2, "failed", "JOBS_FAILED");
        service.process(1L);
        service.recover(1L);
        service.process(2L);
        assertThat(jdbc.queryForObject("""
                SELECT inspection_verdict FROM ai_inspect_report WHERE id=1 AND postprocess_state='decision_unknown'
                """, String.class)).isEqualTo("{}");
        assertThat(jdbc.queryForObject("""
                SELECT request_id FROM ai_chat_notification WHERE id='existing' AND dedupe_key='inspection-decision:1'
                  AND state='READ' AND read_at IS NOT NULL
                """, String.class)).isEqualTo("1");
        assertThat(jdbc.queryForList("SELECT request_id FROM ai_chat_notification WHERE user_id=701 AND state='UNREAD'",
                String.class)).containsExactly("2");
        verifyNoInteractions(calls, models, notifier, channels, audit);
    }

    @Test
    void changedEvidenceBeforeCommitInvalidatesTheDecision() throws Exception {
        pendingAnalysis("success", "on_alert");
        doAnswer(call -> {
            jdbc.update("UPDATE ai_inspect_report SET script_output='changed' WHERE id=1");
            return """
                    {"summary":"check","severity":"CRITICAL","recommendation":"SEND"}
                    """;
        }).when(calls).call(any(), anyString(), eq(180));
        service.process(1L);
        assertThat(state(1)).isEqualTo("failed_unknown");
        verifyNoInteractions(notifier, audit);
    }

    @Test
    void aRevokedAccountStopsTheNextChannelAndRetainsTheFirstReceipt() throws Exception {
        var report = pending(1);
        var schedule = new AiScheduledTask();
        schedule.setNotifyStrategy("always");
        schedule.setNotifyChannels("telegram,discord");
        configure(report, schedule);
        useRealNotifier();
        when(channels.pushMessageDetailed(eq("telegram"), anyString())).thenAnswer(call -> {
            jdbc.update("UPDATE sys_user SET status=0 WHERE id=701");
            return new ChannelMessageRouter.PushReceipt(PushOutcome.DELIVERED, Map.of("target-1", PushOutcome.DELIVERED));
        });
        service.process(1L);
        service.process(1L);
        var receipts = new ObjectMapper().readTree(jdbc.queryForObject(
                "SELECT notification_receipts FROM ai_inspect_report WHERE id=1", String.class));
        assertThat(receipts.at("/telegram/outcome").asText()).isEqualTo("DELIVERED");
        assertThat(receipts.at("/discord/outcome").asText()).isEqualTo("UNKNOWN");
        assertThat(state(1)).isEqualTo("notification_unknown");
        verify(channels).pushMessageDetailed(eq("telegram"), anyString());
        verifyNoMoreInteractions(channels);
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {
            "UPDATE ai_scheduled_task SET definition_version=2", "UPDATE task SET created_by=702",
            "UPDATE ai_schedule_occurrence SET state='FAILED'", "UPDATE ai_scheduled_task SET enabled=0",
            "UPDATE ai_scheduled_task SET notify_channels='edited'", "UPDATE ai_scheduled_task SET execution_user_id=702"
    })
    void staleExecutionAuthorityStopsBeforeInference(String change) throws Exception {
        pendingAnalysis("success", "always");
        jdbc.update(change);
        service.process(1L);
        assertThat(state(1)).isEqualTo("failed_unknown");
        verifyNoInteractions(notifier, models);
        verify(calls, never()).call(any(), anyString(), anyInt());
    }

    @Test
    void aHistoricalReportWithoutCoverageIsNeverSubmittedForNewAnalysis() {
        pendingAnalysis("success", "always");
        jdbc.update("UPDATE ai_inspect_report SET output_coverage=NULL WHERE id=1");
        service.process(1L);
        assertThat(state(1)).isEqualTo("pending");
        verifyNoInteractions(models, notifier);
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
        assertThat(state(1)).isEqualTo("processing_unknown");
        verifyNoInteractions(notifier);
    }

    @Test
    void maskedAnalysisRunsOnADedicatedWorkerAndIsPersistedBeforeNotification() {
        var report = pending(1);
        var config = new AiScheduledTask();
        config.setAiPrompt("review token=hidden-prompt");
        config.setNotifyStrategy("always");
        config.setNotifyChannels("telegram");
        report.setScriptOutput("password=hidden-output");
        configure(report, config);
        var model = mock(ChatModel.class);
        when(models.getChatModel(null, null)).thenReturn(model);
        when(model.call(any(Prompt.class))).thenAnswer(call -> {
            assertThat(Thread.currentThread().getName()).isEqualTo("scheduled-analysis");
            Prompt prompt = call.getArgument(0);
            assertThat(prompt.getUserMessage().getText()).contains("review", "password=***")
                    .doesNotContain("hidden-prompt", "hidden-output");
            return response("token=hidden-analysis", "INFO", "SKIP");
        });
        useRealNotifier();
        when(channels.pushMessageDetailed(eq("telegram"), anyString())).thenAnswer(call -> {
            assertThat(jdbc.queryForObject("SELECT ai_analysis FROM ai_inspect_report WHERE id=1", String.class))
                    .isEqualTo("token=***");
            return new ChannelMessageRouter.PushReceipt(PushOutcome.DELIVERED, Map.of("target-1", PushOutcome.DELIVERED));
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
        configure(report, schedule);
        schedule.setAiModel("edited");
        schedule.setReasoningEffort("low");
        var model = mock(ChatModel.class);
        var defaults = OpenAiChatOptions.builder().model("selected").build();
        when(model.getDefaultOptions()).thenReturn(defaults);
        when(models.getChatModel("connection-a", "selected")).thenReturn(model);
        when(model.call(any(Prompt.class))).thenReturn(response("healthy", "NONE", "SKIP"));
        useRealNotifier();
        service.process(1L);
        assertThat(state(1)).isEqualTo("completed_skipped");
        var sent = org.mockito.ArgumentCaptor.forClass(Prompt.class);
        verify(model).call(sent.capture());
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
        assertThat(state(1)).isEqualTo("notification_unknown");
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
        jdbc.update("UPDATE ai_schedule_occurrence SET state='SENT' WHERE report_id=2");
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
        var sender = new ScheduledTaskNotifier(channels, journal, new SensitiveDataFilter(), audit);
        when(notifier.notifyWithOutcome(any(), any(), any(), any())).thenAnswer(call ->
                sender.notifyWithOutcome(call.getArgument(0), call.getArgument(1), call.getArgument(2), call.getArgument(3)));
    }

    private ChatResponse response(String summary, String severity, String recommendation) {
        String json = """
                {"summary":"%s","severity":"%s","recommendation":"%s"}
                """.formatted(summary, severity, recommendation);
        return new ChatResponse(List.of(new Generation(new AssistantMessage(json))));
    }

    private void seedReadIssue(String key) {
        jdbc.update("""
                INSERT INTO ai_chat_notification(id,user_id,request_id,kind,title,body,dedupe_key,state,read_at)
                VALUES('existing',701,'1','INSPECTION_DECISION_UNKNOWN','INSPECTION_DECISION_UNKNOWN','1',?,'READ',CURRENT_TIMESTAMP(6))
                """, key);
    }

    private void pendingMissingEvidence(long id, String status, String error) {
        var report = pending(id);
        report.setScheduledTaskId(1L);
        report.setStatus(status);
        report.setOutputCoverage("MISSING");
        report.setScriptOutput("JOBS_FAILED: task-1");
        jdbc.update("UPDATE ai_inspect_report SET scheduled_task_id=1,status=?,output_coverage='MISSING' WHERE id=?", status, id);
        jdbc.update("UPDATE ai_schedule_occurrence SET scheduled_task_id=1,error=? WHERE report_id=?", error, id);
        var schedule = new AiScheduledTask();
        schedule.setAiPrompt("Review");
        schedule.setNotifyStrategy("on_alert");
        schedule.setNotifyChannels("telegram, Telegram ");
        configure(report, schedule);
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
        configure(report, schedule);
        return report;
    }

    private void configure(AiInspectReport report, AiScheduledTask task) {
        if (task.getName() == null) task.setName("inspection");
        task.setTaskType("custom");
        task.setScriptTemplate("echo probe");
        task.setCreatedBy(701L);
        report.setPostprocessConfigJson(ScheduledPostprocessConfig.snapshot(task));
        jdbc.update("""
                UPDATE ai_scheduled_task SET name=?,ai_prompt=?,notify_strategy=?,notify_channels=?,notify_ai_prompt=?,
                    ai_provider=?,ai_model=?,reasoning_effort=? WHERE id=?
                """, task.getName(), task.getAiPrompt(), task.getNotifyStrategy(), task.getNotifyChannels(),
                task.getNotifyAiPrompt(), task.getAiProvider(), task.getAiModel(), task.getReasoningEffort(), report.getScheduledTaskId());
        jdbc.update("UPDATE ai_inspect_report SET script_output=?,postprocess_config_json=? WHERE id=?",
                report.getScriptOutput(), report.getPostprocessConfigJson(), report.getId());
        var intent = ScheduledScriptIntent.of(task, false, task.getScriptTemplate()).withSchedule(null, ScheduleTrigger.TIMER);
        try {
            jdbc.update("UPDATE ai_schedule_occurrence SET state=?,definition_snapshot_json=? WHERE report_id=?",
                    "failed".equals(report.getStatus()) ? "FAILED" : "COMPLETED", new ObjectMapper().writeValueAsString(intent), report.getId());
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new AssertionError(e);
        }
    }

    private AiInspectReport pending(long id) {
        var report = new AiInspectReport();
        report.setId(id);
        report.setCreatedBy(701L);
        report.setScheduledTaskId(id);
        report.setStatus("success");
        report.setExecutionTaskId("task-" + id);
        report.setScriptOutput("scheduled script finished");
        report.setOutputCoverage("COMPLETE");
        var schedule = new AiScheduledTask();
        schedule.setNotifyChannels("telegram");
        schedule.setNotifyStrategy("always");
        jdbc.update("""
                INSERT INTO ai_scheduled_task(id,name,created_by,enabled,target_type,task_type,cron_expression,target_ids,
                        script_template,definition_version) VALUES(?,'inspection',701,1,'agent','custom','0 0 * * * *','host','echo probe',1)
                """, id);
        jdbc.update("""
                INSERT INTO task(id,name,source,status,total_count,created_by,timeout_seconds,created_at)
                VALUES(?,'inspection','scheduled',2,1,701,120,CURRENT_TIMESTAMP(6))
                """, report.getExecutionTaskId());
        jdbc.update("""
                INSERT INTO ai_inspect_report(id,scheduled_task_id,execution_task_id,status,postprocess_state,created_by,output_coverage)
                VALUES(?,?,?,'success','pending',701,'COMPLETE')
                """, id, id, report.getExecutionTaskId());
        jdbc.update("INSERT INTO task_target_snapshot VALUES (?,1,0)", report.getExecutionTaskId());
        jdbc.update("INSERT INTO ai_inspect_report_task_binding VALUES (?,?)", id, report.getExecutionTaskId());
        jdbc.update("""
                INSERT INTO ai_schedule_occurrence(id,scheduled_task_id,slot_key,state,report_id,task_id,planned_epoch,definition_version,trigger_kind)
                VALUES(?,?,?,'COMPLETED',?,?,100,1,'TIMER')
                """, "occurrence-" + id, id, "slot-" + id, id, report.getExecutionTaskId());
        configure(report, schedule);
        when(reports.findById(id)).thenReturn(Optional.of(report));
        return report;
    }

    private String state(long id) {
        return jdbc.queryForObject("SELECT postprocess_state FROM ai_inspect_report WHERE id=?", String.class, id);
    }
}

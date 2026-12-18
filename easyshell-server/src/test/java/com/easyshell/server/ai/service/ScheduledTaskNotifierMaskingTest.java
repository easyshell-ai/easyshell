package com.easyshell.server.ai.service;

import com.easyshell.server.ai.channel.ChannelMessageRouter;
import com.easyshell.server.ai.channel.PushOutcome;
import com.easyshell.server.ai.model.entity.AiInspectReport;
import com.easyshell.server.ai.model.entity.AiScheduledTask;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.service.AuditLogService;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.*;

class ScheduledTaskNotifierMaskingTest {
    private final ChannelMessageRouter channels = mock(ChannelMessageRouter.class);
    private final InspectionJournal journal = mock(InspectionJournal.class);
    private final SensitiveDataFilter filter = new SensitiveDataFilter();
    private final ScheduledTaskNotifier notifier = new ScheduledTaskNotifier(channels, journal, filter, mock(AuditLogService.class));
    private final AiScheduledTask task = new AiScheduledTask();
    private final AiInspectReport report = new AiInspectReport();
    private final InspectionJournal.Verdict send = new InspectionJournal.Verdict("UNKNOWN", "MISSING", "UNKNOWN",
            InspectionJournal.Decision.SEND);

    @Test void outboundRawExecutionOutputUsesSharedMasking() {
        task.setName("inspection");
        report.setCreatedBy(2L);
        report.setStatus("failed");
        report.setScriptOutput("password=should-not-leave");
        when(journal.canDeliver(eq(report), eq(send), anyMap())).thenReturn(true);
        when(channels.pushMessageDetailed(eq("telegram"), anyString()))
                .thenReturn(new ChannelMessageRouter.PushReceipt(PushOutcome.UNKNOWN, Map.of("target-1", PushOutcome.UNKNOWN)));
        assertEquals("unknown", notifier.notifyWithOutcome(task, report, send, List.of("telegram", "telegram")));
        verify(channels).pushMessageDetailed(eq("telegram"), argThat(text ->
                !text.contains("should-not-leave") && text.contains("inspection")));
    }

    @Test void masksTheFullFallbackOutputBeforeTruncatingAtTheSummaryLimit() {
        task.setAiPrompt("review");
        report.setStatus("failed");
        report.setScriptOutput(".".repeat(1485) + " sk-" + "x".repeat(30) + " trailing text");
        when(journal.canDeliver(eq(report), eq(send), anyMap())).thenReturn(true);
        when(channels.pushMessageDetailed(eq("telegram"), anyString())).thenReturn(
                new ChannelMessageRouter.PushReceipt(PushOutcome.DELIVERED, Map.of("target-1", PushOutcome.DELIVERED)));
        assertEquals("delivered", notifier.notifyWithOutcome(task, report, send, List.of("telegram")));
        verify(channels).pushMessageDetailed(eq("telegram"), argThat(text ->
                text.contains("sk-***") && !text.contains("sk-x") && text.endsWith("…")));
    }

    @Test void decisionUsesOnlyMaskedInputsAndHonorsANegativeResult() throws Exception {
        var models = mock(ScheduledModelCalls.class);
        task.setAiPrompt("review");
        task.setNotifyAiPrompt("watch token=hidden-criterion");
        report.setScriptOutput("password=hidden-analysis");
        report.setOutputCoverage("COMPLETE");
        when(models.call(same(task), anyString(), eq(180))).thenReturn("""
                {"summary":"Review complete","severity":"NONE","recommendation":"SKIP"}
                """);
        var result = new InspectionAnalysis(models, filter).analyze(task, report);
        var decision = ScheduledReportPostprocessor.decide("ai_decide", "success", result);
        assertEquals(InspectionJournal.Decision.SKIP, decision);
        verify(models).call(same(task), argThat(prompt -> prompt.contains("watch token=***")
                && prompt.contains("password=***") && !prompt.contains("hidden-")), eq(180));
        verifyNoInteractions(channels);
    }
}

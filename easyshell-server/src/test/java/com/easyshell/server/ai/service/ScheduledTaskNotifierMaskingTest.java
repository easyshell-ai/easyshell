package com.easyshell.server.ai.service;

import com.easyshell.server.ai.channel.ChannelMessageRouter;
import com.easyshell.server.ai.channel.PushOutcome;
import com.easyshell.server.ai.model.entity.*;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import org.junit.jupiter.api.Test;
import java.util.List;
import java.util.Map;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

class ScheduledTaskNotifierMaskingTest {
    @Test void outboundRawExecutionOutputUsesSharedMasking() {
        var channels=mock(ChannelMessageRouter.class);
        var notifier=new ScheduledTaskNotifier(channels,mock(ScheduledModelCalls.class));
        org.springframework.test.util.ReflectionTestUtils.setField(notifier,"sensitiveDataFilter",new SensitiveDataFilter());
        org.springframework.test.util.ReflectionTestUtils.setField(notifier,"audit",mock(com.easyshell.server.service.AuditLogService.class));
        var users=mock(com.easyshell.server.repository.UserRepository.class);
        when(users.findById(2L)).thenReturn(java.util.Optional.empty());
        org.springframework.test.util.ReflectionTestUtils.setField(notifier,"users",users);
        var task=new AiScheduledTask();task.setName("inspection");
        var report=new AiInspectReport();report.setCreatedBy(2L);report.setStatus("failed");report.setScriptOutput("password=should-not-leave");
        when(channels.pushMessageDetailed(eq("telegram"), anyString()))
                .thenReturn(new ChannelMessageRouter.PushReceipt(PushOutcome.UNKNOWN, Map.of("target-1", PushOutcome.UNKNOWN)));
        assertEquals("unknown", notifier.notifyWithOutcome(task, report, "always", List.of("telegram", " Telegram ")));
        verify(channels).pushMessageDetailed(eq("telegram"), argThat(text ->
                !text.contains("should-not-leave") && text.contains("inspection")));
    }

    @Test void masksTheFullFallbackOutputBeforeTruncatingAtTheSummaryLimit() {
        var channels = mock(ChannelMessageRouter.class);
        var notifier = new ScheduledTaskNotifier(channels, mock(ScheduledModelCalls.class));
        org.springframework.test.util.ReflectionTestUtils.setField(notifier, "sensitiveDataFilter", new SensitiveDataFilter());
        org.springframework.test.util.ReflectionTestUtils.setField(notifier, "audit", mock(com.easyshell.server.service.AuditLogService.class));
        var task = new AiScheduledTask();
        task.setAiPrompt("review");
        var report = new AiInspectReport();
        report.setStatus("failed");
        report.setScriptOutput(".".repeat(1485) + " sk-" + "x".repeat(30) + " trailing text");
        when(channels.pushMessageDetailed(eq("telegram"), anyString())).thenReturn(
                new ChannelMessageRouter.PushReceipt(PushOutcome.DELIVERED, Map.of("target-1", PushOutcome.DELIVERED)));
        assertEquals("delivered", notifier.notifyWithOutcome(task, report, "on_failure", List.of("telegram")));
        verify(channels).pushMessageDetailed(eq("telegram"), argThat(text ->
                text.contains("sk-***") && !text.contains("sk-x") && text.contains("Truncated")));
    }

    @Test void decisionUsesOnlyMaskedInputsAndHonorsANegativeResult() throws Exception {
        var channels = mock(ChannelMessageRouter.class);
        var models = mock(ScheduledModelCalls.class);
        var notifier = new ScheduledTaskNotifier(channels, models);
        org.springframework.test.util.ReflectionTestUtils.setField(notifier, "sensitiveDataFilter", new SensitiveDataFilter());
        var task = new AiScheduledTask();
        task.setNotifyAiPrompt("watch token=hidden-criterion");
        var report = new AiInspectReport();
        report.setAiAnalysis("password=hidden-analysis");
        when(models.call(same(task), anyString(), eq(60))).thenReturn("NO");
        assertEquals("skipped", notifier.notifyWithOutcome(task, report, "ai_decide", List.of("telegram")));
        verify(models).call(same(task), argThat(prompt -> prompt.contains("watch token=***")
                && prompt.contains("password=***") && !prompt.contains("hidden-")), eq(60));
        verifyNoInteractions(channels);
    }
}

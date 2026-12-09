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
        var notifier=new ScheduledTaskNotifier(channels,mock(ChatModelFactory.class));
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
}

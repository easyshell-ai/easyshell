package com.easyshell.server.ai.tool;

import com.easyshell.server.ai.model.entity.AiScheduledTask;
import com.easyshell.server.ai.repository.AiInspectReportRepository;
import com.easyshell.server.ai.repository.AiScheduledTaskRepository;
import com.easyshell.server.ai.service.AiSchedulerService;
import com.easyshell.server.ai.service.InspectReportAccessService;
import com.easyshell.server.ai.tool.scope.ServerToolInvocation;
import com.easyshell.server.model.entity.User;
import com.easyshell.server.repository.UserRepository;
import org.junit.jupiter.api.Test;

import java.util.Optional;

import static org.mockito.Mockito.*;

class ScheduledTaskToolTest {
    @Test void retriesUseTheSameServerInvocationNotANewManualKey() {
        var tasks = mock(AiScheduledTaskRepository.class);
        var scheduler = mock(AiSchedulerService.class);
        var users = mock(UserRepository.class);
        var owner = new User();
        owner.setStatus(1);
        when(users.findById(7L)).thenReturn(Optional.of(owner));
        var task = new AiScheduledTask();
        task.setId(2L);
        task.setCreatedBy(7L);
        when(tasks.findById(2L)).thenReturn(Optional.of(task));
        var tool = new ScheduledTaskTool(tasks, mock(AiInspectReportRepository.class), scheduler,
                users, mock(InspectReportAccessService.class)).forUser(7L, null);
        ServerToolInvocation.call("a", () -> tool.triggerScheduledTask(2L));
        ServerToolInvocation.call("a", () -> tool.triggerScheduledTask(2L));
        ServerToolInvocation.call("b", () -> tool.triggerScheduledTask(2L));
        verify(scheduler, times(2)).executeScheduledTaskAsync(task, 7L, "tool:a");
        verify(scheduler).executeScheduledTaskAsync(task, 7L, "tool:b");
        verifyNoMoreInteractions(scheduler);
    }
}

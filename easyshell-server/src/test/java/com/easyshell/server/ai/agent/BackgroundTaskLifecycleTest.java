package com.easyshell.server.ai.agent;

import com.easyshell.server.ai.config.AgenticConfigService;
import com.easyshell.server.ai.orchestrator.OrchestratorEngine;
import com.easyshell.server.ai.tool.scope.AiToolContext;
import com.easyshell.server.security.LiteUserAccess;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class BackgroundTaskLifecycleTest {

    private BackgroundTaskManager manager;

    private BackgroundTaskManager manager() {
        var config = mock(AgenticConfigService.class);
        when(config.getInt(anyString(), anyInt())).thenReturn(1);
        manager = new BackgroundTaskManager(config);
        ReflectionTestUtils.setField(manager, "users", mock(LiteUserAccess.class));
        return manager;
    }

    @AfterEach
    void tearDown() {
        if (manager != null) manager.shutdown();
    }

    @Test
    void removesOnlyCompletedTasksOlderThanThirtyMinutes() {
        var manager = manager();
        @SuppressWarnings("unchecked")
        Map<String, BackgroundTask> tasks = (Map<String, BackgroundTask>) ReflectionTestUtils.getField(manager, "tasks");
        assertThat(tasks).isNotNull();

        BackgroundTask old = new BackgroundTask("old", "expert");
        old.setStatus("completed");
        old.setCompletedAt(Instant.now().minus(31, ChronoUnit.MINUTES));
        BackgroundTask recent = new BackgroundTask("recent", "expert");
        recent.setStatus("completed");
        recent.setCompletedAt(Instant.now());
        BackgroundTask running = new BackgroundTask("running", "expert");
        running.setStatus("running");
        tasks.put(old.getTaskId(), old);
        tasks.put(recent.getTaskId(), recent);
        tasks.put(running.getTaskId(), running);

        ReflectionTestUtils.invokeMethod(manager, "cleanupCompletedTasks");

        assertThat(tasks).containsOnlyKeys("recent", "running");
    }

    @Test
    void rejectsSubmissionWhenEveryRetainedTaskIsRunning() {
        var manager = manager();
        @SuppressWarnings("unchecked")
        Map<String, BackgroundTask> tasks = (Map<String, BackgroundTask>) ReflectionTestUtils.getField(manager, "tasks");
        for (int i = 0; i < 1000; i++) {
            BackgroundTask task = new BackgroundTask("running-" + i, "expert");
            task.setStatus("running");
            tasks.put(task.getTaskId(), task);
        }
        var context = new AiToolContext(7L, "ip", "parent", new AiToolContext.Global());
        var definition = new AgentDefinition();
        definition.setName("expert");

        org.assertj.core.api.Assertions.assertThatThrownBy(() -> manager.submit(definition, "prompt",
                        mock(OrchestratorEngine.class), context))
                .hasMessageContaining("capacity reached");
    }

    @Test
    void evictsOldestCompletedTaskBeforeRefusingAtCapacity() {
        var manager = manager();
        @SuppressWarnings("unchecked")
        Map<String, BackgroundTask> tasks = (Map<String, BackgroundTask>) ReflectionTestUtils.getField(manager, "tasks");
        for (int i = 0; i < 1000; i++) {
            BackgroundTask task = new BackgroundTask("completed-" + i, "expert");
            task.setStatus("completed");
            task.setCompletedAt(Instant.now().minus(i, ChronoUnit.SECONDS));
            tasks.put(task.getTaskId(), task);
        }
        var engine = mock(OrchestratorEngine.class);
        var context = new AiToolContext(7L, "ip", "parent", new AiToolContext.Global());
        when(engine.delegateSubAgent(org.mockito.ArgumentMatchers.any(), anyString(), anyString(), org.mockito.ArgumentMatchers.eq(context)))
                .thenReturn("answer");
        var definition = new AgentDefinition();
        definition.setName("expert");

        String taskId = manager.submit(definition, "prompt", engine, context);

        assertThat(tasks).hasSize(1000).doesNotContainKey("completed-999").containsKey(taskId);
    }
}

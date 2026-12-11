package com.easyshell.server.workflow.engine;

import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.websocket.WorkflowRunWebSocketHandler;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Primary;
import org.springframework.stereotype.Component;

import java.util.function.Consumer;

/**
 * WebSocket implementation of the workflow event outlet (§6.7.1 outlet 2 and §6.4).
 *
 * <p>The engine takes an optional {@code Consumer<WorkflowEvent>} and receives
 * this bean when present. Otherwise it falls back to {@link WorkflowEventPublisher}
 * logging. This adds delivery at the outlet without modifying engine checks or
 * the dispatch gate.</p>
 *
 * <p>Reuse {@link WorkflowEventPublisher} for logging with the {@code ***} mask
 * and no payload. WebSocket messages contain only type, runId, nodeKey, message,
 * and at; do not forward structured payloads that may contain sensitive output.</p>
 */
@Slf4j
@Component
@Primary
public class WorkflowEventBroadcaster implements Consumer<WorkflowEvent> {

    private final WorkflowEventPublisher logPublisher;
    private final WorkflowRunWebSocketHandler runWebSocketHandler;
    private final SensitiveDataFilter sensitiveDataFilter;

    public WorkflowEventBroadcaster(WorkflowRunWebSocketHandler runWebSocketHandler,
                                    SensitiveDataFilter sensitiveDataFilter) {
        this.runWebSocketHandler = runWebSocketHandler;
        this.sensitiveDataFilter = sensitiveDataFilter;
        this.logPublisher = new WorkflowEventPublisher(sensitiveDataFilter);
    }

    @Override
    public void accept(WorkflowEvent event) {
        logPublisher.accept(event);
        try {
            runWebSocketHandler.broadcast(new WorkflowEvent(event.type(), event.runId(), event.nodeKey(),
                    sensitiveDataFilter.filter(event.message()), null, event.at()));
        } catch (Exception e) {
            // A WebSocket send failure must not affect execution.
            log.warn("工作流事件 WS 推送失败: run={} type={} err={}", event.runId(), event.type(), e.getMessage());
        }
    }
}

package com.easyshell.server.workflow.engine;

import com.easyshell.server.ai.security.SensitiveDataFilter;
import lombok.extern.slf4j.Slf4j;

import java.util.function.Consumer;

/**
 * Workflow event outlet (§6.7.1, outlet 2), where messages are filtered before
 * {@code /ws/workflow/run} delivery. M1 initially logged only; WebSocket delivery
 * can be added here without changing any execution defense or gate.
 *
 * <p>Redact message through {@link SensitiveDataFilter} using {@code ***}.
 * Do not log payloads: node output may contain sensitive data. Publish only the
 * human-readable summary.</p>
 */
@Slf4j
public class WorkflowEventPublisher implements Consumer<WorkflowEvent> {

    private final SensitiveDataFilter sensitiveDataFilter;

    public WorkflowEventPublisher() {
        this(new SensitiveDataFilter());
    }

    public WorkflowEventPublisher(SensitiveDataFilter sensitiveDataFilter) {
        this.sensitiveDataFilter = sensitiveDataFilter;
    }

    @Override
    public void accept(WorkflowEvent event) {
        log.info("[workflow] run={} node={} type={} msg={}", event.runId(), event.nodeKey(), event.type(),
                event.message() == null ? "-" : sensitiveDataFilter.filter(event.message()));
    }
}

package com.easyshell.server.ai.service;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class AiSchedulerCompletionTest {
    @Test void bookkeepingFailureCannotTurnCommittedExecutionOrConfirmationIntoFailed() {
        var report=new com.easyshell.server.ai.model.entity.AiInspectReport();report.setExecutionTaskId("real");report.setStatus("running");
        AiSchedulerService.preserveCommittedExecution(report);assertEquals("running",report.getStatus());
        report.setExecutionTaskId(null);report.setPendingTaskId("pending");report.setStatus("pending_confirmation");
        AiSchedulerService.preserveCommittedExecution(report);assertEquals("pending_confirmation",report.getStatus());
    }
}

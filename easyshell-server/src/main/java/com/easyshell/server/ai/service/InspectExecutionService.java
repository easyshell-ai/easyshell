package com.easyshell.server.ai.service;

import com.easyshell.server.ai.model.entity.AiInspectReport;
import com.easyshell.server.ai.repository.AiInspectReportRepository;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.entity.Task;
import com.easyshell.server.service.DispatchConfirmationService;
import com.easyshell.server.service.TaskService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

@Service
@RequiredArgsConstructor
public class InspectExecutionService {
    private final TaskService tasks;
    private final AiInspectReportRepository reports;
    private final DispatchConfirmationService confirmations;
    private final ScheduledExecutionBinding binding;
    private final PlatformTransactionManager transactionManager;

    public record Execution(Task task, AiInspectReport report) { }

    public Execution create(String occurrenceId) {
        var transactions = new TransactionTemplate(transactionManager);
        transactions.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        transactions.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        try {
            return transactions.execute(status -> createLocked(occurrenceId, false));
        } catch (BusinessException risk) {
            if (risk.getCode() != 449) throw risk;
            // All locks and reservations from the first attempt are gone. Revalidate from scratch.
            return transactions.execute(status -> createLocked(occurrenceId, true));
        }
    }

    private Execution createLocked(String occurrenceId, boolean pending) {
        var locked = binding.claim(occurrenceId);
        var scheduled = locked.schedule();
        var scope = locked.scope();
        // The schedule itself is not risk authority. Only a personal decision can authorize a non-LOW script.
        Task task = pending ? confirmations.submitScheduled(locked)
                : binding.dispatch(scope, () -> tasks.createAndDispatch(locked.request(), scope.intent().actor()));
        AiInspectReport report = new AiInspectReport();
        report.setScheduledTaskId(scheduled.getId());
        report.setTaskType(scheduled.getTaskType());
        report.setTaskName(scheduled.getName());
        String summary = scheduled.getTargetType() + ": " + scheduled.getTargetIds();
        report.setTargetSummary(summary.length() <= 512 ? summary : scheduled.getTargetType() + ": "
                + scope.snapshot().selectors().size() + " selectors, " + scope.snapshot().targets().size() + " hosts");
        report.setCreatedBy(scheduled.executionActor());
        report.setPostprocessConfigJson(ScheduledPostprocessConfig.snapshot(scheduled));
        report.setStatus(pending ? "pending_confirmation" : "running");
        if (pending) report.setPendingTaskId(task.getId());
        else report.setExecutionTaskId(task.getId());
        reports.saveAndFlush(report);
        binding.bind(scope, report.getId(), task.getId(), pending);
        return new Execution(task, report);
    }
}

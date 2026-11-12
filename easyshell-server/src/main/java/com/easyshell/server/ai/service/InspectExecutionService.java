package com.easyshell.server.ai.service;

import com.easyshell.server.ai.model.entity.AiInspectReport;
import com.easyshell.server.ai.model.entity.AiScheduledTask;
import com.easyshell.server.ai.repository.AiInspectReportRepository;
import com.easyshell.server.model.dto.TaskCreateRequest;
import com.easyshell.server.model.entity.Task;
import com.easyshell.server.service.TaskService;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class InspectExecutionService {
    private final TaskService tasks;
    private final AiInspectReportRepository reports;
    private final JdbcTemplate jdbc;
    @org.springframework.beans.factory.annotation.Autowired
    private org.springframework.transaction.PlatformTransactionManager transactionManager;

    public record Execution(Task task, AiInspectReport report) { }

    public Execution create(AiScheduledTask scheduled, TaskCreateRequest request) {
        var transactions=new org.springframework.transaction.support.TransactionTemplate(transactionManager);
        transactions.setPropagationBehavior(org.springframework.transaction.TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        try {
            return transactions.execute(status -> persist(scheduled,tasks.createAndDispatch(request, scheduled.executionActor()),false));
        } catch (com.easyshell.server.common.exception.BusinessException risk) {
            if (risk.getCode()!=449) throw risk;
            // The failed attempt has completely rolled back before creating its confirmation.
            return transactions.execute(status -> persist(scheduled,
                    tasks.submitForConfirmation(request,scheduled.executionActor(),"scheduled",null),true));
        }
    }

    private Execution persist(AiScheduledTask scheduled,Task task,boolean pending) {
        AiInspectReport report = new AiInspectReport();
        report.setScheduledTaskId(scheduled.getId());
        report.setTaskType(scheduled.getTaskType());
        report.setTaskName(scheduled.getName());
        report.setTargetSummary(scheduled.getTargetType() + ": " + scheduled.getTargetIds());
        report.setCreatedBy(scheduled.executionActor());
        report.setPostprocessConfigJson(ScheduledPostprocessConfig.snapshot(scheduled));
        report.setStatus(pending ? "pending_confirmation" : "running");
        if (pending) report.setPendingTaskId(task.getId());
        else report.setExecutionTaskId(task.getId());
        String taskId=task.getId();
        reports.saveAndFlush(report);
        jdbc.update("INSERT INTO ai_inspect_report_task_binding (report_id, task_id) VALUES (?, ?)", report.getId(), taskId);
        return new Execution(task, report);
    }
}

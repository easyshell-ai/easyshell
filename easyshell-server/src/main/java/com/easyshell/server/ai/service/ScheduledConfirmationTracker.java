package com.easyshell.server.ai.service;

import com.easyshell.server.ai.repository.AiInspectReportRepository;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.repository.JobRepository;
import com.easyshell.server.repository.TaskRepository;
import com.easyshell.server.service.TaskService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.data.domain.PageRequest;
import java.util.Set;

/** Observes durable confirmations and jobs; never submits or retries execution. */
@Service
@RequiredArgsConstructor
public class ScheduledConfirmationTracker {
    private final AiInspectReportRepository reports;
    private final TaskService tasks;
    private final TaskRepository executions;
    private final JobRepository jobs;
    private final SensitiveDataFilter filter;
    private final org.springframework.jdbc.core.JdbcTemplate jdbc;
    @org.springframework.beans.factory.annotation.Autowired
    private com.easyshell.server.security.LiteUserAccess users;
    private long cursor;

    @Scheduled(fixedDelay=10000)
    @Transactional
    public void refresh() {
        var batch=reports.findByStatusInAndIdGreaterThanOrderByIdAsc(
                Set.of("pending_confirmation","running"),cursor,PageRequest.of(0,100));
        if(batch.isEmpty()) { cursor=0;return; }
        for(var report:batch) {
            cursor=report.getId();
            if(report.getPendingTaskId()==null && report.getExecutionTaskId()==null) continue;
            if(report.getExecutionTaskId()==null) {
                try { users.requireActive(report.getCreatedBy()); }
                catch(com.easyshell.server.common.exception.BusinessException disabled) {
                    report.setStatus("blocked");report.setAiAnalysis("Execution account unavailable; rebind the schedule and submit a new intent.");reports.save(report);continue;
                }
                var confirmation=tasks.confirmationSummary(report.getPendingTaskId());
                if(confirmation==null || confirmation.status()==null) { report.setStatus("invalid");reports.save(report);continue; }
                if("confirmed".equals(confirmation.status())) {
                    if(confirmation.dispatchedTaskId()==null) { report.setStatus("invalid");reports.save(report);continue; }
                    report.setExecutionTaskId(confirmation.dispatchedTaskId());report.setStatus("running");
                    jdbc.update("INSERT INTO ai_inspect_report_task_binding(report_id,task_id) SELECT ?,? WHERE NOT EXISTS "
                            +"(SELECT 1 FROM ai_inspect_report_task_binding WHERE report_id=?)",report.getId(),report.getExecutionTaskId(),report.getId());
                    jdbc.update("UPDATE ai_inspect_report_task_binding SET task_id=? WHERE report_id=?",report.getExecutionTaskId(),report.getId());
                } else if(Set.of("rejected","expired","invalid","blocked").contains(confirmation.status())) {
                    report.setStatus(confirmation.status());reports.save(report);continue;
                } else {
                    if(confirmation.expiresAt()!=null && confirmation.expiresAt().isBefore(java.time.LocalDateTime.now())) {
                        report.setStatus("expired");reports.save(report);
                    }
                    continue;
                }
            }
            var task=executions.findById(report.getExecutionTaskId()).orElse(null);
            var results=jobs.findByTaskId(report.getExecutionTaskId());
            if(task==null) { report.setStatus("invalid");reports.save(report);continue; }
            boolean complete=task.getTotalCount()!=null && task.getTotalCount()>0 && task.getTotalCount()==results.size()
                    && results.stream().allMatch(job->job.getStatus()!=null && job.getStatus()>=2);
            if(complete) {
                report.setStatus(results.stream().allMatch(job->Integer.valueOf(2).equals(job.getStatus())
                        && Integer.valueOf(0).equals(job.getExitCode())) ? "success" : "failed");
                report.setScriptOutput(filter.filter(results.stream().map(job->job.getOutput()==null ? "" : job.getOutput())
                        .collect(java.util.stream.Collectors.joining("\n"))));
                report.setPostprocessState("pending");
            } else if(task.getCreatedAt()!=null && task.getCreatedAt().plusSeconds(
                    Math.max(120,task.getTimeoutSeconds()==null ? 120 : task.getTimeoutSeconds())+60L).isBefore(java.time.LocalDateTime.now())) {
                report.setStatus("unknown");
                report.setAiAnalysis("Execution result is incomplete; inspect task jobs before taking further action. Execution will not be retried automatically.");
            }
            reports.save(report);
        }
    }
}

package com.easyshell.server.ai.service;

import com.easyshell.server.ai.repository.*;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.ai.chat.prompt.Prompt;
import java.util.Arrays;

/** Claims work durably before any model/network call. A crash leaves an explicit unknown
 * result and never replays notifications automatically. No database transaction spans IO. */
@Service
@RequiredArgsConstructor
public class ScheduledReportPostprocessor {
    private final JdbcTemplate jdbc;
    private final AiInspectReportRepository reports;
    private final AiScheduledTaskRepository schedules;
    private final ChatModelFactory models;
    private final ScheduledTaskNotifier notifier;
    private final SensitiveDataFilter filter;
    @org.springframework.beans.factory.annotation.Autowired
    private com.easyshell.server.service.AuditLogService audit;
    @org.springframework.beans.factory.annotation.Autowired
    private com.easyshell.server.repository.UserRepository users;

    @Scheduled(fixedDelay=10000)
    public void processPending() {
        var ids=jdbc.queryForList("SELECT id FROM ai_inspect_report WHERE postprocess_state='pending' ORDER BY id LIMIT 20",Long.class);
        for(Long id:ids) process(id);
    }

    public void process(Long id) {
        if(jdbc.update("UPDATE ai_inspect_report SET postprocess_state='processing_unknown' WHERE id=? AND postprocess_state='pending'",id)!=1) return;
        var report=reports.findById(id).orElse(null);
        if(report==null) return;
        try {
            var schedule=ScheduledPostprocessConfig.restore(report.getPostprocessConfigJson());
            if(schedule.getAiPrompt()!=null && !schedule.getAiPrompt().isBlank() && report.getScriptOutput()!=null) {
                String output=filter.filter(report.getScriptOutput());
                String prompt=filter.filter(schedule.getAiPrompt())+"\n\n"+output.substring(0,Math.min(output.length(),8000));
                var analysis=java.util.concurrent.CompletableFuture.supplyAsync(()->models.getChatModel(null).call(new Prompt(prompt)));
                try { report.setAiAnalysis(filter.filter(analysis.get(180,java.util.concurrent.TimeUnit.SECONDS).getResult().getOutput().getText())); }
                finally { analysis.cancel(true); }
                reports.save(report);
                String text=report.getAiAnalysis()==null ? "" : report.getAiAnalysis().toLowerCase();
                if(java.util.List.of("critical","严重","fatal","out of memory","disk full","vulnerability","service down")
                        .stream().anyMatch(text::contains)) {
                    var actor=users.findById(report.getCreatedBy()).orElse(null);
                    audit.log(report.getCreatedBy(),actor==null ? "account:"+report.getCreatedBy() : actor.getUsername(),
                            "AI_INSPECT_ALERT","ai_inspect_report",String.valueOf(id),"Critical inspection finding", "scheduler","alert");
                }
            }
            if(jdbc.update("UPDATE ai_inspect_report SET postprocess_state='notification_unknown' WHERE id=? AND postprocess_state='processing_unknown'",id)!=1)
                return;
            String outcome=notifier.notifyWithOutcome(schedule,report,schedule.getNotifyStrategy(),
                    schedule.getNotifyChannels()==null ? java.util.List.of() : Arrays.stream(schedule.getNotifyChannels().split(",")).map(String::trim).filter(value->!value.isEmpty()).toList());
            report.setPostprocessState(switch(outcome) {
                case "delivered" -> "completed_delivered";
                case "skipped" -> "completed_skipped";
                case "partial" -> "completed_notification_partial";
                case "unknown" -> "notification_unknown";
                default -> "completed_notification_failed";
            });reports.save(report);
        } catch(Exception failure) {
            report.setPostprocessState("failed_unknown");
            reports.save(report);
        }
    }
}

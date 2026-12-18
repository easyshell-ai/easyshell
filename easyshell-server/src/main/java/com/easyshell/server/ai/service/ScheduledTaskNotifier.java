package com.easyshell.server.ai.service;

import com.easyshell.server.ai.channel.ChannelMessageRouter;
import com.easyshell.server.ai.channel.ChannelMessageRouter.PushReceipt;
import com.easyshell.server.ai.channel.PushOutcome;
import com.easyshell.server.ai.model.entity.AiInspectReport;
import com.easyshell.server.ai.model.entity.AiScheduledTask;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.service.AuditLogService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Delivery consumes a committed decision. It never interprets the report or calls a model. */
@Slf4j
@Service
@RequiredArgsConstructor
public class ScheduledTaskNotifier {
    private static final PushReceipt UNKNOWN = new PushReceipt(PushOutcome.UNKNOWN, Map.of());
    private final ChannelMessageRouter router;
    private final InspectionJournal journal;
    private final SensitiveDataFilter filter;
    private final AuditLogService audit;

    String notifyWithOutcome(AiScheduledTask task, AiInspectReport report, InspectionJournal.Verdict verdict,
                             List<String> channels) {
        if (verdict.decision() != InspectionJournal.Decision.SEND || channels.isEmpty()) return "skipped";
        String message = format(task, report, verdict);
        var results = new LinkedHashMap<String, PushReceipt>();
        channels.forEach(channel -> results.put(channel, UNKNOWN));
        boolean failed = task.getAiPrompt() != null && !task.getAiPrompt().isBlank() && report.getAiAnalysis() == null;
        var iterator = results.keySet().iterator();
        while (iterator.hasNext()) {
            if (Thread.currentThread().isInterrupted() || !journal.canDeliver(report, verdict, results)) break;
            String channel = iterator.next();
            PushReceipt receipt;
            try {
                receipt = router.pushMessageDetailed(channel, message);
            } catch (RuntimeException unavailable) {
                receipt = UNKNOWN;
            }
            if (receipt == null || !receipt.consistent()) receipt = UNKNOWN;
            results.put(channel, receipt);
            String state = iterator.hasNext() ? null : ScheduledReportPostprocessor.outcomeState(failed, aggregate(results));
            journal.record(report, results, state);
            audit(report, channel, receipt);
        }
        return aggregate(results);
    }

    private static String aggregate(Map<String, PushReceipt> results) {
        var receipts = results.values();
        if (receipts.stream().allMatch(r -> r.outcome() == PushOutcome.DELIVERED && !r.partial())) return "delivered";
        if (receipts.stream().anyMatch(r -> r.outcome() == PushOutcome.DELIVERED)) return "partial";
        if (receipts.stream().anyMatch(r -> r.outcome() == PushOutcome.UNKNOWN)) return "unknown";
        return receipts.stream().anyMatch(r -> r.outcome() == PushOutcome.PUSH_FAILED) ? "failed" : "skipped";
    }

    private void audit(AiInspectReport report, String channel, PushReceipt receipt) {
        try {
            long actor = report.getCreatedBy();
            audit.log(actor, "account:" + actor, "SCHEDULED_REPORT_NOTIFY", "ai_inspect_report",
                    report.getId().toString(), "channel=" + channel + ", targets=" + receipt.targets(), "scheduler",
                    receipt.partial() ? "partial" : receipt.outcome().code());
        } catch (RuntimeException failure) {
            log.warn("SCHEDULE_RECEIPT_AUDIT_FAILED report={} channel={}", report.getId(), channel);
        }
    }

    private String format(AiScheduledTask task, AiInspectReport report, InspectionJournal.Verdict verdict) {
        String summary = report.getAiAnalysis();
        String text = filter.filter(summary == null ? report.getScriptOutput() : summary);
        if (text == null) text = "";
        if (text.codePointCount(0, text.length()) > 1500) text = text.substring(0, text.offsetByCodePoints(0, 1500)) + "…";
        return "report=%s task=%s status=%s severity=%s coverage=%s%n%s: %s".formatted(report.getId(),
                filter.filter(task.getName()), report.getStatus(), verdict.severity(), verdict.coverage(),
                summary == null ? "output" : "summary", text);
    }
}

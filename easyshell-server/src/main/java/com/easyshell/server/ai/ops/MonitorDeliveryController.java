package com.easyshell.server.ai.ops;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.common.result.R;
import com.easyshell.server.security.ActiveUser;
import com.easyshell.server.security.CurrentUser;
import com.easyshell.server.service.AuditLogService;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDateTime;
import java.util.List;

/** Owner review of uncertain external notifications. No metric payload, provider response or retry capability. */
@RestController
@RequiredArgsConstructor
@PreAuthorize("hasRole('USER')")
@RequestMapping("/api/v1/monitor/probes/{probeId}/deliveries")
public class MonitorDeliveryController {
    private final AiOpsStore store;
    private final AiOpsTargets targets;
    private final AuditLogService audit;

    public record Delivery(long id, long probeId, long triggerId, long subscriptionId, long bindingRevision,
                           long episode, String edge, String destination, String status, String error,
                           LocalDateTime createdAt) {}
    public record Acknowledgment(long subscriptionId, long bindingRevision) {}

    // Use the delivery's immutable binding revision: consent withdrawal can already have advanced the subscription.
    private static final String OWNED = """
            SELECT d.id,t.probe_id,s.trigger_id,d.subscription_id,d.binding_revision,d.episode,d.edge,
                   s.destination,d.status,d.error,d.created_at
            FROM monitor_probe p JOIN monitor_trigger t ON t.probe_id=p.id AND t.owner_id=p.created_by
            JOIN monitor_subscription s ON s.trigger_id=t.id JOIN monitor_delivery d ON d.subscription_id=s.id
            WHERE p.id=? AND p.created_by=? AND p.managed=FALSE AND p.retired_at IS NULL
              AND s.plan_id IS NULL AND s.scope_key='SOURCE' AND s.destination LIKE 'NOTIFY:%'
              AND s.destination<>'NOTIFY:inapp'
            """;
    private static final RowMapper<Delivery> ROW = (rs, n) -> new Delivery(rs.getLong("id"), rs.getLong("probe_id"),
            rs.getLong("trigger_id"), rs.getLong("subscription_id"), rs.getLong("binding_revision"),
            rs.getLong("episode"), rs.getString("edge"), rs.getString("destination"), rs.getString("status"),
            rs.getString("error"), AiOpsStore.time(rs, "created_at"));

    @GetMapping("/unknown")
    public R<List<Delivery>> unknown(@PathVariable long probeId, @RequestParam(defaultValue = "0") long afterId,
                                     @CurrentUser ActiveUser actor) {
        new MonitorTriggerPolicy(store, targets).active(actor.id());
        return R.ok(store.jdbc.query(OWNED + " AND d.status='UNKNOWN' AND d.id>? ORDER BY d.id LIMIT 100",
                ROW, probeId, actor.id(), afterId));
    }

    @PostMapping("/{deliveryId}/acknowledge")
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public R<Void> acknowledge(@PathVariable long probeId, @PathVariable long deliveryId,
                               @RequestBody Acknowledgment input, @CurrentUser ActiveUser actor) {
        var policy = new MonitorTriggerPolicy(store, targets);
        policy.active(actor.id());
        policy.lock(actor.id(), probeId);
        var delivery = store.optional(OWNED + " AND d.id=? FOR UPDATE", ROW, probeId, actor.id(), deliveryId)
                .orElseThrow(() -> new BusinessException(404, "MONITOR_DELIVERY_NOT_FOUND"));
        if (input == null || input.subscriptionId() != delivery.subscriptionId()
                || input.bindingRevision() != delivery.bindingRevision()) {
            throw MonitorTriggerPolicy.conflict("DELIVERY_CHANGED");
        }
        if ("DONE".equals(delivery.status()) && "ACK_UNKNOWN".equals(delivery.error())) return R.ok(null);
        // DONE closes processing, not proof of receipt. Preserve the original uncertainty in the same transaction.
        if (store.jdbc.update("""
                UPDATE monitor_delivery SET status='DONE',error='ACK_UNKNOWN' WHERE id=? AND status='UNKNOWN'
                """, delivery.id()) != 1) throw MonitorTriggerPolicy.conflict("DELIVERY_CHANGED");
        audit.logSync(actor.id(), actor.username(), "MONITOR_ACK_UNKNOWN", "monitor_delivery",
                String.valueOf(delivery.id()), store.json(delivery), null, "success");
        return R.ok(null);
    }
}

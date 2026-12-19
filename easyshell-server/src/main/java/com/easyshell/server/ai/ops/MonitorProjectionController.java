package com.easyshell.server.ai.ops;

import com.easyshell.server.common.result.R;
import java.util.Map;
import com.easyshell.server.monitor.model.MonitorProbe;
import com.easyshell.server.security.ActiveUser;
import com.easyshell.server.security.CurrentUser;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import static com.easyshell.server.ai.ops.MonitorViews.*;

@RestController
@RequiredArgsConstructor
@PreAuthorize("hasRole('USER')")
@RequestMapping("/api/v1/monitor")
public class MonitorProjectionController {
    private final MonitorProjection projection;

    R<Page> page(int page, int size, String q, String kind, String status, String rules, Long planId, Long probeId,
                 Long triggerId, Long subscriptionId, ActiveUser actor) {
        return page(page, size, q, kind, status, rules, planId, probeId, triggerId, subscriptionId, actor, Map.of());
    }

    @GetMapping("/probes/page")
    public R<Page> page(@RequestParam(defaultValue = "1") int page,
                        @RequestParam(defaultValue = "20") int size,
                        @RequestParam(required = false) String q,
                        @RequestParam(required = false) String kind,
                        @RequestParam(required = false) String status,
                        @RequestParam(required = false) String rules,
                        @RequestParam(required = false) Long planId,
                        @RequestParam(required = false) Long probeId,
                        @RequestParam(required = false) Long triggerId,
                        @RequestParam(required = false) Long subscriptionId,
                        @CurrentUser ActiveUser actor, @RequestParam Map<String, String> params) {
        return R.ok(projection.page(actor.id(), page, size,
                new MonitorProjection.Filter(q, kind, status, rules, planId, probeId, triggerId, subscriptionId),
                MonitorProjectionQueries.columns(params)));
    }

    @GetMapping("/probes/{id}")
    public R<MonitorProbe> detail(@PathVariable long id, @CurrentUser ActiveUser actor) {
        return R.ok(projection.detail(actor.id(), id));
    }

    @GetMapping("/probes/{id}/triggers")
    public R<Children> children(@PathVariable long id,
                                @RequestParam(defaultValue = "1") int page,
                                @RequestParam(defaultValue = "50") int size,
                                @CurrentUser ActiveUser actor) {
        return R.ok(projection.children(actor.id(), id, page, size));
    }

    @GetMapping("/plans/{planId}/triggers")
    public R<PlanTriggers> plan(@PathVariable long planId, @CurrentUser ActiveUser actor) {
        return R.ok(projection.plan(actor.id(), planId));
    }
}

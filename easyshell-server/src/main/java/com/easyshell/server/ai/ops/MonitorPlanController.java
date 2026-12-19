package com.easyshell.server.ai.ops;

import com.easyshell.server.common.result.R;
import com.easyshell.server.security.ActiveUser;
import com.easyshell.server.security.CurrentUser;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonSetter;
import com.fasterxml.jackson.annotation.Nulls;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;
import java.util.List;

@RestController
@RequiredArgsConstructor
@PreAuthorize("hasRole('USER')")
@RequestMapping("/api/v1/monitor/plans")
public class MonitorPlanController {
    private final MonitorPlanLifecycle lifecycle;

    record Retirement(String token,
                      @JsonProperty(required = true) @JsonSetter(nulls = Nulls.FAIL) boolean retireRules,
                      @JsonProperty(required = true) @JsonSetter(nulls = Nulls.FAIL) boolean retireProbes) {}

    record BatchRetirement(List<AiOpsModels.PlanRevision> plans, String token) {}

    @PostMapping("/impact")
    public R<MonitorPlanLifecycle.BatchImpact> preview(@RequestBody List<AiOpsModels.PlanRevision> plans,
                                                       @CurrentUser ActiveUser actor) {
        return R.ok(lifecycle.preview(actor.id(), plans));
    }

    @PostMapping("/retire")
    public R<Void> retireBatch(@RequestBody BatchRetirement input, @CurrentUser ActiveUser actor) {
        lifecycle.retireBatch(actor.id(), input.plans(), input.token());
        return R.ok(null);
    }

    @GetMapping("/{id}/impact")
    public R<MonitorPlanImpact.Impact> impact(@PathVariable long id, @CurrentUser ActiveUser actor) {
        return R.ok(lifecycle.impact(actor.id(), id));
    }

    @PostMapping("/{id}/retire")
    public R<Void> retire(@PathVariable long id, @RequestBody Retirement input, @CurrentUser ActiveUser actor) {
        lifecycle.retire(actor.id(), id, input.token(), input.retireRules(), input.retireProbes());
        return R.ok(null);
    }
}

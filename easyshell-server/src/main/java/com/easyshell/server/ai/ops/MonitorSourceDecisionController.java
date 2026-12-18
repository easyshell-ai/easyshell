package com.easyshell.server.ai.ops;

import com.easyshell.server.common.result.R;
import com.easyshell.server.security.ActiveUser;
import com.easyshell.server.security.CurrentUser;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import static com.easyshell.server.ai.ops.MonitorSourceDecisions.Input;
import static com.easyshell.server.ai.ops.MonitorSourceDecisions.Result;

@RestController
@RequiredArgsConstructor
@PreAuthorize("hasRole('USER')")
@RequestMapping("/api/v1/monitor/plans/{planId}/sources")
public class MonitorSourceDecisionController {
    private final MonitorSourceDecisions decisions;

    @PostMapping("/preview")
    public R<Result> preview(@PathVariable long planId, @RequestBody Input input, @CurrentUser ActiveUser actor) {
        return R.ok(decisions.preview(actor.id(), planId, input));
    }

    @PostMapping("/apply")
    public R<Result> apply(@PathVariable long planId, @RequestBody Input input, @CurrentUser ActiveUser actor) {
        return R.ok(decisions.apply(actor.id(), planId, input));
    }
}

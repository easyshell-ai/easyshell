package com.easyshell.server.ai.ops;

import com.easyshell.server.common.result.R;
import com.easyshell.server.security.ActiveUser;
import com.easyshell.server.security.CurrentUser;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequiredArgsConstructor
@PreAuthorize("hasRole('USER')")
@RequestMapping("/api/v1/monitor/passive")
public class MonitorPassiveController {
    private final MonitorPassiveSources sources;

    @PostMapping
    public R<Long> create(@RequestBody MonitorPassiveSources.Input input, @CurrentUser ActiveUser actor) {
        return R.ok(sources.create(actor.id(), input));
    }

    @GetMapping("/targets")
    public R<MonitorPassiveSources.Targets> targets(@CurrentUser ActiveUser actor) {
        return R.ok(sources.targets(actor.id()));
    }
}

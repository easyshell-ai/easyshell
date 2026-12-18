package com.easyshell.server.monitor.controller;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.common.result.R;
import com.easyshell.server.monitor.service.MonitorProbeService;
import com.easyshell.server.security.ActiveUser;
import com.easyshell.server.security.CurrentUser;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

@RestController
@RequiredArgsConstructor
@PreAuthorize("hasRole('USER')")
@RequestMapping("/api/v1/monitor")
public class MonitorSourceController {
    private final MonitorProbeService probes;

    public record Toggle(Long version, Boolean enabled) {}

    @PostMapping("/probes/{id}/enabled")
    public R<Void> enabled(@PathVariable long id, @RequestBody Toggle input, @CurrentUser ActiveUser actor) {
        if (input == null || input.version() == null || input.version() < 0 || input.enabled() == null) {
            throw new BusinessException(400, "MONITOR_SOURCE_SWITCH_INVALID");
        }
        probes.setEnabled(actor.id(), id, input.version(), input.enabled());
        return R.ok(null);
    }
}

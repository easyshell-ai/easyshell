package com.easyshell.server.ai.ops;

import com.easyshell.server.common.result.R;
import com.easyshell.server.security.ActiveUser;
import com.easyshell.server.security.CurrentUser;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequiredArgsConstructor
@PreAuthorize("hasRole('USER')")
public class MonitorAlertAdoptionController {
    private final MonitorAlertAdoption adoption;

    @PostMapping("/api/v1/monitor/probes/{id}/adoption")
    public R<MonitorAlertAdoption.Result> change(@PathVariable long id,
                                                @RequestBody MonitorAlertAdoption.Change change,
                                                @CurrentUser ActiveUser actor) {
        return R.ok(adoption.change(actor.id(), id, change));
    }
}

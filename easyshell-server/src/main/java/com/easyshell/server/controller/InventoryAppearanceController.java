package com.easyshell.server.controller;

import com.easyshell.server.common.result.R;
import com.easyshell.server.model.dto.InventoryAppearance;
import com.easyshell.server.security.ActiveUser;
import com.easyshell.server.security.CurrentUser;
import com.easyshell.server.service.InventoryAppearanceService;
import com.easyshell.server.service.InventoryAppearanceService.AppearanceView;
import com.easyshell.server.service.InventoryAppearanceService.HostAppearances;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/inventory-appearance")
@RequiredArgsConstructor
public class InventoryAppearanceController {
    private final InventoryAppearanceService appearance;

    @GetMapping("/hosts")
    public R<HostAppearances> hosts(@CurrentUser ActiveUser actor) {
        return R.ok(appearance.hosts(actor.id()));
    }

    @GetMapping("/agents/{id}")
    public R<AppearanceView> agent(@PathVariable String id, @CurrentUser ActiveUser actor) {
        return R.ok(appearance.agent(actor.id(), id));
    }

    @PutMapping("/agents/{id}")
    public R<InventoryAppearance> updateAgent(@PathVariable String id, @RequestParam long generation,
                                               @RequestBody InventoryAppearance input, @CurrentUser ActiveUser actor) {
        return R.ok(appearance.updateAgent(actor.id(), id, generation, input));
    }

    @GetMapping("/credentials/{id}")
    public R<AppearanceView> credential(@PathVariable long id, @CurrentUser ActiveUser actor) {
        return R.ok(appearance.credential(actor.id(), id));
    }

    @PutMapping("/credentials/{id}")
    public R<InventoryAppearance> updateCredential(@PathVariable long id, @RequestBody InventoryAppearance input,
                                                    @CurrentUser ActiveUser actor) {
        return R.ok(appearance.updateCredential(actor.id(), id, input));
    }

    @GetMapping("/clusters/{id}")
    public R<AppearanceView> cluster(@PathVariable long id, @CurrentUser ActiveUser actor) {
        return R.ok(appearance.cluster(actor.id(), id));
    }

    @PutMapping("/clusters/{id}")
    public R<InventoryAppearance> updateCluster(@PathVariable long id, @RequestBody InventoryAppearance input,
                                                 @CurrentUser ActiveUser actor) {
        return R.ok(appearance.updateCluster(actor.id(), id, input));
    }
}

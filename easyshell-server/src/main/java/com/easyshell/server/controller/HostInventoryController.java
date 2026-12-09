package com.easyshell.server.controller;

import com.easyshell.server.common.result.R;
import com.easyshell.server.security.ActiveUser;
import com.easyshell.server.security.CurrentUser;
import com.easyshell.server.service.inventory.HostInventoryAssetService;
import com.easyshell.server.service.inventory.HostInventoryAssetService.Entry;
import com.easyshell.server.service.inventory.HostInventoryAssetService.EntryInput;
import com.easyshell.server.service.inventory.HostInventoryAssetService.FilterSource;
import com.easyshell.server.service.inventory.HostInventoryAssetService.Kind;
import com.easyshell.server.service.inventory.HostInventoryAssetService.Origin;
import com.easyshell.server.service.inventory.HostInventoryAssetService.Search;
import com.easyshell.server.service.inventory.HostInventoryService;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/hosts/{agentId}/inventory")
@PreAuthorize("hasRole('USER')")
@RequiredArgsConstructor
public class HostInventoryController {
    private final HostInventoryService inventory;
    private final HostInventoryAssetService assets;

    @PostMapping("/collect")
    public R<String> collect(@PathVariable String agentId, @CurrentUser ActiveUser actor) {
        return R.ok(inventory.collect(agentId, actor.id()));
    }

    @GetMapping("/snapshot")
    public R<HostInventoryService.View> snapshot(@PathVariable String agentId,
                                                 @RequestParam(required = false) String taskId,
                                                 @CurrentUser ActiveUser actor) {
        return R.ok(inventory.read(agentId, actor.id(), taskId));
    }

    @GetMapping("/entries")
    public R<HostInventoryAssetService.Page> entries(@PathVariable String agentId, @RequestParam long generation,
                                                      @RequestParam(required = false) String afterId,
                                                      @RequestParam(defaultValue = "100") int limit,
                                                      @RequestParam(required = false) String query,
                                                      @RequestParam(required = false) String name,
                                                      @RequestParam(required = false) String version,
                                                      @RequestParam(required = false) Kind kind,
                                                      @RequestParam(required = false) FilterSource source,
                                                      @CurrentUser ActiveUser actor) {
        return R.ok(assets.page(agentId, generation, actor.id(), afterId, limit, new Search(query, name, version, kind, source)));
    }

    @PostMapping("/entries")
    public R<Entry> create(@PathVariable String agentId, @RequestParam long generation,
                          @RequestBody EntryInput input, @CurrentUser ActiveUser actor) {
        return R.ok(assets.create(agentId, generation, actor.id(), Origin.HUMAN, input, null));
    }

    @PutMapping("/entries/{id}")
    public R<Entry> update(@PathVariable String agentId, @PathVariable String id, @RequestParam long generation,
                          @RequestParam long revision, @RequestBody EntryInput input, @CurrentUser ActiveUser actor) {
        return R.ok(assets.update(agentId, generation, actor.id(), Origin.HUMAN, id, revision, input, null));
    }

    @DeleteMapping("/entries/{id}")
    public R<Entry> delete(@PathVariable String agentId, @PathVariable String id, @RequestParam long generation,
                          @RequestParam long revision, @CurrentUser ActiveUser actor) {
        return R.ok(assets.delete(agentId, generation, actor.id(), Origin.HUMAN, id, revision, null));
    }

    @PostMapping("/entries/{id}/restore")
    public R<Entry> restore(@PathVariable String agentId, @PathVariable String id, @RequestParam long generation,
                           @RequestParam long revision, @CurrentUser ActiveUser actor) {
        return R.ok(assets.restore(agentId, generation, actor.id(), id, revision));
    }
}

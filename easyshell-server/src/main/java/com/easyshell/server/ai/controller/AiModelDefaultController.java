package com.easyshell.server.ai.controller;

import com.easyshell.server.ai.service.ProviderConnectionService;
import com.easyshell.server.common.result.R;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

/** Default chat/embedding ModelRefs. Stored separately from legacy provider/model keys. */
@RestController
@RequestMapping("/api/v1/ai/model-defaults")
@RequiredArgsConstructor
@PreAuthorize("hasRole('USER')")
public class AiModelDefaultController {
    private final ProviderConnectionService connections;
    private final com.easyshell.server.ai.config.AiConfigRefreshService refreshService;

    @GetMapping
    public R<ProviderConnectionService.ModelDefault> get() {
        return R.ok(connections.modelDefaults());
    }

    @PatchMapping
    public R<ProviderConnectionService.ModelDefault> patch(@RequestBody DefaultRequest request) {
        var defaults = connections.setModelDefaults(request.chat(), request.embedding());
        refreshService.invalidateAllCaches();
        return R.ok(defaults);
    }

    public record DefaultRequest(String chat, String embedding) { }
}

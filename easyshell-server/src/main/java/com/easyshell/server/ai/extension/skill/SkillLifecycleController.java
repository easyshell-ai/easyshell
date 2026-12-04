package com.easyshell.server.ai.extension.skill;

import com.easyshell.server.ai.extension.ExtensionService;
import com.easyshell.server.common.result.R;
import com.easyshell.server.security.LiteUserAccess;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@RequestMapping("/api/v1/ai/extensions/skills/{id}")
@PreAuthorize("hasRole('USER')")
public class SkillLifecycleController {
    private final ExtensionService registry;
    private final SkillLifecycleService lifecycle;
    private final LiteUserAccess users;

    public SkillLifecycleController(ExtensionService registry, SkillLifecycleService lifecycle, LiteUserAccess users) {
        this.registry = registry;
        this.lifecycle = lifecycle;
        this.users = users;
    }

    public record ManualUpdate(long expectedRevision, ExtensionService.SkillInput skill) { }
    public record ImportPreview(long expectedRevision, String url) { }
    public record ImportUpdate(String token) { }
    public record Rollback(long expectedRevision, long targetRevision) { }
    public record Status(long expectedRevision, boolean enabled) { }

    @GetMapping("/revisions")
    public R<List<ExtensionService.SkillRevision>> history(@PathVariable String id,
            @RequestParam(required = false) Long beforeRevision, Authentication auth) {
        return R.ok(registry.skillHistory(actor(auth), id, beforeRevision));
    }

    @GetMapping("/revisions/{revision}")
    public R<ExtensionService.SkillSnapshot> snapshot(@PathVariable String id, @PathVariable long revision,
            Authentication auth) {
        return R.ok(registry.skillSnapshot(actor(auth), id, revision));
    }

    @PostMapping("/revisions")
    public R<ExtensionService.Extension> update(@PathVariable String id, @RequestBody ManualUpdate input,
            Authentication auth) {
        return R.ok(registry.updateManualSkill(actor(auth), id, input.expectedRevision(), input.skill()));
    }

    @PostMapping("/revisions/import-preview")
    public R<SkillLifecycleService.UpdatePreview> preview(@PathVariable String id, @RequestBody ImportPreview input,
            Authentication auth) {
        return R.ok(lifecycle.previewUpdate(actor(auth), id, input.expectedRevision(), input.url()));
    }

    @PostMapping("/revisions/import")
    public R<ExtensionService.Extension> confirm(@PathVariable String id, @RequestBody ImportUpdate input,
            Authentication auth) {
        return R.ok(lifecycle.confirmUpdate(actor(auth), id, input.token()));
    }

    @PostMapping("/rollback")
    public R<ExtensionService.Extension> rollback(@PathVariable String id, @RequestBody Rollback input,
            Authentication auth) {
        return R.ok(registry.rollbackSkill(actor(auth), id, input.expectedRevision(), input.targetRevision()));
    }

    @PutMapping("/discovery")
    public R<Void> discovery(@PathVariable String id, @RequestBody Status input, Authentication auth) {
        registry.setSkillDiscovery(actor(auth), id, input.expectedRevision(), input.enabled());
        return R.ok();
    }

    @PutMapping("/publication")
    public R<Void> publication(@PathVariable String id, @RequestBody Status input, Authentication auth) {
        registry.setSkillPublished(actor(auth), id, input.expectedRevision(), input.enabled());
        return R.ok();
    }

    @DeleteMapping
    public R<Void> uninstall(@PathVariable String id, @RequestParam long expectedRevision, Authentication auth) {
        registry.uninstallSkill(actor(auth), id, expectedRevision);
        return R.ok();
    }

    private Long actor(Authentication auth) {
        return users.requireActive(auth).getId();
    }
}

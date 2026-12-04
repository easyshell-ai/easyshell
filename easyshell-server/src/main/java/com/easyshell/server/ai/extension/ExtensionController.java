package com.easyshell.server.ai.extension;

import com.easyshell.server.common.result.R;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.security.LiteUserAccess;
import com.easyshell.server.ai.extension.skill.SkillImportService;
import com.easyshell.server.ai.extension.skill.SkillCurationService;
import com.easyshell.server.ai.repository.AiSessionSummaryRepository;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.github.benmanes.caffeine.cache.Caffeine;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;
import java.time.Duration;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1/ai/extensions")
@PreAuthorize("hasRole('USER')")
public class ExtensionController {
    private final ExtensionService extensions;
    private final LiteUserAccess users;
    private final SkillImportService imports;
    private final SkillCurationService curation;
    private final AiSessionSummaryRepository memories;
    private final SensitiveDataFilter filter;
    private final com.github.benmanes.caffeine.cache.Cache<String, Prepared> previews = Caffeine.newBuilder()
            .maximumSize(64).expireAfterWrite(Duration.ofMinutes(10)).build();

    public ExtensionController(ExtensionService extensions, LiteUserAccess users, SkillImportService imports,
                               SkillCurationService curation, AiSessionSummaryRepository memories, SensitiveDataFilter filter) {
        this.extensions = extensions;
        this.users = users;
        this.imports = imports;
        this.curation = curation;
        this.memories = memories;
        this.filter = filter;
    }

    public record ImportRequest(String url, String selectedSkill) { }
    public record ImportPreview(String token, List<SkillImportService.CatalogEntry> choices, Map<String, Object> skill) { }
    public record ConfirmImport(String token) { }
    public record DraftRequest(Long memoryId) { }
    public record ToolGrant(String digest, boolean enabled) { }
    public record Lookup(String toolName, String requestId) { }
    private record Prepared(Long actor, SkillImportService.Snapshot snapshot, Map<String, Object> definition) { }

    @GetMapping
    public R<List<ExtensionService.Extension>> list(Authentication auth) {
        return R.ok(extensions.list(users.requireActive(auth).getId()));
    }

    @GetMapping("/capabilities")
    public R<Map<String, Boolean>> capabilities(Authentication auth) {
        Long id = users.requireActive(auth).getId();
        return R.ok(Map.of("manage", extensions.canManage(id)));
    }

    @PostMapping("/skills/preview")
    public R<ExtensionService.Extension> previewSkill(@RequestBody ExtensionService.SkillInput input, Authentication auth) {
        return R.ok(extensions.previewSkill(users.requireActive(auth).getId(), input));
    }

    @PostMapping("/skills")
    public R<ExtensionService.Extension> installSkill(@RequestBody ExtensionService.SkillInput input, Authentication auth) {
        return R.ok(extensions.installSkill(users.requireActive(auth).getId(), input));
    }

    @PostMapping("/skills/import-preview")
    public R<ImportPreview> importPreview(@RequestBody ImportRequest request, Authentication auth) {
        Long actor = users.requireActive(auth).getId();
        extensions.requireAdmin(actor);
        SkillImportService.Snapshot snapshot;
        try {
            snapshot = imports.preview(request.url(), request.selectedSkill());
        } catch (BusinessException failure) {
            if (!"SKILL_CATALOG_SELECTION_REQUIRED".equals(failure.getMessage())) throw failure;
            return R.ok(new ImportPreview(null, imports.listCatalog(request.url()), null));
        }
        var definition = Map.<String, Object>of("name", snapshot.name(), "description", snapshot.description(),
                "content", snapshot.body(), "files", new java.util.TreeMap<>(snapshot.files()), "source", snapshot.source(),
                "autoDiscover", snapshot.autoDiscover(), "version", snapshot.version() == null ? "" : snapshot.version());
        String token = UUID.randomUUID().toString();
        previews.put(token, new Prepared(actor, snapshot, definition));
        return R.ok(new ImportPreview(token, List.of(), definition));
    }

    @PostMapping("/skills/import")
    public R<ExtensionService.Extension> confirmImport(@RequestBody ConfirmImport request, Authentication auth) {
        Long actor = users.requireActive(auth).getId();
        extensions.requireAdmin(actor);
        Prepared prepared = request.token() == null ? null : previews.getIfPresent(request.token());
        if (prepared == null || !actor.equals(prepared.actor())) throw new BusinessException(410, "SKILL_PREVIEW_EXPIRED");
        var snapshot = prepared.snapshot();
        return R.ok(extensions.installSkillSnapshot(actor, snapshot.name(), snapshot.source(), snapshot.version(), prepared.definition()));
    }

    @PostMapping("/skills/draft")
    public R<ExtensionService.SkillInput> draft(@RequestBody DraftRequest request, Authentication auth) {
        Long actor = users.requireActive(auth).getId();
        extensions.requireAdmin(actor);
        if (request.memoryId() == null) throw new BusinessException(400, "MEMORY_ID_REQUIRED");
        var memory = memories.findByIdAndUserId(request.memoryId(), actor)
                .orElseThrow(() -> new BusinessException(404, "MEMORY_NOT_FOUND"));
        var draft = curation.curate("Summarize this experience into a reusable checklist. Use the source language.",
                filter.filter(memory.getSummary()));
        return R.ok(new ExtensionService.SkillInput(draft.name(), draft.description(), null, draft.body(), List.of(), null));
    }

    @PostMapping("/mcp")
    public R<ExtensionService.Extension> installMcp(@RequestBody ExtensionService.McpInput input, Authentication auth) {
        return R.ok(extensions.installMcp(users.requireActive(auth).getId(), input));
    }

    @PostMapping("/{id}/discover")
    public R<List<ExtensionService.McpTool>> discover(@PathVariable String id, Authentication auth) {
        return R.ok(extensions.discoverTools(users.requireActive(auth).getId(), id));
    }

    @GetMapping("/{id}/tools")
    public R<List<ExtensionService.McpTool>> tools(@PathVariable String id, Authentication auth) {
        return R.ok(extensions.listTools(users.requireActive(auth).getId(), id));
    }

    @PutMapping("/{id}/tools/{name}")
    public R<Void> grantTool(@PathVariable String id, @PathVariable String name, @RequestBody ToolGrant request,
                             Authentication auth) {
        extensions.grantTool(users.requireActive(auth).getId(), id, name, request.digest(), request.enabled());
        return R.ok();
    }

    @GetMapping("/{id}/activity")
    public R<List<ExtensionService.Activity>> activity(@PathVariable String id, Authentication auth) {
        return R.ok(extensions.activity(users.requireActive(auth).getId(), id));
    }

    @PostMapping("/{id}/lookup")
    public R<ExtensionService.Activity> lookup(@PathVariable String id, @RequestBody Lookup request, Authentication auth) {
        return R.ok(extensions.lookup(users.requireActive(auth).getId(), id, request.toolName(), request.requestId()));
    }

    @GetMapping("/{id}/lookup/{requestId}")
    public R<ExtensionService.Activity> recoverLookup(@PathVariable String id, @PathVariable String requestId,
            @RequestParam String toolName, Authentication auth) {
        return R.ok(extensions.recoverLookup(users.requireActive(auth).getId(), id, toolName, requestId));
    }

    @PatchMapping("/{id}")
    public R<Void> setEnabled(@PathVariable String id, @RequestBody Map<String, Boolean> request, Authentication auth) {
        extensions.setEnabled(users.requireActive(auth).getId(), id, Boolean.TRUE.equals(request.get("enabled")));
        return R.ok();
    }

    @PutMapping("/{id}/grants/{userId}")
    public R<Void> grant(@PathVariable String id, @PathVariable Long userId,
            @RequestBody Map<String, Boolean> request, Authentication auth) {
        extensions.assign(users.requireActive(auth).getId(), id, userId, Boolean.TRUE.equals(request.get("assigned")));
        return R.ok();
    }

    @PostMapping("/{id}/publish")
    public R<Void> publish(@PathVariable String id, Authentication auth) {
        extensions.publishSkill(users.requireActive(auth).getId(), id);
        return R.ok();
    }
}

package com.easyshell.server.ai.controller;

import com.easyshell.server.ai.model.vo.AiTestResult;
import com.easyshell.server.ai.service.AiCallAdmission;
import com.easyshell.server.ai.service.ChatModelFactory;
import com.easyshell.server.ai.service.ProviderConnectionService;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.common.result.R;
import com.easyshell.server.repository.SystemConfigRepository;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

/** Additional provider connections and their model catalog. Credentials never leave the server. */
@RestController
@RequestMapping("/api/v1/ai/providers")
@RequiredArgsConstructor
@PreAuthorize("hasRole('USER')")
public class AiProviderController {
    private final ProviderConnectionService connections;
    private final ChatModelFactory chatModelFactory;
    private final SystemConfigRepository systemConfigRepository;
    private final com.easyshell.server.ai.config.AiConfigRefreshService refreshService;

    @GetMapping
    public R<List<ProviderConnectionService.ConnectionView>> list(
            @RequestParam(defaultValue = "false") boolean includeArchived) {
        return R.ok(connections.list(includeArchived));
    }

    @GetMapping("/catalog")
    public R<List<ProviderConnectionService.ConnectionCatalog>> catalog() {
        return R.ok(connections.catalog());
    }

    @GetMapping("/chat-catalog")
    public R<ProviderConnectionService.ChatCatalog> chatCatalog() {
        return R.ok(connections.chatCatalog());
    }

    @GetMapping("/{id}")
    public R<ProviderConnectionService.ConnectionCatalog> get(@PathVariable String id) {
        var view = connections.list(true).stream().filter(item -> item.id().equals(id)).findFirst()
                .orElseThrow(() -> new BusinessException(404, "模型连接不存在"));
        return R.ok(new ProviderConnectionService.ConnectionCatalog(view, connections.models(id, true)));
    }

    @PostMapping
    public R<ProviderConnectionService.ConnectionView> create(@RequestBody ProviderConnectionService.CreateConnection request,
                                                              Authentication auth) {
        var created = connections.create(request, userId(auth));
        refreshService.invalidateAllCaches();
        return R.ok(created);
    }

    @PatchMapping("/{id}")
    public R<ProviderConnectionService.ConnectionView> update(@PathVariable String id,
                                                              @RequestBody ProviderConnectionService.UpdateConnection request) {
        var updated = connections.update(id, request);
        refreshService.invalidateAllCaches();
        return R.ok(updated);
    }

    @DeleteMapping("/{id}")
    public R<Void> archive(@PathVariable String id, @RequestParam long revision) {
        connections.archive(id, revision);
        refreshService.invalidateAllCaches();
        return R.ok();
    }

    @PostMapping("/{id}/sync-models")
    public R<List<ProviderConnectionService.ModelView>> sync(@PathVariable String id, Authentication auth) {
        var models = connections.syncModels(id, userId(auth));
        refreshService.invalidateAllCaches();
        return R.ok(models);
    }

    @GetMapping("/{id}/models")
    public R<List<ProviderConnectionService.ModelView>> models(@PathVariable String id,
                                                               @RequestParam(defaultValue = "true") boolean includeDisabled) {
        return R.ok(connections.models(id, includeDisabled));
    }

    @PatchMapping("/{id}/models/{modelRecordId}")
    public R<ProviderConnectionService.ModelView> patchModel(@PathVariable String id,
                                                             @PathVariable long modelRecordId,
                                                             @RequestBody ProviderConnectionService.PatchModel request) {
        var model = connections.patchModel(id, modelRecordId, request);
        refreshService.invalidateAllCaches();
        return R.ok(model);
    }

    @DeleteMapping("/{id}/models/{modelRecordId}")
    public R<Void> deleteModel(@PathVariable String id, @PathVariable long modelRecordId) {
        connections.deleteModel(id, modelRecordId);
        refreshService.invalidateAllCaches();
        return R.ok();
    }

    @PostMapping("/import-legacy")
    public R<List<ProviderConnectionService.ConnectionView>> importLegacy(Authentication auth) {
        var imported = connections.importLegacy(userId(auth));
        refreshService.invalidateAllCaches();
        return R.ok(imported);
    }

    @PostMapping("/preview")
    public R<List<Map<String, Object>>> preview(@Valid @RequestBody PreviewRequest request) {
        return R.ok(connections.preview(request.protocol(), request.baseUrl(), request.apiKey()));
    }

    @PostMapping("/{id}/test")
    public R<AiTestResult> test(@PathVariable String id,
                                @RequestParam(required = false) String model) {
        long start = System.currentTimeMillis();
        try {
            new AiCallAdmission(systemConfigRepository).requireEnabled();
            String selected = model;
            if (selected == null || selected.isBlank()) {
                selected = connections.models(id, true).stream().findFirst()
                        .map(ProviderConnectionService.ModelView::modelId).orElse(null);
            }
            if (selected == null || selected.isBlank()) throw new BusinessException(409, "该连接没有模型，请先同步");
            var resolved = chatModelFactory.getChatModel(id, selected);
            String content = new AiCallAdmission(systemConfigRepository).guard(resolved)
                    .call(new Prompt("Say hello in one short sentence."))
                    .getResult().getOutput().getText();
            return R.ok(AiTestResult.builder().success(true).message("连接成功")
                    .responseTimeMs(System.currentTimeMillis() - start).modelInfo(content).build());
        } catch (Exception failure) {
            return R.ok(AiTestResult.builder().success(false)
                    .message("连接失败: " + safe(failure.getMessage()))
                    .responseTimeMs(System.currentTimeMillis() - start).build());
        }
    }

    private String safe(String message) {
        if (message == null || message.isBlank()) return "未知错误";
        return message.length() <= 300 ? message : message.substring(0, 300);
    }

    private Long userId(Authentication auth) { return (Long) auth.getPrincipal(); }

    public record PreviewRequest(String protocol, String baseUrl, String apiKey) { }
}

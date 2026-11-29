package com.easyshell.server.controller;

import com.easyshell.server.security.ActiveUser;
import com.easyshell.server.security.CurrentUser;
import com.easyshell.server.security.ScriptAccess;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.common.result.R;
import com.easyshell.server.common.utils.ScriptParameterUtils;
import com.easyshell.server.model.dto.ScriptRequest;
import com.easyshell.server.model.entity.Script;
import com.easyshell.server.model.vo.ScriptSummaryVO;
import com.easyshell.server.service.AuditLogService;
import com.easyshell.server.service.ScriptService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;
import java.util.Set;

@RestController
@RequestMapping("/api/v1/script")
@RequiredArgsConstructor
public class ScriptController {

    private final ScriptService scriptService;
    private final com.easyshell.server.repository.ScriptRepository scriptRepository;
    private final AuditLogService auditLogService;
    private final ScriptAccess scriptAccess;

    @PostMapping
    @org.springframework.transaction.annotation.Transactional
    public R<Script> create(@Valid @RequestBody ScriptRequest request, @CurrentUser ActiveUser actor,
                            HttpServletRequest httpRequest) {
        Long userId = actor.id();
        Script script = scriptService.create(request, userId);
        auditLogService.logSync(userId, actor.username(), "CREATE_SCRIPT", "script",
                String.valueOf(script.getId()), request.getName(), httpRequest.getRemoteAddr(), "success");
        return R.ok(script);
    }

    @PutMapping("/{id}")
    @org.springframework.transaction.annotation.Transactional
    public R<Script> update(@PathVariable Long id, @Valid @RequestBody ScriptRequest request,
                            @CurrentUser ActiveUser actor, HttpServletRequest httpRequest) {
        Long userId = actor.id();
        scriptService.findById(id)
                .orElseThrow(() -> new BusinessException(404, "Script not found"));
        Script script = scriptService.update(id, request);
        auditLogService.logSync(userId, actor.username(), "UPDATE_SCRIPT", "script",
                String.valueOf(id), request.getName(), httpRequest.getRemoteAddr(), "success");
        return R.ok(script);
    }

    @DeleteMapping("/{id}")
    @org.springframework.transaction.annotation.Transactional
    public R<Void> delete(@PathVariable Long id, @CurrentUser ActiveUser actor,
                          HttpServletRequest httpRequest) {
        Long userId = actor.id();
        scriptService.findById(id)
                .orElseThrow(() -> new BusinessException(404, "Script not found"));
        scriptService.delete(id);
        auditLogService.logSync(userId, actor.username(), "DELETE_SCRIPT", "script",
                String.valueOf(id), null, httpRequest.getRemoteAddr(), "success");
        return R.ok();
    }

    @GetMapping("/{id}")
    public R<Script> detail(@PathVariable Long id, @CurrentUser ActiveUser actor) {
        Long userId = actor.id();
        return R.ok(scriptAccess.requireRead(userId, id));
    }

    @GetMapping("/list")
    public R<List<ScriptSummaryVO>> list(@CurrentUser ActiveUser actor) {
        return R.ok(scriptRepository.findAllSummaries());
    }

    @GetMapping("/templates")
    public R<List<ScriptSummaryVO>> templates(@CurrentUser ActiveUser actor) {
        return R.ok(scriptRepository.findTemplateSummaries());
    }

    @GetMapping("/user-scripts")
    public R<List<ScriptSummaryVO>> userScripts(@CurrentUser ActiveUser actor) {
        return R.ok(scriptRepository.findUserSummaries());
    }

    @PostMapping("/parse-parameters")
    public R<Set<String>> parseParameters(@RequestBody Map<String, String> body) {
        String content = body.get("content");
        if (content == null || content.isBlank()) {
            return R.ok(Set.of());
        }
        return R.ok(ScriptParameterUtils.extractParameters(content));
    }

    @GetMapping("/{id}/parameters")
    public R<Set<String>> getScriptParameters(@PathVariable Long id, @CurrentUser ActiveUser actor) {
        Long userId = actor.id();
        return R.ok(ScriptParameterUtils.extractParameters(scriptAccess.requireRead(userId, id).getContent()));
    }

}

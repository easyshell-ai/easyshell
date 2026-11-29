package com.easyshell.server.ai.controller;

import com.easyshell.server.ai.service.ProjectKnowledgeService;
import com.easyshell.server.common.result.R;
import com.easyshell.server.security.LiteUserAccess;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@RequestMapping("/api/v1/ai/knowledge")
@PreAuthorize("hasRole('USER')")
public class ProjectKnowledgeController {
    private final ProjectKnowledgeService knowledge;
    private final LiteUserAccess users;

    public ProjectKnowledgeController(ProjectKnowledgeService knowledge, LiteUserAccess users) {
        this.knowledge = knowledge;
        this.users = users;
    }

    @GetMapping
    public R<List<ProjectKnowledgeService.KnowledgeView>> list(
            @RequestParam(value = "workspaceClusterId", defaultValue = "0") long workspaceClusterId) {
        return R.ok(knowledge.list(workspaceClusterId));
    }

    @PostMapping
    public R<ProjectKnowledgeService.KnowledgeView> create(
            @RequestBody ProjectKnowledgeService.CreateRequest request, Authentication auth) {
        return R.ok(knowledge.create(request, users.requireActive(auth).getId()));
    }

    @PatchMapping("/{id}")
    public R<ProjectKnowledgeService.KnowledgeView> update(@PathVariable String id,
            @RequestBody ProjectKnowledgeService.UpdateRequest request, Authentication auth) {
        return R.ok(knowledge.update(id, request, users.requireActive(auth).getId()));
    }

    @DeleteMapping("/{id}")
    public R<Void> delete(@PathVariable String id,
            @RequestParam(value = "expectedVersion", defaultValue = "0") long expectedVersion) {
        knowledge.delete(id, expectedVersion);
        return R.ok();
    }

    @GetMapping("/session/{sessionId}")
    public R<List<ProjectKnowledgeService.KnowledgeView>> pins(@PathVariable String sessionId,
            Authentication auth) {
        return R.ok(knowledge.pins(sessionId, users.requireActive(auth).getId()));
    }

    /** Cluster-wide when the session is bound to a cluster, otherwise this session's own entries. */
    @GetMapping("/session/{sessionId}/entries")
    public R<List<ProjectKnowledgeService.KnowledgeView>> entries(@PathVariable String sessionId,
            Authentication auth) {
        return R.ok(knowledge.listForSession(sessionId, users.requireActive(auth).getId()));
    }

    @GetMapping("/session/{sessionId}/sources")
    public R<List<ProjectKnowledgeService.SourceView>> sources(@PathVariable String sessionId,
            Authentication auth) {
        return R.ok(knowledge.sources(sessionId, users.requireActive(auth).getId()));
    }

    @PostMapping("/session/{sessionId}/sources")
    public R<ProjectKnowledgeService.SourceView> addSource(@PathVariable String sessionId,
            @RequestBody ProjectKnowledgeService.SourceRequest request, Authentication auth) {
        return R.ok(knowledge.addSource(sessionId, request, users.requireActive(auth).getId()));
    }

    @DeleteMapping("/session/{sessionId}/sources/{sourceId}")
    public R<Void> deleteSource(@PathVariable String sessionId, @PathVariable String sourceId,
            Authentication auth) {
        knowledge.deleteSource(sessionId, sourceId, users.requireActive(auth).getId());
        return R.ok();
    }

    @PostMapping("/session/{sessionId}/pins")
    public R<Void> pin(@PathVariable String sessionId,
            @RequestBody ProjectKnowledgeService.PinRequest request, Authentication auth) {
        knowledge.pin(sessionId, request.knowledgeId(), users.requireActive(auth).getId());
        return R.ok();
    }

    @DeleteMapping("/session/{sessionId}/pins/{knowledgeId}")
    public R<Void> unpin(@PathVariable String sessionId, @PathVariable String knowledgeId,
            Authentication auth) {
        knowledge.unpin(sessionId, knowledgeId, users.requireActive(auth).getId());
        return R.ok();
    }
}

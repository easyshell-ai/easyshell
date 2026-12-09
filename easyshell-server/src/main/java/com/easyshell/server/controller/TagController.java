package com.easyshell.server.controller;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.common.result.R;
import com.easyshell.server.model.dto.TagRequest;
import com.easyshell.server.model.vo.TagVO;
import com.easyshell.server.service.AuditLogService;
import com.easyshell.server.service.TagService;
import com.easyshell.server.service.HostAclService;
import com.easyshell.server.security.ActiveUser;
import com.easyshell.server.security.CurrentUser;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@RequestMapping("/api/v1/tag")
@RequiredArgsConstructor
public class TagController {

    private final TagService tagService;
    private final AuditLogService auditLogService;
    private final HostAclService hostAclService;
    @org.springframework.beans.factory.annotation.Autowired
    private com.easyshell.server.service.TagManagementAccess tagManagement;

    @PostMapping
    public R<TagVO> create(@Valid @RequestBody TagRequest request, @CurrentUser ActiveUser actor,
                           HttpServletRequest httpRequest) {
        Long userId = actor.id();
        TagVO tag = tagService.create(request);
        auditLogService.log(userId, actor.username(), "CREATE_TAG", "tag",
                String.valueOf(tag.getId()), request.getName(), httpRequest.getRemoteAddr(), "success");
        return R.ok(tag);
    }

    @PutMapping("/{id}")
    @org.springframework.transaction.annotation.Transactional
    public R<TagVO> update(@PathVariable Long id, @Valid @RequestBody TagRequest request,
                           @CurrentUser ActiveUser actor, HttpServletRequest httpRequest) {
        Long actorId=actor.id();
        if (tagManagement==null) throw new BusinessException(503,"Tag authorization unavailable");
        tagManagement.requireManage(actorId,id);
        TagVO tag=tagService.update(id,request);
        auditLogService.logSync(actorId,actor.username(),"UPDATE_TAG","tag",String.valueOf(id),
                request.getName(),httpRequest.getRemoteAddr(),"success");
        return R.ok(tag);
    }

    @DeleteMapping("/{id}")
    @org.springframework.transaction.annotation.Transactional
    public R<Void> delete(@PathVariable Long id, @CurrentUser ActiveUser actor, HttpServletRequest httpRequest) {
        Long actorId=actor.id();
        if (tagManagement==null) throw new BusinessException(503,"Tag authorization unavailable");
        tagManagement.requireManage(actorId,id);
        tagService.delete(id);
        auditLogService.logSync(actorId,actor.username(),"DELETE_TAG","tag",String.valueOf(id),
                null,httpRequest.getRemoteAddr(),"success");
        return R.ok();
    }

    @GetMapping("/list")
    public R<List<TagVO>> list() {
        return R.ok(tagService.findAll());
    }

    @PostMapping("/{tagId}/agent/{agentId}")
    public R<Void> addTagToAgent(@PathVariable Long tagId, @PathVariable String agentId,
                                 @RequestParam(name = "expectedName", required = false) String expectedName,
                                 @CurrentUser ActiveUser actor, HttpServletRequest httpRequest) {
        Long userId = actor.id();
        requireView(userId, agentId);
        tagService.addTagToAgent(tagId, agentId, expectedName);
        auditLogService.log(userId, actor.username(), "ADD_AGENT_TAG", "tag",
                String.valueOf(tagId), agentId, httpRequest.getRemoteAddr(), "success");
        return R.ok();
    }

    @DeleteMapping("/{tagId}/agent/{agentId}")
    public R<Void> removeTagFromAgent(@PathVariable Long tagId, @PathVariable String agentId,
                                      @CurrentUser ActiveUser actor, HttpServletRequest httpRequest) {
        Long userId = actor.id();
        requireView(userId, agentId);
        tagService.removeTagFromAgent(tagId, agentId);
        auditLogService.log(userId, actor.username(), "REMOVE_AGENT_TAG", "tag",
                String.valueOf(tagId), agentId, httpRequest.getRemoteAddr(), "success");
        return R.ok();
    }

    @GetMapping("/agent/{agentId}")
    public R<List<TagVO>> getAgentTags(@PathVariable String agentId, @CurrentUser ActiveUser actor) {
        requireView(actor.id(), agentId);
        return R.ok(tagService.getAgentTags(agentId));
    }

    private void requireView(Long userId, String agentId) {
        if (!hostAclService.canAccess(userId, agentId)) {
            throw new BusinessException(403, "Access denied");
        }
    }
}

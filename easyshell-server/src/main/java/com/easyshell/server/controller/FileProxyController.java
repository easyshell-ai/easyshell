package com.easyshell.server.controller;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.common.result.R;
import com.easyshell.server.model.dto.FileRenameRequest;
import com.easyshell.server.model.vo.FileInfoVO;
import com.easyshell.server.service.AuditLogService;
import com.easyshell.server.service.FileProxyService;
import com.easyshell.server.service.HostAclService;
import com.easyshell.server.security.ActiveUser;
import com.easyshell.server.security.CurrentUser;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

import java.util.List;

/**
 * File management on managed hosts. Restricted to administrators: these operations act on the
 * whole host filesystem, not on user-owned resources.
 */
@Slf4j
@RestController
@RequestMapping("/api/v1/agents/{agentId}/files")
@RequiredArgsConstructor
public class FileProxyController {

    private final FileProxyService fileProxyService;
    private final AuditLogService auditLogService;
    private final HostAclService hostAclService;

    @GetMapping
    @PreAuthorize("hasRole('USER')")
    public R<List<FileInfoVO>> listFiles(
            @PathVariable String agentId,
            @RequestParam(defaultValue = "/") String path,
            @CurrentUser ActiveUser actor, HttpServletRequest httpRequest) {
        Long userId = requireAccess(actor, agentId);
        List<FileInfoVO> files = fileProxyService.listFiles(agentId, path);
        auditLogService.log(userId, actor.username(), "FILE_LIST", "FILE",
                agentId, path, httpRequest.getRemoteAddr(), "success");
        return R.ok(files);
    }

    @GetMapping("/download")
    @PreAuthorize("hasRole('USER')")
    public ResponseEntity<StreamingResponseBody> downloadFile(
            @PathVariable String agentId,
            @RequestParam String path,
            @CurrentUser ActiveUser actor, HttpServletRequest httpRequest) {
        Long userId = requireAccess(actor, agentId);
        long generation = requireGeneration(userId, agentId);
        try {
            ResponseEntity<StreamingResponseBody> response = fileProxyService.downloadFile(agentId, path);
            StreamingResponseBody body = response.getBody();
            if (body == null) return response;
            return new ResponseEntity<>(output -> {
                try {
                    if (!hostAclService.allowedForGeneration(userId, agentId, generation, HostAclService.Permission.TERMINAL)) {
                        throw new BusinessException(403, "Access denied");
                    }
                } catch (RuntimeException ex) {
                    throw new BusinessException(403, "Access denied");
                }
                try {
                    body.writeTo(output);
                    auditLogService.log(userId, actor.username(), "FILE_DOWNLOAD", "FILE",
                            agentId, path, httpRequest.getRemoteAddr(), "success");
                } catch (Exception ex) {
                    auditLogService.log(userId, actor.username(), "FILE_DOWNLOAD", "FILE",
                            agentId, path, httpRequest.getRemoteAddr(), "failure");
                    throw ex;
                }
            }, response.getHeaders(), response.getStatusCode());
        } catch (Exception e) {
            auditLogService.log(userId, actor.username(), "FILE_DOWNLOAD", "FILE",
                    agentId, path, httpRequest.getRemoteAddr(), "failure");
            throw e;
        }
    }

    @PostMapping("/upload")
    @PreAuthorize("hasRole('USER')")
    public R<Void> uploadFile(
            @PathVariable String agentId,
            @RequestParam String path,
            @RequestParam("file") MultipartFile file,
            @CurrentUser ActiveUser actor, HttpServletRequest httpRequest) {
        Long userId = requireAccess(actor, agentId);
        try {
            fileProxyService.uploadFile(agentId, path, file);
        } catch (Exception e) {
            auditLogService.log(userId, actor.username(), "FILE_UPLOAD", "FILE",
                    agentId, path + "/" + file.getOriginalFilename(), httpRequest.getRemoteAddr(), "failure");
            throw e;
        }
        auditLogService.log(userId, actor.username(), "FILE_UPLOAD", "FILE",
                agentId, path + "/" + file.getOriginalFilename(), httpRequest.getRemoteAddr(), "success");
        return R.ok();
    }

    @PostMapping("/mkdir")
    @PreAuthorize("hasRole('USER')")
    public R<Void> mkdir(
            @PathVariable String agentId,
            @RequestParam String path,
            @CurrentUser ActiveUser actor, HttpServletRequest httpRequest) {
        Long userId = requireAccess(actor, agentId);
        try {
            fileProxyService.mkdir(agentId, path);
        } catch (Exception e) {
            auditLogService.log(userId, actor.username(), "FILE_MKDIR", "FILE",
                    agentId, path, httpRequest.getRemoteAddr(), "failure");
            throw e;
        }
        auditLogService.log(userId, actor.username(), "FILE_MKDIR", "FILE",
                agentId, path, httpRequest.getRemoteAddr(), "success");
        return R.ok();
    }

    @DeleteMapping
    @PreAuthorize("hasRole('USER')")
    public R<Void> deleteFile(
            @PathVariable String agentId,
            @RequestParam String path,
            @CurrentUser ActiveUser actor, HttpServletRequest httpRequest) {
        Long userId = requireAccess(actor, agentId);
        try {
            fileProxyService.delete(agentId, path);
        } catch (Exception e) {
            auditLogService.log(userId, actor.username(), "FILE_DELETE", "FILE",
                    agentId, path, httpRequest.getRemoteAddr(), "failure");
            throw e;
        }
        auditLogService.log(userId, actor.username(), "FILE_DELETE", "FILE",
                agentId, path, httpRequest.getRemoteAddr(), "success");
        return R.ok();
    }

    @PutMapping("/rename")
    @PreAuthorize("hasRole('USER')")
    public R<Void> rename(
            @PathVariable String agentId,
            @Valid @RequestBody FileRenameRequest renameRequest,
            @CurrentUser ActiveUser actor, HttpServletRequest httpRequest) {
        Long userId = requireAccess(actor, agentId);
        try {
            fileProxyService.rename(agentId, renameRequest.getOldPath(), renameRequest.getNewPath());
        } catch (Exception e) {
            auditLogService.log(userId, actor.username(), "FILE_RENAME", "FILE",
                    agentId, renameRequest.getOldPath() + " → " + renameRequest.getNewPath(),
                    httpRequest.getRemoteAddr(), "failure");
            throw e;
        }
        auditLogService.log(userId, actor.username(), "FILE_RENAME", "FILE",
                agentId, renameRequest.getOldPath() + " → " + renameRequest.getNewPath(),
                httpRequest.getRemoteAddr(), "success");
        return R.ok();
    }

    private Long requireAccess(ActiveUser actor, String agentId) {
        requireGeneration(actor.id(), agentId);
        return actor.id();
    }

    private long requireGeneration(Long userId, String agentId) {
        try {
            return hostAclService.authorizedGeneration(userId, agentId, HostAclService.Permission.TERMINAL)
                    .orElseThrow(() -> new BusinessException(403, "Access denied"));
        } catch (RuntimeException ex) {
            throw new BusinessException(403, "Access denied");
        }
    }
}

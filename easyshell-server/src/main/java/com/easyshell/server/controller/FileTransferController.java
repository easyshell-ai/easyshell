package com.easyshell.server.controller;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.common.result.R;
import com.easyshell.server.model.dto.FileTransferRequest;
import com.easyshell.server.model.vo.FileTransferResultVO;
import com.easyshell.server.security.ActiveUser;
import com.easyshell.server.security.CurrentUser;
import com.easyshell.server.service.AuditLogService;
import com.easyshell.server.service.FileTransferService;
import com.easyshell.server.service.HostAclService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Cross-host file transfer. One request carries exactly one file. */
@Slf4j
@RestController
@RequestMapping("/api/v1/files")
@RequiredArgsConstructor
public class FileTransferController {

    private final FileTransferService fileTransferService;
    private final AuditLogService auditLogService;
    private final HostAclService hostAclService;

    @PostMapping("/transfer")
    @PreAuthorize("hasRole('USER')")
    public R<FileTransferResultVO> transfer(
            @Valid @RequestBody FileTransferRequest request,
            @CurrentUser ActiveUser actor,
            HttpServletRequest httpRequest) {
        requireGeneration(actor.id(), request.getSourceAgentId());
        requireGeneration(actor.id(), request.getTargetAgentId());

        String detail = request.getSourcePath() + " -> "
                + request.getTargetAgentId() + ":" + request.getTargetPath();
        try {
            FileTransferResultVO result = fileTransferService.transfer(request);
            auditLogService.log(actor.id(), actor.username(), "FILE_TRANSFER", "FILE",
                    request.getSourceAgentId(), detail, httpRequest.getRemoteAddr(), "success");
            return R.ok(result);
        } catch (Exception failure) {
            auditLogService.log(actor.id(), actor.username(), "FILE_TRANSFER", "FILE",
                    request.getSourceAgentId(), detail, httpRequest.getRemoteAddr(), "failure");
            throw failure;
        }
    }

    private long requireGeneration(Long userId, String agentId) {
        try {
            return hostAclService.activeGeneration(userId, agentId)
                    .orElseThrow(() -> new BusinessException(403, "Access denied"));
        } catch (RuntimeException failure) {
            throw new BusinessException(403, "Access denied");
        }
    }
}

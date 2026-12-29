package com.easyshell.server.service;

import com.easyshell.server.model.entity.AuditResult;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** Commits login rejections synchronously, independently of credential validation. */
@Service
@RequiredArgsConstructor
public class LoginFailureAudit {
    private final AuditLogService audit;

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void record(String sourceIp, String reason) {
        // Untrusted usernames and credentials are deliberately excluded from failure records.
        audit.logSync(null, null, "LOGIN", "USER", null, reason, sourceIp, AuditResult.FAILED);
    }
}

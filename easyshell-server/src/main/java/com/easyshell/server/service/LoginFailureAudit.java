package com.easyshell.server.service;

import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** Persists failed attempts even when the surrounding login transaction rolls back. */
@Service
@RequiredArgsConstructor
public class LoginFailureAudit {
    private final AuditLogService audit;

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void record(String sourceIp, String reason) {
        // Untrusted usernames and credentials are deliberately excluded from failure records.
        audit.logSync(null, null, "LOGIN", "USER", null, reason, sourceIp, "FAILURE");
    }
}

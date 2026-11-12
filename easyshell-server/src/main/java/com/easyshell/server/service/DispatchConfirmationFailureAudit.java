package com.easyshell.server.service;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** Rejected attempts must remain visible even when the business transaction rolls back. */
@Service
public class DispatchConfirmationFailureAudit {
    private final AuditLogService audit;
    public DispatchConfirmationFailureAudit(AuditLogService audit) { this.audit = audit; }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void record(Long actor, String username, String taskId, String action, int code) {
        audit.logSync(actor, username, action, "task", taskId, "reasonCode=" + code, null, "failure");
    }
}

package com.easyshell.server.model.vo;

import java.time.Instant;
import java.util.List;

public record HostProvisionAttemptVO(String id,long credentialId,long initiatedBy,String actorName,String operation,
                                     long targetRevision,String status,String summary,String finalizeState,
                                     int finalizeAttempts,String finalizeError,Instant createdAt,Instant updatedAt,
                                     Instant deadlineAt,Instant finishedAt,boolean auditPending,List<StageEvent> stages) {
    public record StageEvent(Instant at,String code){}
}

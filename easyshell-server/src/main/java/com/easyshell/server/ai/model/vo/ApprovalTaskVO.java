package com.easyshell.server.ai.model.vo;

import com.easyshell.server.ai.service.ChatTimestamps;
import com.easyshell.server.model.vo.TaskDetailVO.Confirmation;
import com.easyshell.server.repository.TaskRepository.InboxTask;

/** An inbox row carries review evidence only, never dispatch authority. */
public record ApprovalTaskVO(String id, String name, Long createdBy, String createdAt, String source,
                             String approvalStatus, String riskLevel, String scriptContent, Confirmation confirmation) {
    public static ApprovalTaskVO from(InboxTask task, Confirmation confirmation) {
        if (confirmation != null && !confirmation.matches(task.createdBy(), task.source(), task.riskLevel(), task.provenanceJson())) {
            confirmation = null;
        }
        String script = confirmation == null ? null : confirmation.scriptPreview();
        return new ApprovalTaskVO(task.id(), task.name(), task.createdBy(), ChatTimestamps.toOffsetIso(task.createdAt()),
                task.source(), task.approvalStatus(), task.riskLevel(), script,
                "pending".equals(task.approvalStatus()) ? confirmation : null);
    }
}

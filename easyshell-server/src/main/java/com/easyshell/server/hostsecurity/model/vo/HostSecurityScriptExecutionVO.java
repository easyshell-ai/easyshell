package com.easyshell.server.hostsecurity.model.vo;

import com.easyshell.server.model.vo.TaskDetailVO;

/**
 * Execute response always returns the attempt plus the existing personal confirmation, when
 * the script required one. Confirmation approval stays on the existing task/confirmation API.
 */
public record HostSecurityScriptExecutionVO(
        HostSecurityScriptAttemptVO attempt,
        TaskDetailVO.Confirmation confirmation) {
}

package com.easyshell.server.ai.security;

import com.easyshell.server.common.exception.BusinessException;

/**
 * Deterministic chat admission rejection raised before any session mutation, lease or dispatch.
 * Submission may release its idempotency claim and surface this error; arbitrary startup failures
 * stay UNKNOWN because they may already have taken effect.
 */
public class ChatAdmissionRejection extends BusinessException {
    public ChatAdmissionRejection(int code, String message) {
        super(code, "CHAT_ADMISSION_REJECTED", message);
    }
}

package com.easyshell.server.ai.service;

import com.easyshell.server.ai.model.entity.AiScheduledTask;
import com.easyshell.server.common.exception.BusinessException;

import java.time.Instant;
import java.util.UUID;

import static cn.hutool.crypto.digest.DigestUtil.sha256Hex;

/** Timers identify a plan instant; manual runs identify a caller's intent independently of time. */
public final class SecurityScanPlanKey {
    private SecurityScanPlanKey() {
    }

    static String manual(long taskId, long actor, int version, String requestKey) {
        if (requestKey == null) requestKey = UUID.randomUUID().toString();
        if (!requestKey.matches("[!-~]{1,128}")) throw new BusinessException(400, "SCHEDULE_RUN_KEY_INVALID");

        // Both occurrence and scan admission keys are limited to 96 characters. Never persist the raw key.
        String scoped = taskId + ":" + actor + ":" + requestKey;
        return "security-manual:" + sha256Hex(scoped) + ":v" + version;
    }

    static String scheduled(AiScheduledTask task, Instant scheduledFor, int definitionVersion) {
        return "security:" + task.getId() + ":" + scheduledFor.getEpochSecond()
                + ":v" + definitionVersion;
    }

    public static int definitionVersion(AiScheduledTask task) {
        return task.getDefinitionVersion() == null || task.getDefinitionVersion() < 1
                ? 1 : task.getDefinitionVersion();
    }

}

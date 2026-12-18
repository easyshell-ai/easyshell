package com.easyshell.server.ai.service;

import com.easyshell.server.ai.model.entity.AiScheduledTask;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.common.utils.ScriptParameterUtils;
import com.fasterxml.jackson.annotation.JsonInclude;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Objects;

/** Immutable definition evidence for an ordinary occurrence, never a dispatch or approval grant. */
public record ScheduledScriptIntent(long actor, int version, boolean manual, String digest,
                                    String interpreter, int timeoutSeconds, ScheduledScriptCron.Snapshot calendar,
                                    @JsonInclude(JsonInclude.Include.NON_NULL) ScheduleTrigger trigger) {
    private static final String SHELL = "shell";
    private static final int TIMEOUT_SECONDS = 120;

    public ScheduledScriptIntent(long actor, int version, boolean manual, String digest,
                                 String interpreter, int timeoutSeconds) {
        this(actor, version, manual, digest, interpreter, timeoutSeconds, null, null);
    }

    ScheduledScriptIntent withSchedule(ScheduledScriptCron.Snapshot snapshot, ScheduleTrigger source) {
        if (manual != source.manual()) throw new IllegalArgumentException("Schedule trigger mismatch");
        return new ScheduledScriptIntent(actor, version, manual, digest, interpreter, timeoutSeconds, snapshot, source);
    }

    public static ScheduledScriptIntent of(AiScheduledTask task, boolean manual, String resolved) {
        if (!eligible(task, manual) || resolved == null || resolved.isBlank()
                || !resolved.equals(script(task)) || hasParameters(resolved)) {
            throw new BusinessException(409, "SCHEDULE_DEFINITION_CHANGED");
        }
        return new ScheduledScriptIntent(task.executionActor(), task.getDefinitionVersion(), manual,
                sha256(resolved), SHELL, TIMEOUT_SECONDS);
    }

    public static String script(AiScheduledTask task) {
        if (task == null || task.isSecurityScan() || task.getTaskType() == null) return null;
        String configured = task.getScriptTemplate();
        return configured == null || configured.isBlank()
                ? AiSchedulerService.getBuiltInTemplate(task.getTaskType()) : configured;
    }

    public static boolean hasParameters(String script) {
        return !ScriptParameterUtils.extractParameters(script).isEmpty();
    }

    public boolean matches(AiScheduledTask task) {
        if (!eligible(task, manual) || !Objects.equals(task.executionActor(), actor)
                || trigger != null && (trigger.manual() != manual
                    || manual && !Objects.equals(trigger.requestedBy(), task.getCreatedBy()))
                || !Objects.equals(task.getDefinitionVersion(), version)
                || !SHELL.equals(interpreter) || timeoutSeconds != TIMEOUT_SECONDS) return false;
        // A server upgrade can change a built-in template without changing the saved definition.
        String current = script(task);
        return current != null && !current.isBlank() && !hasParameters(current) && sha256(current).equals(digest);
    }

    private static boolean eligible(AiScheduledTask task, boolean manual) {
        return task != null && !task.isSecurityScan() && !task.requiresCreatorReview()
                && task.executionActor() != null && task.executionActor() > 0
                && task.getDefinitionVersion() != null && task.getDefinitionVersion() > 0
                && (manual || Boolean.TRUE.equals(task.getEnabled()));
    }

    private static String sha256(String script) {
        try {
            byte[] bytes = script.getBytes(StandardCharsets.UTF_8);
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 unavailable", impossible);
        }
    }
}

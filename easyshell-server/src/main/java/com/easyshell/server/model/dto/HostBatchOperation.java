package com.easyshell.server.model.dto;

import java.time.Instant;
import java.util.List;
import java.util.Map;

public final class HostBatchOperation {
    private HostBatchOperation() { }

    public enum Action {
        REMOVE_RECORD, UNINSTALL, ARCHIVE, REINSTALL, RESTART_AGENT, UPDATE_CONFIG, MIGRATE_CONNECTION
    }

    public enum Applicability { EXECUTABLE, MANUAL, BLOCKED }

    public record Request(Action action, List<Target> targets, Map<String, Object> values) { }

    public record Target(String agentId, Long credentialId) {
        public String key() {
            return agentId == null ? "credential:" + credentialId : "agent:" + agentId;
        }
    }

    public record Preview(String id, Action action, Instant expiresAt, Map<String, Object> values,
                          String suggestedUrl, List<PreviewTarget> targets) { }

    public record PreviewTarget(String agentId, Long credentialId, String label, String ip,
                                Applicability applicability, String reason, String currentUrl,
                                Map<String, Object> currentValues, boolean canary) { }

    public record Receipt(String id, Action action, Map<String, Object> values, Instant createdAt,
                          List<ReceiptTarget> targets, boolean canContinue, boolean canResumePending) { }

    public record ReceiptTarget(String agentId, Long credentialId, String label, String ip,
                                Applicability applicability, boolean canary, String status,
                                String reason, String referenceType, String referenceId,
                                Long referenceCredentialId, boolean retryable) { }
}

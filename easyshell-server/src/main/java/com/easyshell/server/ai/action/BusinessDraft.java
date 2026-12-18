package com.easyshell.server.ai.action;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.List;
import java.util.Map;

/** Only the editable, non-authorizing part of a business form crosses the chat boundary. */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record BusinessDraft(String id, long version, String type, DraftFields fields,
                            boolean staleTargets, Long businessId, @JsonInclude(JsonInclude.Include.NON_DEFAULT) boolean cancelled) {
    public BusinessDraft(String id, long version, String type, DraftFields fields, boolean staleTargets, Long businessId) {
        this(id, version, type, fields, staleTargets, businessId, false);
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record DraftFields(String name, String objective, String scope, String model, String provider,
                              String reasoningEffort, String agentKey, String targetType, List<String> targetIds,
                              Boolean enabled, Boolean notifyCompleted, List<String> notifyChannels,
                              List<String> networkTargets, List<Long> probeIds) {
        DraftFields withoutTargets() {
            return new DraftFields(name, objective, scope, model, provider, reasoningEffort, agentKey,
                    targetType, List.of(), enabled, notifyCompleted, notifyChannels, null, null);
        }

        boolean hasHosts() { return targetIds != null && !targetIds.isEmpty(); }

        boolean hasOtherTargets() {
            return networkTargets != null && !networkTargets.isEmpty() || probeIds != null && !probeIds.isEmpty();
        }
    }

    record Edit(long version, DraftFields fields, Map<String, Long> expectedGenerations) {}
}

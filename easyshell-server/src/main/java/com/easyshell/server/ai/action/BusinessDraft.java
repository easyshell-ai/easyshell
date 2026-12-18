package com.easyshell.server.ai.action;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/** Selection provenance is server-owned and never part of an edit. */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record BusinessDraft(String id, long version, String type, DraftFields fields,
                            boolean staleTargets, Long businessId, @JsonInclude(JsonInclude.Include.NON_DEFAULT) boolean cancelled,
                            TargetSource targetSource) {
    public enum TargetSource { SCOPED, HINT, ONLINE_GLOBAL, ONLINE_SCOPED, ONLINE_EMPTY, ONLINE_LIMIT, MANUAL }

    public BusinessDraft(String id, long version, String type, DraftFields fields, boolean staleTargets, Long businessId) {
        this(id, version, type, fields, staleTargets, businessId, false, null);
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

        boolean sameHosts(DraftFields other, boolean plan) {
            if (!plan) return Objects.equals(targetType, other.targetType) && Objects.equals(targetIds, other.targetIds);
            if ("cluster".equals(targetType) != "cluster".equals(other.targetType)) return false;
            if (!hasHosts() || !other.hasHosts()) return hasHosts() == other.hasHosts();
            return Set.copyOf(targetIds).equals(Set.copyOf(other.targetIds));
        }

        boolean hasOtherTargets() {
            return networkTargets != null && !networkTargets.isEmpty() || probeIds != null && !probeIds.isEmpty();
        }
    }

    record Edit(long version, DraftFields fields, Map<String, Long> expectedGenerations) {}
}

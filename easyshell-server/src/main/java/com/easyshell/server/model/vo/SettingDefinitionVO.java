package com.easyshell.server.model.vo;

import java.util.List;

/** Value-free settings contract. Never contains persisted values or credential fragments. */
public record SettingDefinitionVO(
        String key, String type, Double minimum, Double maximum, List<String> allowedValues,
        String consumer, String applicationTiming, String supportStatus,
        List<String> writeSurfaces, boolean secret, Applicability applicability) {
    /** Empty exclusions mean all models. Matching is case-insensitive, as in the backend factory. */
    public record Applicability(String modelKey, List<String> excludedModels,
                                List<String> excludedModelPrefixes, String whenExcluded) { }
}

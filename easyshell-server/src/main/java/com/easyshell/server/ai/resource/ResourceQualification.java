package com.easyshell.server.ai.resource;

public record ResourceQualification(boolean historyReadable, ResourceState resourceState,
                                    boolean conversationAvailable, boolean executionAvailable, Reason reason) {
    public enum ResourceState { ACTIVE, ARCHIVED, UNAVAILABLE }
    public enum Reason {
        P1_SCOPE_NOT_ENABLED, READ_ONLY_AVAILABLE, TEMPLATE_UNAVAILABLE, RESOURCE_ARCHIVED, RESOURCE_MISSING,
        HOST_IDENTITY_INVALID, HOST_GENERATION_CHANGED, CLUSTER_MEMBERSHIP_INVALID, RESOURCE_LOOKUP_FAILED
    }
}

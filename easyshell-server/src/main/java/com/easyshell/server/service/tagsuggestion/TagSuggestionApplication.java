package com.easyshell.server.service.tagsuggestion;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.time.Instant;
import java.util.List;

public record TagSuggestionApplication(String applicationId, String proposalId, Instant expiresAt,
                                       Counts counts, List<Item> items) {
    public record Confirmation(String applicationId, List<Selection> selections) {}

    public record Selection(String candidateId, String tagName, List<String> agentIds) {}

    public record Retry(List<String> itemIds) {}

    public record Counts(int pending, int applied, int alreadyPresent, int failed) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Item(String itemId, String candidateId, String agentId, String hostname, Long tagId, String tagName,
                       Status status, Reason reason, boolean retryable) {}

    public enum Status { PENDING, APPLIED, ALREADY_PRESENT, FAILED }

    public enum Reason {
        TAG_SUGGESTIONS_BUSY(true),
        TAG_SUGGESTIONS_WRITE_FAILED(true),
        TAG_SUGGESTIONS_HOST_CHANGED(false),
        TAG_SUGGESTIONS_HOST_DELETING(false),
        TAG_SUGGESTIONS_TAG_NAME_CONFLICT(false),
        TAG_SUGGESTIONS_ACCESS_DENIED(false);

        private final boolean retryable;

        Reason(boolean retryable) {
            this.retryable = retryable;
        }

        boolean retryable() {
            return retryable;
        }
    }
}

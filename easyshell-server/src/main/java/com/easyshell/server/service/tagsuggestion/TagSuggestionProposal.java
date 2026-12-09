package com.easyshell.server.service.tagsuggestion;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.time.Instant;
import java.util.List;

public record TagSuggestionProposal(String proposalId, Instant expiresAt, List<Candidate> candidates) {
    /** Total candidate–host relationships that can be offered and confirmed together. */
    public static final int MAX_ITEMS = 80;

    public TagSuggestionProposal {
        candidates = List.copyOf(candidates);
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Candidate(String candidateId, String name, ExistingTag existingTag, List<Host> hosts) {
        public Candidate {
            hosts = List.copyOf(hosts);
        }
    }

    public record ExistingTag(long id, String name, String color) {}

    public record Host(String agentId, String hostname, long generation, List<Evidence> evidence) {
        public Host {
            evidence = List.copyOf(evidence);
        }
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Evidence(Kind kind, String key, String value, String source, Instant observedAt) {}

    public enum Kind { FACT, NAME_CLUE, EXISTING_TAG }
}

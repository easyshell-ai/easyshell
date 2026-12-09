package com.easyshell.server.service.tagsuggestion;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.UUID;

@Repository
public class TagSuggestionProposalStore {
    // MySQL TEXT is bounded in bytes, independent of the connection's charset.
    private static final int MAX_PROPOSAL_BYTES = 65_535;
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;

    public TagSuggestionProposalStore(JdbcTemplate jdbc, ObjectMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    void insert(long actorId, TagSuggestionProposal proposal) {
        String encoded;
        try {
            encoded = json.writer().without(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
                    .writeValueAsString(proposal);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Could not encode the tag suggestion proposal", e);
        }
        if (encoded.getBytes(StandardCharsets.UTF_8).length > MAX_PROPOSAL_BYTES) {
            throw TagSuggestionProposalModel.invalidResponse();
        }
        jdbc.update("""
                INSERT INTO host_tag_suggestion_proposal (id, actor_id, expires_at, proposal_json)
                VALUES (?, ?, ?, ?)
                """, proposal.proposalId(), actorId, LocalDateTime.ofInstant(proposal.expiresAt(), ZoneOffset.UTC),
                encoded);
    }

    /** Actor-scoped lookup; expiration is enforced by the new-confirmation caller. */
    public TagSuggestionProposal find(String proposalId, long actorId) {
        if (!canonicalUuid(proposalId) || actorId <= 0) return null;
        return jdbc.query("""
                SELECT proposal_json FROM host_tag_suggestion_proposal WHERE id = ? AND actor_id = ?
                """, rs -> rs.next() ? decode(rs.getString(1)) : null, proposalId, actorId);
    }

    @Scheduled(fixedDelay = 60_000, initialDelay = 60_000)
    @Transactional(propagation = Propagation.REQUIRES_NEW, isolation = Isolation.READ_COMMITTED)
    public void pruneExpired() {
        pruneExpired(Instant.now());
    }

    int pruneExpired(Instant cutoff) {
        // Ordered by the expiry index; skip a row locked by an in-progress confirmation.
        var ids = jdbc.queryForList("""
                SELECT id FROM host_tag_suggestion_proposal
                WHERE expires_at <= ? ORDER BY expires_at, id LIMIT 32 FOR UPDATE SKIP LOCKED
                """, String.class, LocalDateTime.ofInstant(cutoff, ZoneOffset.UTC));
        for (String id : ids) {
            jdbc.update("DELETE FROM host_tag_suggestion_proposal WHERE id = ?", id);
        }
        return ids.size();
    }

    private TagSuggestionProposal decode(String value) {
        try {
            return json.readValue(value, TagSuggestionProposal.class);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Could not decode the tag suggestion proposal", e);
        }
    }

    private static boolean canonicalUuid(String id) {
        if (id == null || id.length() != 36) return false;
        try {
            return UUID.fromString(id).toString().equals(id);
        } catch (IllegalArgumentException invalid) {
            return false;
        }
    }
}

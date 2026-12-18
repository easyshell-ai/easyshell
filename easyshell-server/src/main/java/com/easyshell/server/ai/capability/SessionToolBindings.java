package com.easyshell.server.ai.capability;

import com.easyshell.server.ai.capability.CapabilityRegistry.Identity;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.util.HashSet;
import java.util.List;

/** Callers verify session access. All viewers share the selection, while grants remain per invocation. */
@Component
@Transactional(isolation = Isolation.READ_COMMITTED)
public class SessionToolBindings {
    public record Selection(long revision, List<Identity> tools) {
        public Selection {
            tools = List.copyOf(tools);
            var keys = new HashSet<String>();
            for (var tool : tools) {
                if (tool.capabilityKey() == null || tool.capabilityKey().isBlank() || !keys.add(tool.capabilityKey())
                        || tool.origin() == null || tool.effect() == null || tool.scopeKind() == null
                        || tool.contractVersion() <= 0 || tool.revision() == null
                        || tool.definitionDigest() == null || tool.definitionDigest().isBlank()) {
                    throw new IllegalArgumentException("Invalid or duplicate tool identity");
                }
            }
        }
    }

    private record Session(String id, Selection selection) {
        Selection requireSelection() {
            if (selection == null) throw new IllegalStateException("Session tools have not been initialized");
            return selection;
        }
    }

    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;
    private final ObjectReader reader;

    public SessionToolBindings(JdbcTemplate jdbc, ObjectMapper mapper) {
        this.jdbc = jdbc;
        this.mapper = mapper;
        reader = mapper.readerForListOf(Identity.class)
                .with(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
                .withFeatures(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, DeserializationFeature.FAIL_ON_TRAILING_TOKENS,
                        DeserializationFeature.FAIL_ON_NUMBERS_FOR_ENUMS)
                .without(DeserializationFeature.ACCEPT_FLOAT_AS_INT);
    }

    public Selection current(String sessionId) {
        return load(sessionId, false).selection();
    }

    public Selection open(String sessionId, List<Identity> initial) {
        var session = load(sessionId, true);
        if (session.selection() != null) return session.selection();
        var first = new Selection(1, initial);
        try {
            jdbc.update("INSERT INTO ai_chat_session_tool_binding(session_id,revision,tools_json) VALUES(?,?,?)",
                    session.id(), first.revision(), encode(first));
            return first;
        } catch (DuplicateKeyException concurrentOpen) {
            return load(session.id(), true).requireSelection();
        }
    }

    public Selection replace(String sessionId, long expectedRevision, List<Identity> desired) {
        var session = load(sessionId, true);
        var current = session.requireSelection();
        if (current.revision() != expectedRevision) return current;
        if (desired.size() == current.tools().size() && new HashSet<>(desired).containsAll(current.tools())) {
            return current;
        }
        var next = new Selection(Math.incrementExact(expectedRevision), desired);
        int changed = jdbc.update("""
                UPDATE ai_chat_session_tool_binding SET revision=?, tools_json=?
                WHERE session_id=? AND revision=?
                """, next.revision(), encode(next), session.id(), expectedRevision);
        return changed == 1 ? next : load(session.id(), true).requireSelection();
    }

    private Session load(String sessionId, boolean forUpdate) {
        // Use the stored key even when the database collation accepts another spelling.
        return jdbc.query("""
                SELECT s.id, b.session_id, b.revision, b.tools_json FROM ai_chat_session s
                LEFT JOIN ai_chat_session_tool_binding b ON b.session_id=s.id
                WHERE s.id=?
                """ + (forUpdate ? " FOR UPDATE" : ""), (rs, row) -> {
            String id = rs.getString("id");
            String key = rs.getString("session_id");
            if (key == null) return new Session(id, null);
            if (!id.equals(key)) throw new IllegalStateException("Mismatched session tool binding");
            try {
                return new Session(id, new Selection(rs.getLong("revision"), reader.readValue(rs.getString("tools_json"))));
            } catch (JsonProcessingException | IllegalArgumentException | NullPointerException invalid) {
                throw new IllegalStateException("Invalid stored session tools", invalid);
            }
        }, sessionId).stream().findFirst().orElseThrow(() -> new IllegalStateException("Chat session does not exist"));
    }

    private String encode(Selection selection) {
        try {
            return mapper.writeValueAsString(selection.tools());
        } catch (JsonProcessingException failure) {
            throw new IllegalStateException("Cannot encode session tools", failure);
        }
    }
}

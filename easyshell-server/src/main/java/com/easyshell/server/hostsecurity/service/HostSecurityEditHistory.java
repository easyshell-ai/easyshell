package com.easyshell.server.hostsecurity.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;

/** Investigation edits are append-only and commit with the edited record. */
@Service
@RequiredArgsConstructor
public class HostSecurityEditHistory {
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;

    @Transactional(propagation = Propagation.MANDATORY)
    public void append(Long scanId, Long findingId, Long actorId, String sessionId, String toolCallId,
                       String kind, Long previousVersion, Long currentVersion, String reason,
                       JsonNode before, JsonNode after) {
        jdbc.update("INSERT INTO host_security_edit(scan_id,finding_id,actor_user_id,session_id,tool_call_id,"
                        + "edit_kind,previous_version,current_version,reason,before_json,after_json,created_epoch_ms) "
                        + "VALUES(?,?,?,?,?,?,?,?,?,?,?,?)", scanId, findingId, actorId, sessionId, toolCallId,
                kind, previousVersion, currentVersion, reason, before == null ? null : before.toString(),
                after.toString(), Instant.now().toEpochMilli());
    }

    public List<Entry> list(Long scanId, long beforeId, int limit) {
        return jdbc.query("SELECT * FROM host_security_edit WHERE scan_id=? AND id<? ORDER BY id DESC LIMIT ?",
                (rs, row) -> new Entry(rs.getLong("id"), rs.getObject("finding_id", Long.class),
                        rs.getLong("actor_user_id"), rs.getString("session_id"), rs.getString("tool_call_id"),
                        rs.getString("edit_kind"), rs.getObject("previous_version", Long.class),
                        rs.getObject("current_version", Long.class), rs.getString("reason"),
                        HostSecurityJson.readTree(json, rs.getString("before_json")),
                        HostSecurityJson.readTree(json, rs.getString("after_json")),
                        Instant.ofEpochMilli(rs.getLong("created_epoch_ms"))), scanId, beforeId, limit);
    }

    public record Entry(long id, Long findingId, long actorUserId, String sessionId, String toolCallId,
                        String kind, Long previousVersion, Long currentVersion, String reason,
                        JsonNode before, JsonNode after, Instant createdAt) { }
}

package com.easyshell.server.service;

import com.easyshell.server.common.exception.BusinessException;
import org.springframework.jdbc.core.JdbcTemplate;

/** Host selected at confirmation time. Never substitute the current generation for a missing one. */
public record ReviewedHost(String agentId, Long expectedGeneration) {
    public ReviewedHost {
        if (expectedGeneration == null || expectedGeneration <= 0) {
            throw BusinessException.coded(400, "HOST_GENERATION_REQUIRED");
        }
        if (agentId == null || !agentId.matches("[A-Za-z0-9_.:-]{1,64}")) {
            throw BusinessException.coded(400, "INVALID_AGENT_ID");
        }
    }

    /**
     * Lock only existing rows in the caller's admission transaction. Compare both stored IDs
     * in Java because a case-insensitive database can match a different spelling.
     */
    void lock(JdbcTemplate jdbc) {
        var matches = jdbc.query("SELECT i.agent_id,a.id FROM host_identity i JOIN agent a ON a.id=i.agent_id "
                        + "WHERE i.agent_id=? AND i.generation=? AND i.active=1 FOR UPDATE",
                (rs, row) -> agentId.equals(rs.getString(1)) && agentId.equals(rs.getString(2)),
                agentId, expectedGeneration);
        if (matches.size() != 1 || !matches.get(0)) {
            throw BusinessException.coded(409, "HOST_GENERATION_CHANGED");
        }
    }
}

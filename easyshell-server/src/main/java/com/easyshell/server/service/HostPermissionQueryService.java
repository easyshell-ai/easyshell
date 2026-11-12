package com.easyshell.server.service;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.vo.HostPermissionQueryVO;
import com.easyshell.server.security.LiteUserAccess;
import com.fasterxml.jackson.annotation.JsonInclude;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.List;

@Service
public class HostPermissionQueryService {
    private final JdbcTemplate jdbc;
    private final LiteUserAccess users;

    public HostPermissionQueryService(LiteUserAccess users, JdbcTemplate jdbc) {
        this.users = users;
        this.jdbc = jdbc;
    }

    public record ExecuteTargetsPage(List<String> agentIds,
            @JsonInclude(JsonInclude.Include.ALWAYS) String nextCursor) { }

    public ExecuteTargetsPage executeTargets(long userId, String cursor, int limit) {
        users.requireActive(userId);
        if (limit < 1 || limit > 100 || (cursor != null && (cursor.isBlank() || cursor.length() > 64)))
            throw new BusinessException(400, "Invalid pagination");
        try {
            List<String> ids = jdbc.queryForList("SELECT i.agent_id FROM host_identity i JOIN agent a ON a.id=i.agent_id "
                    + "WHERE i.active=1 AND i.generation>0 " + (cursor == null ? "" : "AND i.agent_id>? ")
                    + "ORDER BY i.agent_id LIMIT ?", String.class,
                    cursor == null ? new Object[]{limit + 1} : new Object[]{cursor, limit + 1});
            boolean hasMore = ids.size() > limit;
            List<String> page = hasMore ? List.copyOf(ids.subList(0, limit)) : ids;
            return new ExecuteTargetsPage(page, hasMore ? page.get(page.size() - 1) : null);
        } catch (DataAccessException ex) {
            throw new BusinessException(503, "Host permissions unavailable");
        }
    }

    public List<HostPermissionQueryVO> query(long userId, List<String> agentIds) {
        users.requireActive(userId);
        if (agentIds.isEmpty()) return List.of();
        try {
            String placeholders = String.join(",", java.util.Collections.nCopies(agentIds.size(), "?"));
            return jdbc.query("SELECT i.agent_id,i.generation FROM host_identity i JOIN agent a ON a.id=i.agent_id "
                    + "WHERE i.active=1 AND i.generation>0 AND i.agent_id IN (" + placeholders + ") ORDER BY i.agent_id",
                    (rs, n) -> new HostPermissionQueryVO(rs.getString(1), rs.getLong(2), true, true, true), agentIds.toArray());
        } catch (DataAccessException ex) {
            throw new BusinessException(503, "Host permissions unavailable");
        }
    }
}

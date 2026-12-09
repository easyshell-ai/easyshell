package com.easyshell.server.service.classification;

import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Name conditions read the current assigned tags; previews never trigger software detection. */
final class RuleTagNames {
    private RuleTagNames() {}

    static List<Link> read(NamedParameterJdbcTemplate jdbc, Set<String> hosts, boolean lock) {
        if (hosts.isEmpty()) return List.of();
        return jdbc.query("""
                SELECT at.agent_id, t.id, t.name FROM agent_tag at JOIN tag t ON t.id=at.tag_id
                WHERE at.agent_id IN (:hosts) ORDER BY at.agent_id, t.id
                """ + (lock ? " FOR UPDATE" : ""), Map.of("hosts", hosts),
                (rs, row) -> new Link(rs.getString(1), rs.getLong(2), rs.getString(3))).stream()
                .filter(link -> hosts.contains(link.agentId())).toList();
    }

    static Map<String, Map<Long, String>> byHost(List<Link> links) {
        var names = new HashMap<String, Map<Long, String>>();
        for (var link : links) {
            names.computeIfAbsent(link.agentId(), ignored -> new HashMap<>()).put(link.tagId(), link.name());
        }
        return names;
    }

    record Link(String agentId, long tagId, String name) {}
}

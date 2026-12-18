package com.easyshell.server.ai.resource;

import com.easyshell.server.common.exception.BusinessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static com.easyshell.server.ai.resource.ResourceAgentService.HOST_TEMPLATE_KEY;

/** Local JDBC operations only. The caller owns the transaction and the actor checks. */
final class ResourceHostScopes {
    private static final int BATCH_SIZE = 500;
    private final JdbcTemplate jdbc;
    private final NamedParameterJdbcTemplate sql;

    ResourceHostScopes(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
        this.sql = new NamedParameterJdbcTemplate(jdbc);
    }

    record Identity(String id, long generation, boolean active) {}

    Optional<Identity> lockIdentity(String id) {
        var rows = jdbc.query("SELECT agent_id, generation, active FROM host_identity WHERE agent_id = ? FOR UPDATE",
                (rs, row) -> new Identity(rs.getString(1), rs.getLong(2), rs.getInt(3) == 1), id);
        return rows.size() == 1 && id.equals(rows.get(0).id()) ? Optional.of(rows.get(0)) : Optional.empty();
    }

    boolean allPresent(List<String> ids) {
        for (int start = 0; start < ids.size(); start += BATCH_SIZE) {
            var batch = ids.subList(start, Math.min(start + BATCH_SIZE, ids.size()));
            var stored = sql.queryForList("SELECT id FROM agent WHERE id IN (:ids)", Map.of("ids", batch), String.class);
            if (stored.size() != batch.size() || !new HashSet<>(stored).containsAll(batch)) return false;
        }
        return true;
    }

    /** Finish every ordered ledger lock before looking up any non-locking facts. */
    List<ResourceScope> resolve(List<String> sortedIds, Long actor, String sourceIp, boolean create) {
        var locked = new HashMap<String, Long>();
        for (String id : sortedIds) {
            var live = lockIdentity(id).filter(row -> row.active() && row.generation() > 0)
                    .orElseThrow(() -> new BusinessException(409, "Live host identity unavailable"));
            locked.put(id, live.generation());
        }
        var result = new ArrayList<ResourceScope>(sortedIds.size());
        for (int start = 0; start < sortedIds.size(); start += BATCH_SIZE) {
            var batch = sortedIds.subList(start, Math.min(start + BATCH_SIZE, sortedIds.size()));
            var rows = read(batch);
            var missing = new ArrayList<Object[]>();
            for (String id : batch) {
                var row = rows.get(id);
                long generation = locked.get(id);
                if (row == null || !id.equals(row.hostId())) {
                    throw new BusinessException(create ? 404 : 409, "Host not found");
                }
                if (row.generation() != generation || row.archived()) throw unavailable();
                if (!HOST_TEMPLATE_KEY.equals(row.template())) {
                    throw new BusinessException(409, "Resource scope template unavailable");
                }
                String binding = row.binding();
                if (binding == null) {
                    if (!create) throw unavailable();
                    var agent = new ResourceAgent(ResourceType.HOST, id, generation, row.hostname(), HOST_TEMPLATE_KEY);
                    binding = agent.getId();
                    missing.add(new Object[]{binding, id, generation, agent.getDisplayName(), HOST_TEMPLATE_KEY, agent.getCreatedAt()});
                } else if (binding.isBlank() || !ResourceType.HOST.name().equals(row.type())
                        || !id.equals(row.resourceId()) || !HOST_TEMPLATE_KEY.equals(row.templateKey())) {
                    throw unavailable();
                }
                result.add(new ResourceScope(binding, ResourceType.HOST, id, generation, actor, sourceIp,
                        List.of(new ResourceScope.HostTarget(id, generation))));
            }
            if (!missing.isEmpty()) {
                jdbc.batchUpdate("""
                        INSERT INTO resource_ai_agent(id,resource_type,resource_id,resource_generation,
                                                      display_name,template_key,archived,created_at)
                        VALUES(?,'HOST',?,?,?,?,false,?)
                        """, missing);
            }
        }
        return List.copyOf(result);
    }

    private record Row(String hostId, String hostname, long generation, String binding, String type,
                       String resourceId, String templateKey, boolean archived, String template) {}

    private Map<String, Row> read(List<String> batch) {
        var rows = new HashMap<String, Row>();
        sql.query("""
                SELECT i.agent_id,a.id,a.hostname,i.generation,r.id,r.resource_type,r.resource_id,
                       r.template_key,r.archived,d.name
                FROM host_identity i JOIN agent a ON a.id=i.agent_id
                LEFT JOIN resource_ai_agent r ON r.resource_type='HOST' AND r.resource_id=i.agent_id
                    AND r.resource_generation=i.generation
                LEFT JOIN agent_definitions d ON d.name=:template AND d.enabled=true
                WHERE i.agent_id IN (:ids) AND i.active=1 AND i.generation>0
                """, Map.of("ids", batch, "template", HOST_TEMPLATE_KEY), rs -> {
            var row = new Row(rs.getString(2), rs.getString(3), rs.getLong(4), rs.getString(5),
                    rs.getString(6), rs.getString(7), rs.getString(8), rs.getBoolean(9), rs.getString(10));
            if (rows.put(rs.getString(1), row) != null) throw unavailable();
        });
        return rows;
    }

    private static BusinessException unavailable() {
        return new BusinessException(409, "Resource scope changed or unavailable");
    }
}

package com.easyshell.server.ai.activity;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.stereotype.Component;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Map;
import java.util.Set;

/** The audit records inventory edits, not package installations or uninstalls on a host. */
@Component
final class SoftwareChangeRecords extends InventoryRecords {
    static final String DOMAIN = "SOFTWARE_CHANGE";
    static final String PREFIX = "software_change";

    SoftwareChangeRecords(JdbcTemplate jdbc) {
        super(jdbc, DOMAIN, PREFIX, "host_inventory_entry_audit e",
                digest(jdbc, "CONCAT(e.agent_id,'/',e.generation,'/',e.entry_id,'/',e.revision)"),
                "e.changed_at", "e.agent_id,e.generation,e.revision,e.action,e.origin,e.actor_id");
    }

    @Override protected boolean textualId() { return true; }
    @Override protected String condition() { return "e.changed_at<=:asOf"; }
    @Override protected Set<String> statuses() { return Set.of("CREATE", "UPDATE", "DELETE"); }
    @Override protected Map<String, String> filters() { return Map.of("status", "e.action", "operatorId", "e.actor_id"); }
    @Override protected String hostCondition(boolean generation) {
        return target("e.agent_id", "e.generation", generation);
    }

    @Override
    protected Map<String, Long> counts(String scopedFrom, MapSqlParameterSource params) {
        return sql.queryForObject("""
                SELECT COUNT(*),COUNT(CASE WHEN e.action='CREATE' THEN 1 END),
                       COUNT(CASE WHEN e.action='UPDATE' THEN 1 END),COUNT(CASE WHEN e.action='DELETE' THEN 1 END)
                """ + scopedFrom, params, (rs, n) -> Map.of("total", rs.getLong(1), "created", rs.getLong(2),
                "updated", rs.getLong(3), "deleted", rs.getLong(4)));
    }

    @Override
    protected void project(ResultSet row, Map<String, Object> item, boolean detail) throws SQLException {
        String action = code(row.getString("action"), statuses());
        item.put("title", "Inventory " + action + " #" + row.getString("site_id").substring(0, 8));
        item.put("status", action);
        item.put("hostId", identifier(row.getString("agent_id")));
        item.put("generation", row.getLong("generation"));
        item.put("revision", row.getLong("revision"));
        item.put("source", code(row.getString("origin"), Set.of("HUMAN", "AI", "AUTOMATIC")));
        item.put("operatedBy", row.getLong("actor_id"));
    }
}

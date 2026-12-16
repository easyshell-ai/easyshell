package com.easyshell.server.ai.activity;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.stereotype.Component;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** Count stored entries, not installations. Previous detections never acquire today's generation. */
@Component
final class SoftwareRecords extends InventoryRecords {
    static final String DOMAIN = "SOFTWARE";
    static final String PREFIX = "software";
    private static final Set<String> KINDS = Set.of("SYSTEM", "SOFTWARE", "SERVICE", "PROCESS", "CONTAINER", "PACKAGE", "OS");
    private static final Set<String> DETECTED = Set.of("nginx", "apache2", "httpd", "mysql", "mysqld", "mariadb",
            "postgres", "postgresql", "java", "php-fpm", "node", "python3", "redis-server", "mongod", "docker");
    private static final Set<String> ORIGINS = Set.of("HUMAN", "AI", "AUTOMATIC", "PREVIOUS");
    private static final String SOURCE = """
            (SELECT e.agent_id,e.generation,e.entry_id,e.revision,e.kind,e.name AS product,
                    e.version_value,e.updated_origin AS origin,e.actor_id,e.updated_at AS recorded_at,
                    CASE WHEN e.confirmed=TRUE THEN 'CONFIRMED' ELSE 'UNCONFIRMED' END AS state
               FROM host_inventory_entry e WHERE e.deleted=FALSE
              UNION ALL
             SELECT p.agent_id,NULL,CONCAT('previous-',p.id),NULL,
                    CASE WHEN p.is_docker_container=TRUE THEN 'CONTAINER'
                         WHEN p.software_type='service' THEN 'SERVICE' ELSE 'SOFTWARE' END,
                    CASE WHEN p.is_docker_container=FALSE THEN p.software_name END,
                    CASE WHEN p.is_docker_container=FALSE THEN p.software_version END,
                    'PREVIOUS',NULL,p.detected_at,'PREVIOUS'
               FROM host_software_inventory p) s
            JOIN host_identity h ON h.agent_id=s.agent_id AND h.active=1 AND h.generation>0
                 AND (s.generation IS NULL OR h.generation=s.generation)
            JOIN agent a ON a.id=h.agent_id
            """;

    SoftwareRecords(JdbcTemplate jdbc) {
        super(jdbc, DOMAIN, PREFIX, SOURCE,
                digest(jdbc, "CONCAT(s.agent_id,'/',COALESCE(s.generation,0),'/',s.entry_id)"), null,
                "s.agent_id,s.generation,s.revision,s.kind,s.product,s.version_value,s.origin,s.actor_id,s.recorded_at,s.state");
    }

    @Override protected boolean textualId() { return true; }
    @Override protected String condition() { return "s.recorded_at<=:asOf"; }
    @Override protected Set<String> statuses() { return Set.of("CONFIRMED", "UNCONFIRMED", "PREVIOUS"); }
    @Override protected Map<String, String> filters() { return Map.of("status", "s.state", "operatorId", "s.actor_id"); }
    @Override protected String hostCondition(boolean generation) {
        return target("s.agent_id", "s.generation", generation);
    }

    @Override
    protected Map<String, Long> counts(String scopedFrom, MapSqlParameterSource params) {
        return sql.queryForObject("""
                SELECT COUNT(*),COUNT(CASE WHEN s.state='CONFIRMED' THEN 1 END),
                       COUNT(CASE WHEN s.state='UNCONFIRMED' THEN 1 END),COUNT(CASE WHEN s.state='PREVIOUS' THEN 1 END)
                """ + scopedFrom, params, (rs, n) -> Map.of("total", rs.getLong(1), "confirmed", rs.getLong(2),
                "unconfirmed", rs.getLong(3), "previous", rs.getLong(4)));
    }

    @Override
    protected Map<String, String> missing(SiteQuery query) {
        // Automatic run payloads are observations, not durable entries with their own reference.
        return Map.of("installedSoftware", "INVENTORY_RECORDS_ONLY");
    }

    @Override
    protected void project(ResultSet row, Map<String, Object> item, boolean detail) throws SQLException {
        String origin = code(row.getString("origin"), ORIGINS);
        String kind = code(row.getString("kind"), KINDS);
        String product = name(row.getString("product"), null);
        if (!"HUMAN".equals(origin) && product != null && !DETECTED.contains(product.toLowerCase(Locale.ROOT))) {
            product = null;
        }
        String version = row.getString("version_value");
        if (version == null || !version.matches("[vV]?[0-9]{1,6}(?:\\.[0-9]{1,6}){0,2}")) version = null;
        item.put("title", product == null ? kind + " #" + row.getString("site_id").substring(0, 8) : product);
        item.put("status", code(row.getString("state"), statuses()));
        item.put("kind", kind);
        item.put("version", version);
        item.put("hostId", identifier(row.getString("agent_id")));
        item.put("generation", row.getObject("generation", Long.class));
        item.put("source", origin);
        item.put("revision", row.getObject("revision", Long.class));
        item.put("operatedBy", row.getObject("actor_id", Long.class));
        item.put("recordedAt", time(row, "recorded_at"));
        if (!detail) return;
        var missing = new LinkedHashMap<String, String>();
        if ("PREVIOUS".equals(origin)) missing.put("generation", "NOT_RECORDED");
        if (product == null) missing.put("name", "NOT_SHARED");
        if (version == null) missing.put("version", "UNAVAILABLE");
        partial(item, missing);
    }
}

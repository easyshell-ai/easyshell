package com.easyshell.server.ai.activity;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Map;
import java.util.Set;

/** Same current-revision join as ExtensionService.list, without definitions or account policy. */
@Component
final class ExtensionSiteReader extends JdbcSiteReader {
    private static final String DOMAIN = "EXTENSION";
    private static final String PREFIX = "extension";
    private static final Set<String> KINDS = Set.of("MCP", "SKILL");
    private static final String STATUS = "CASE WHEN e.enabled=TRUE THEN 'ENABLED' ELSE 'DISABLED' END";

    ExtensionSiteReader(JdbcTemplate jdbc) {
        // The revision row is numeric and goes out of scope when the installation changes revision.
        super(jdbc, DOMAIN, PREFIX, """
                ai_extension e
                JOIN ai_extension_revision r ON r.extension_id=e.id AND r.revision=e.revision
                """, "r.id", null, "e.kind, e.revision, e.created_by, e.updated_at, " + STATUS + " AS state_code");
    }

    @Override protected String condition() { return "e.kind IN ('MCP','SKILL') AND e.revision>0 AND r.id>0"; }
    @Override protected Map<String, String> filters() { return Map.of("status", STATUS); }
    @Override protected Set<String> statuses() { return Set.of("ENABLED", "DISABLED"); }

    @Override
    protected void project(ResultSet row, Map<String, Object> item, boolean detail) throws SQLException {
        String kind = code(row.getString("kind"), KINDS);
        item.put("title", kind + " #" + row.getLong("site_id"));
        item.put("status", code(row.getString("state_code"), statuses()));
        item.put("kind", kind);
        item.put("revision", row.getLong("revision"));
        item.put("updatedAt", time(row, "updated_at"));
        long creator = row.getLong("created_by");
        if (creator > 0) item.put("createdBy", creator);
    }
}

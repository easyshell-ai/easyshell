package com.easyshell.server.ai.activity;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Map;
import java.util.Set;

/** Local catalog readiness only. A configured model has not necessarily been contacted. */
@Component
final class ModelSiteReader extends JdbcSiteReader {
    private static final String DOMAIN = "MODEL";
    private static final String PREFIX = "model";
    private static final Set<String> PROTOCOLS = Set.of("OPENAI_CHAT_COMPATIBLE", "ANTHROPIC_MESSAGES",
            "OLLAMA", "GEMINI_COMPATIBLE", "GITHUB_COPILOT");
    private static final Set<String> SOURCES = Set.of("PROVIDER", "MANUAL", "METADATA");
    private static final Set<String> DISCOVERY = Set.of("SUCCESS", "FAILED");
    private static final String STATUS = """
            CASE WHEN m.missing=TRUE THEN 'MISSING'
                 WHEN m.enabled=FALSE OR p.enabled=FALSE THEN 'DISABLED'
                 WHEN EXISTS (SELECT 1 FROM system_config cfg
                              WHERE cfg.config_key='ai.enabled' AND LOWER(cfg.config_value)='false')
                     THEN 'DISABLED'
                 WHEN p.auth_type<>'NONE' AND NULLIF(TRIM(p.credential_ciphertext),'') IS NULL
                     THEN 'UNCONFIGURED'
                 ELSE 'CONFIGURED' END
            """;

    ModelSiteReader(JdbcTemplate jdbc) {
        super(jdbc, DOMAIN, PREFIX, "ai_provider_model m JOIN ai_provider_connection p ON p.id=m.connection_id",
                "m.id", null, STATUS + " AS state_code, p.protocol, p.discovery_status, p.last_discovery_at, "
                        + "m.source, m.last_seen_at, m.context_window, m.max_output_tokens");
    }

    @Override protected String condition() { return "p.archived_at IS NULL AND m.id>0"; }
    @Override protected Map<String, String> filters() { return Map.of("status", STATUS); }
    @Override protected Set<String> statuses() { return Set.of("CONFIGURED", "DISABLED", "MISSING", "UNCONFIGURED"); }

    @Override
    protected void project(ResultSet row, Map<String, Object> item, boolean detail) throws SQLException {
        String protocol = code(row.getString("protocol"), PROTOCOLS);
        item.put("title", protocol + " #" + row.getLong("site_id"));
        item.put("status", code(row.getString("state_code"), statuses()));
        item.put("protocol", protocol);
        item.put("source", code(row.getString("source"), SOURCES));
        item.put("lastSeenAt", time(row, "last_seen_at"));
        if (detail) {
            item.put("discoveryStatus", code(row.getString("discovery_status"), DISCOVERY));
            item.put("lastDiscoveryAt", time(row, "last_discovery_at"));
            item.put("contextWindow", row.getObject("context_window", Integer.class));
            item.put("maxOutputTokens", row.getObject("max_output_tokens", Integer.class));
            item.put("coverage", "PARTIAL");
            item.put("missing", Map.of("liveAvailability", "NOT_TESTED"));
        }
    }
}

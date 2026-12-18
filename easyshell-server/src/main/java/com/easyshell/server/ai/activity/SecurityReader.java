package com.easyshell.server.ai.activity;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** Security history uses installation identities, independent of today's inventory or chat access. */
abstract class SecurityReader extends JdbcSiteReader {
    static final int RELATED = 12;
    static final Set<String> SOURCES = Set.of("AI", "VERIFY", "SYSTEM", "USER");
    private static final Set<String> EDITS = Set.of("SUMMARY", "FINDING", "SCRIPT");
    private static final Set<String> DECISIONS = Set.of("approved", "rejected", "expired", "pending");

    SecurityReader(JdbcTemplate jdbc, String domain, String prefix, String from, String id, String date, String columns) {
        super(jdbc, domain, prefix, from, id, date, columns);
    }

    static String targetCondition(String scan, boolean generation) {
        return "EXISTS (SELECT 1 FROM host_security_scan_target st WHERE st.scan_id=" + scan
                + " AND " + hostMatch("st", generation) + ")";
    }

    // Keep the indexed comparison and also require an exact ID on case-insensitive MySQL installations.
    static String hostMatch(String alias, boolean generation) {
        return alias + ".agent_id=:host AND CAST(" + alias + ".agent_id AS BINARY(512))=CAST(:host AS BINARY(512))"
                + (generation ? " AND " + alias + ".generation=:generation" : "");
    }

    @Override
    public List<Host> resolveHost(SiteReadContext context, SiteQuery query) {
        var params = new MapSqlParameterSource("host", query.host()).addValue("generation", query.generation());
        var known = sql.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM host_identity h WHERE %s)
                    OR EXISTS (SELECT 1 FROM host_security_scan_target st WHERE %s)
                    OR EXISTS (SELECT 1 FROM host_security_finding f WHERE %s)
                """.formatted(hostMatch("h", false), hostMatch("st", false), hostMatch("f", false)), params, Boolean.class);
        if (Boolean.TRUE.equals(known)) return List.of(new Host(hostId(query.host()), query.generation()));
        // A hostname is only a label for the active generation. Never use it to name a retired installation.
        return sql.query("""
                SELECT h.agent_id,h.generation FROM host_identity h JOIN agent a ON a.id=h.agent_id
                 WHERE h.active=1 AND h.generation>0 AND a.hostname=:host
                   AND CAST(h.agent_id AS BINARY(256))=CAST(a.id AS BINARY(256))
                """ + (query.generation() == null ? "" : " AND h.generation=:generation")
                + " ORDER BY h.agent_id LIMIT 10", params,
                (rs, n) -> new Host(hostId(rs.getString(1)), rs.getLong(2)));
    }

    private static String hostId(String value) {
        if (hostLabel(value) == null) throw SiteQuery.invalid("HOST");
        return value;
    }

    static String hostLabel(String value) {
        return value != null && value.matches("[\\p{L}\\p{N}._-]{1,64}") ? label(value) : null;
    }

    static void incomplete(Map<String, Object> item, Map<String, String> missing) {
        if (!missing.isEmpty()) {
            item.put("coverage", "PARTIAL");
            item.put("missing", missing);
        }
    }

    final void related(Map<String, Object> item, Map<String, String> missing, String field, long id,
                       String statement, RowMapper<Map<String, Object>> projection) {
        var rows = sql.query(statement + " LIMIT :bound", Map.of("id", id, "bound", RELATED + 1),
                (row, n) -> n < RELATED ? projection.mapRow(row, n) : null);
        if (rows.size() > RELATED) missing.put(field, "LIMIT_REACHED");
        item.put(field, rows.stream().limit(RELATED).toList());
    }

    // A finding may belong to many scans. Only observations with a matching frozen target link the two.
    private static final String OBSERVATIONS = """
             FROM host_security_observation o JOIN host_security_finding f ON f.id=o.finding_id
             LEFT JOIN host_security_scan s ON s.id=o.scan_id
             LEFT JOIN host_security_scan_target st ON st.scan_id=s.id
                   AND st.agent_id=f.agent_id AND st.generation=f.generation
                   AND CAST(st.agent_id AS BINARY(256))=CAST(f.agent_id AS BINARY(256))
             WHERE (o.scan_id IS NULL OR (st.scan_id IS NOT NULL
                    AND (o.session_id IS NULL OR CAST(o.session_id AS BINARY(256))=CAST(s.ai_session_id AS BINARY(256)))))
            """;

    final void history(long id, boolean scan, Map<String, Object> item, Map<String, String> missing) {
        String where = OBSERVATIONS + (scan ? " AND o.scan_id=:id" : " AND f.id=:id");
        sql.query("SELECT COUNT(*) observation_count, COUNT(DISTINCT f.id) finding_count " + where,
                Map.of("id", id), row -> {
                    item.put("observationCount", row.getLong("observation_count"));
                    if (scan) item.put("findingCount", row.getLong("finding_count"));
                });
        related(item, missing, "observations", id, """
                SELECT o.id,o.finding_id,o.scan_id,o.source,o.observed_at,o.received_at,o.late,o.finding_revision
                """ + where + " ORDER BY o.received_at DESC,o.id DESC", (row, n) -> {
            var entry = new LinkedHashMap<String, Object>();
            entry.put("id", row.getLong("id"));
            entry.put("findingRef", SecurityFindingReader.PREFIX + ":" + row.getLong("finding_id"));
            if (row.getObject("scan_id") != null) entry.put("scanRef", SecurityScanReader.PREFIX + ":" + row.getLong("scan_id"));
            entry.put("source", code(row.getString("source"), SOURCES));
            entry.put("findingRevision", row.getLong("finding_revision"));
            entry.put("observedAt", time(row, "observed_at"));
            entry.put("receivedAt", time(row, "received_at"));
            entry.put("late", row.getBoolean("late"));
            return entry;
        });
        related(item, missing, "edits", id, """
                SELECT e.edit_kind,e.finding_id,e.scan_id,e.previous_version,e.current_version,
                       e.actor_user_id,e.created_epoch_ms
                  FROM host_security_edit e JOIN host_security_scan s ON s.id=e.scan_id
                       AND CAST(s.ai_session_id AS BINARY(256))=CAST(e.session_id AS BINARY(256))
                  LEFT JOIN host_security_finding f ON f.id=e.finding_id
                  LEFT JOIN host_security_scan_target st ON st.scan_id=s.id
                       AND st.agent_id=f.agent_id AND st.generation=f.generation
                       AND CAST(st.agent_id AS BINARY(256))=CAST(f.agent_id AS BINARY(256))
                 WHERE (e.finding_id IS NULL OR st.scan_id IS NOT NULL)
                """ + (scan ? " AND e.scan_id=:id" : " AND e.finding_id=:id") + " ORDER BY e.id DESC", (row, n) -> {
            var edit = new LinkedHashMap<String, Object>();
            edit.put("kind", code(row.getString("edit_kind"), EDITS));
            edit.put("operatedBy", row.getLong("actor_user_id"));
            edit.put("previousVersion", row.getObject("previous_version", Long.class));
            edit.put("version", row.getObject("current_version", Long.class));
            edit.put("editedAt", Instant.ofEpochMilli(row.getLong("created_epoch_ms")).toString());
            edit.put("scanRef", SecurityScanReader.PREFIX + ":" + row.getLong("scan_id"));
            if (row.getObject("finding_id") != null) edit.put("findingRef", SecurityFindingReader.PREFIX + ":" + row.getLong("finding_id"));
            return edit;
        });
    }

    static void approval(ResultSet row, Map<String, Object> item) throws SQLException {
        String decision = row.getString("decision");
        if (decision == null) return;
        item.put("approvalStatus", code(decision, DECISIONS).toUpperCase(Locale.ROOT));
        if ("approved".equals(decision) || "rejected".equals(decision)) {
            item.put("decidedAt", time(row, "decided_at"));
            item.put("decidedBy", row.getObject("decided_by", Long.class));
            if ("approved".equals(decision)) {
                item.put("approvedBy", row.getObject("decided_by", Long.class));
                item.put("consumedAt", time(row, "consumed_at"));
            }
        }
    }
}

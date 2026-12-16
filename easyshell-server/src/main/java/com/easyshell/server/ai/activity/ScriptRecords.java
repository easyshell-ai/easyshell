package com.easyshell.server.ai.activity;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.stereotype.Component;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** Public local library metadata. A task's script_id does not identify the version it ran. */
@Component
final class ScriptRecords extends InventoryRecords {
    static final String DOMAIN = "SCRIPT";
    static final String PREFIX = "script";
    private static final Set<String> TYPES = Set.of("SHELL", "BASH", "PYTHON", "POWERSHELL", "BAT", "CMD");
    private static final Set<String> SYSTEMS = Set.of("LINUX", "WINDOWS", "MACOS", "DARWIN", "UBUNTU", "DEBIAN",
            "ALPINE", "CENTOS", "RHEL", "ROCKY", "FEDORA", "ARCH", "OPENSUSE", "SLES", "FREEBSD", "ALMALINUX");

    ScriptRecords(JdbcTemplate jdbc) {
        super(jdbc, DOMAIN, PREFIX, "script s", "s.id", null,
                "s.name,s.version,s.script_type,s.supported_os,s.created_by,s.created_at,s.updated_at");
    }

    @Override protected String condition() { return "s.is_template=FALSE AND s.is_public=TRUE"; }

    @Override
    protected Map<String, Long> counts(String scopedFrom, MapSqlParameterSource params) {
        return sql.queryForObject("""
                SELECT COUNT(*),COUNT(CASE WHEN s.version>1 THEN 1 END),
                       COUNT(CASE WHEN s.version<=0 THEN 1 END)
                """ + scopedFrom, params, (rs, n) -> Map.of("total", rs.getLong(1),
                "revised", rs.getLong(2), "unknownVersion", rs.getLong(3)));
    }

    @Override
    protected void project(ResultSet row, Map<String, Object> item, boolean detail) throws SQLException {
        long id = row.getLong("site_id");
        item.put("title", name(row.getString("name"), "Script #" + id));
        item.put("status", "LOCAL");
        item.put("source", "LOCAL_LIBRARY");
        item.put("scriptType", code(row.getString("script_type").toUpperCase(Locale.ROOT), TYPES));
        item.put("createdBy", row.getObject("created_by", Long.class));
        item.put("updatedAt", time(row, "updated_at"));
        int version = row.getInt("version");
        item.put("version", version > 0 ? version : null);
        if (!detail) return;

        var missing = new LinkedHashMap<String, String>();
        if (version <= 0) missing.put("version", "NOT_RECORDED");
        item.put("createdAt", time(row, "created_at"));
        var systems = Arrays.stream(row.getString("supported_os").split(","))
                .filter(value -> !value.isBlank()).map(value -> code(value.toUpperCase(Locale.ROOT), SYSTEMS))
                .distinct().toList();
        item.put("supportedOS", systems);
        var references = sql.query("SELECT t.id,t.created_at FROM task t WHERE t.script_id=:script AND "
                + TaskEvidence.EXECUTION + " ORDER BY t.created_at DESC,t.id DESC LIMIT :size",
                Map.of("script", id, "size", DETAIL_LIMIT + 1), (rs, index) -> {
            var task = new LinkedHashMap<String, Object>();
            String key = identifier(rs.getString("id"));
            if (key != null) task.put("ref", "task:" + key);
            task.put("createdAt", time(rs, "created_at"));
            return task;
        });
        bounded(item, "taskReferences", references, missing);
        if (!references.isEmpty()) missing.put("taskScriptVersion", "NOT_RECORDED_ON_TASK");
        partial(item, missing);
    }
}

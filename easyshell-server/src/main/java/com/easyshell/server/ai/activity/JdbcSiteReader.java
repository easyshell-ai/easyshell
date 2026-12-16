package com.easyshell.server.ai.activity;

import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.common.time.StorageTime;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;

/**
 * One row per durable business identity. All SQL fragments belong to the registering reader.
 * Values, including paging keys, are bound separately. Detail, card and search use the same visibility predicate.
 */
abstract class JdbcSiteReader implements SiteRecordReader {
    private static final Pattern KEY = Pattern.compile("[A-Za-z0-9_.-]{1,128}");
    private static final Pattern LABEL = Pattern.compile("[\\p{L}\\p{M}\\p{N} ._()（）\\[\\]#-]{1,128}");
    private static final SensitiveDataFilter REDACTION = new SensitiveDataFilter();
    protected final NamedParameterJdbcTemplate sql;
    private final String domain;
    private final String prefix;
    private final String from;
    private final String id;
    private final String timestamp;
    private final String select;

    protected JdbcSiteReader(JdbcTemplate jdbc, String domain, String prefix, String from, String id,
                             String timestamp, String columns) {
        this.sql = new NamedParameterJdbcTemplate(jdbc);
        this.domain = domain;
        this.prefix = prefix;
        this.from = " FROM " + from + " WHERE ";
        this.id = id;
        this.timestamp = timestamp;
        this.select = "SELECT " + id + " AS site_id, " + (timestamp == null ? "NULL" : timestamp)
                + " AS site_time, " + columns + this.from;
    }

    @Override public String domain() { return domain; }
    @Override public String prefix() { return prefix; }
    protected boolean textualId() { return false; }
    protected String condition() { return "1=1"; }
    protected Map<String, String> filters() { return Map.of(); }
    protected Set<String> statuses() { return Set.of(); }
    protected String hostCondition(boolean generation) { return null; }
    protected Map<String, String> missing(SiteQuery query) { return Map.of(); }
    protected abstract void project(ResultSet row, Map<String, Object> item, boolean detail) throws SQLException;

    @Override
    public Domain description() {
        var supported = new TreeSet<>(filters().keySet());
        if (hostCondition(false) != null) supported.add("host");
        if (hostCondition(true) != null) supported.add("generation");
        return new Domain(domain, prefix, List.of(timestamp == null ? "CURRENT" : "STARTED_IN_PERIOD"),
                List.copyOf(supported), statuses().stream().sorted().toList());
    }

    @Override
    public Page search(SiteReadContext context, SiteQuery query, SiteQuery.Window window, Position after) {
        if (query.groupBy() != SiteQuery.Group.NONE) throw SiteQuery.invalid("GROUP");
        if (query.basis() != (timestamp == null ? SiteQuery.Basis.CURRENT : SiteQuery.Basis.STARTED_IN_PERIOD)) {
            throw SiteQuery.invalid("BASIS");
        }
        var params = parameters(context);
        var scope = new StringBuilder("(").append(condition()).append(')');
        if (timestamp != null) {
            scope.append(" AND ").append(timestamp).append(">=:lo AND ").append(timestamp)
                    .append("<:hi AND ").append(timestamp).append("<=:asOf");
            params.addValue("lo", StorageTime.encode(window.from())).addValue("hi", StorageTime.encode(window.toExclusive()));
        }
        if (query.status() != null && !statuses().contains(query.status())) throw SiteQuery.invalid("STATUS");
        var fields = filters();
        equal(scope, params, fields, "status", query.status());
        equal(scope, params, fields, "planId", query.planId());
        equal(scope, params, fields, "probeId", query.probeId());
        equal(scope, params, fields, "operatorId", query.operatorId());
        if (query.host() != null) {
            String predicate = hostCondition(query.generation() != null);
            if (predicate == null) {
                equal(scope, params, fields, "host", query.host());
                equal(scope, params, fields, "generation", query.generation());
            } else {
                scope.append(" AND (").append(predicate).append(')');
                params.addValue("host", query.host()).addValue("generation", query.generation());
            }
        }
        String where = scope.toString();
        var counts = counts(from + where, params);
        String order = (timestamp == null ? "" : timestamp + " DESC, ") + id + " DESC";
        if (after != null) {
            params.addValue("last", key(after.id()));
            if (timestamp == null) {
                where += " AND " + id + "<:last";
            } else {
                where += " AND (" + timestamp + "<:time OR (" + timestamp + "=:time AND " + id + "<:last))";
                params.addValue("time", StorageTime.encode(after.time()));
            }
        }
        params.addValue("limit", query.limit() + 1);
        var rows = sql.query(select + where + " ORDER BY " + order + " LIMIT :limit", params,
                (rs, index) -> row(rs, false));
        var items = rows.stream().limit(query.limit()).map(Row::item).toList();
        var next = rows.size() > query.limit() ? rows.get(query.limit() - 1).position() : null;
        return new Page(counts, items, next, missing(query));
    }

    /** Additional aggregates must use the full scope, before keyset pagination. */
    protected Map<String, Long> counts(String scopedFrom, MapSqlParameterSource params) {
        return Map.of("total", sql.queryForObject("SELECT COUNT(*)" + scopedFrom, params, Long.class));
    }

    private static void equal(StringBuilder scope, MapSqlParameterSource params, Map<String, String> fields,
                              String name, Object value) {
        if (value == null) return;
        String column = fields.get(name);
        if (column == null) throw SiteQuery.invalid("FILTER");
        scope.append(" AND (").append(column).append(")=:").append(name);
        params.addValue(name, value);
    }

    @Override
    public Map<String, Object> read(SiteReadContext context, String localId) {
        var params = parameters(context).addValue("id", key(localId));
        var rows = sql.query(select + "(" + condition() + ") AND " + id + "=:id LIMIT 2", params,
                (rs, index) -> row(rs, true));
        if (rows.size() != 1 || !localId.equals(rows.get(0).position().id())) {
            throw new BusinessException(404, "SITE_RECORD_UNAVAILABLE");
        }
        return rows.get(0).item();
    }

    @Override
    public Map<String, String> visibleTitles(SiteReadContext context, Set<String> ids) {
        var titles = new LinkedHashMap<String, String>();
        summaries(context, ids).forEach((key, item) -> titles.put(key, (String) item.get("title")));
        return titles;
    }

    @Override
    public final Map<String, Map<String, Object>> summaries(SiteReadContext context, Set<String> ids) {
        if (ids.size() > SiteRecords.LABEL_BATCH_SIZE) throw SiteQuery.invalid("REFS");
        var keys = ids.stream().filter(this::valid).map(this::key).toList();
        if (keys.isEmpty()) return Map.of();
        var params = parameters(context).addValue("ids", keys);
        var rows = new LinkedHashMap<String, Map<String, Object>>();
        sql.query(select + "(" + condition() + ") AND " + id + " IN (:ids)", params, rs -> {
            var row = row(rs, false);
            String localId = row.position().id();
            if (ids.contains(localId)) rows.put(localId, row.item());
        });
        return rows;
    }

    private MapSqlParameterSource parameters(SiteReadContext context) {
        return new MapSqlParameterSource("actor", context.actor()).addValue("asOf", StorageTime.encode(context.asOf()));
    }

    private record Row(Position position, Map<String, Object> item) {}

    private Row row(ResultSet rs, boolean detail) throws SQLException {
        String localId = rs.getString("site_id");
        if (!valid(localId)) throw new IllegalStateException("Invalid site record identity: " + domain);
        var instant = StorageTime.instant(rs.getObject("site_time", LocalDateTime.class));
        var item = new LinkedHashMap<String, Object>();
        String ref = prefix + ":" + localId;
        item.put("ref", ref);
        item.put("domain", domain);
        if (instant != null) item.put("startedAt", instant.toString());
        if (detail) item.put("coverage", "COMPLETE");
        project(rs, item, detail);
        item.putIfAbsent("title", ref);
        item.putIfAbsent("status", "UNKNOWN");
        return new Row(new Position(instant, localId), item);
    }

    private boolean valid(String value) {
        if (value == null || !KEY.matcher(value).matches()) return false;
        if (textualId()) return !REDACTION.isSensitiveField(value) && value.equals(REDACTION.filter(value));
        try {
            long numeric = Long.parseLong(value);
            return numeric > 0 && Long.toString(numeric).equals(value);
        } catch (NumberFormatException invalid) {
            return false;
        }
    }

    private Object key(String raw) {
        if (!valid(raw)) throw SiteQuery.invalid("REF");
        return textualId() ? raw : Long.valueOf(raw);
    }

    protected static String label(String raw) {
        return raw != null && !raw.isBlank() && LABEL.matcher(raw).matches()
                && !REDACTION.isSensitiveField(raw) && raw.equals(REDACTION.filter(raw)) ? raw : null;
    }

    protected static String code(String raw, Set<String> allowed) {
        return raw != null && allowed.contains(raw) ? raw : "UNKNOWN";
    }

    protected static String time(ResultSet row, String column) throws SQLException {
        return StorageTime.iso(row.getObject(column, LocalDateTime.class));
    }
}

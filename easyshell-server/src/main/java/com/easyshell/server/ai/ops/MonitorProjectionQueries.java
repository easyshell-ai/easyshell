package com.easyshell.server.ai.ops;

import com.easyshell.server.common.query.ListQuery;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.monitor.model.MonitorProbe;
import com.easyshell.server.monitor.service.MonitorPassiveScope;
import com.easyshell.server.monitor.service.MonitorProbeService.Summary;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.jdbc.core.BeanPropertyRowMapper;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.function.Predicate;

import static com.easyshell.server.ai.ops.AiOpsStore.time;
import static com.easyshell.server.ai.ops.MonitorProjection.Filter;
import static com.easyshell.server.ai.ops.MonitorViews.*;

/** Read-only projections. Never join one-to-many destinations into the parent page or its count. */
@Component
class MonitorProjectionQueries {
    private final NamedParameterJdbcTemplate jdbc;
    private final AiOpsStore store;

    MonitorProjectionQueries(AiOpsStore store) {
        this.store = store;
        this.jdbc = new NamedParameterJdbcTemplate(store.jdbc);
    }

    private static final String HOST = """
            FROM ai_ops_rule_instance i JOIN ai_ops_rule r ON r.id=i.rule_id AND r.plan_id=i.plan_id
                AND r.deleted=FALSE AND i.status<>'RETIRED'
            JOIN ai_ops_plan a ON a.id=i.plan_id AND a.actor_id=:actor AND a.deleted=FALSE
            """;
    private static final String NETWORK = """
            FROM ai_ops_network_probe n JOIN ai_ops_plan a ON a.id=n.plan_id AND a.actor_id=:actor AND a.deleted=FALSE
            WHERE n.probe_id=p.id AND n.linked=TRUE
            """;
    private static final String OWNER = """
            p.created_by=:actor AND p.retired_at IS NULL AND (p.managed=FALSE OR EXISTS (
            """ + "SELECT 1 " + HOST + """
                WHERE i.probe_id=p.id
            ) OR EXISTS (
                SELECT 1 FROM ai_ops_native_monitor m JOIN ai_ops_plan a ON a.id=m.plan_id
                WHERE m.probe_id=p.id AND m.retired=FALSE AND a.deleted=FALSE AND a.actor_id=:actor
            ))
            """;
    private static final String TRIGGER = """
            t.probe_id=p.id AND t.owner_id=:actor AND t.retired=FALSE
            """;
    private static final String VISIBLE_SUB = """
            s.retired=FALSE AND
            ((s.plan_id IS NULL AND s.destination LIKE 'NOTIFY:%') OR
             (a.id IS NOT NULL AND s.destination=CONCAT('PLAN:',a.id)))
            """;
    private static final String SUB_PLAN = """
            LEFT JOIN ai_ops_plan a ON a.id=s.plan_id AND a.actor_id=:actor AND a.deleted=FALSE
            """;
    private static final String HOST_GRANT = AiOpsHostBindings.BINDING_CHANGE
            + " AND s.agent_id IS NOT NULL AND s.plan_id IS NOT NULL\n";
    private static final String BOUND_AT = """
            CASE WHEN c.action='OUT_OF_SCOPE' THEN NULL ELSE COALESCE(c.created_at,s.created_at) END AS bound_at
            """;
    private static final String NETWORK_GRANT = """
            LEFT JOIN monitor_subscription_change g ON p.kind IN ('HTTP','TCP','PING','BANDWIDTH')
                AND s.plan_id IS NOT NULL AND g.subscription_id=s.id AND g.id=(
                    SELECT MAX(h.id) FROM monitor_subscription_change h
                    WHERE h.subscription_id=s.id AND h.action IN ('AI_SUBSCRIBE','REBIND','REACTIVATE'))
                AND (g.action='AI_SUBSCRIBE' OR g.actor_id<>:actor)
            """;
    // The last collection can succeed while a threshold alarm is still open.
    private static final String STATUS = """
            CASE WHEN p.enabled=FALSE THEN 'PAUSED' WHEN (
                EXISTS (SELECT 1 FROM monitor_trigger t WHERE
            """ + TRIGGER + """
                    AND t.firing=TRUE AND t.collection_revision=p.collection_revision AND p.trigger_mode<>'SHADOW')
                OR (p.trigger_mode<>'ACTIVE' AND (p.alert_state='FIRING' OR EXISTS (
                    SELECT 1 FROM ai_ops_signal_state g
                    JOIN ai_ops_plan a ON a.id=g.plan_id AND a.actor_id=:actor AND a.deleted=FALSE
                    JOIN ai_ops_incident c ON c.id=g.incident_id AND c.plan_id=a.id AND c.actor_id=a.actor_id
                        AND c.status='FIRING' AND c.subscription_id IS NULL
                    WHERE g.probe_id=p.id AND g.probe_version=p.version AND (
                        (c.rule_id IS NULL AND c.probe_id=p.id AND c.probe_version=p.version
                            AND c.binding_version=g.binding_version AND EXISTS (
                                SELECT 1 FROM ai_ops_network_probe n WHERE n.probe_id=p.id AND n.plan_id=a.id
                                AND n.linked=TRUE AND n.link_version=g.binding_version))
                        OR (c.rule_id IS NOT NULL AND EXISTS (
                            SELECT 1 FROM ai_ops_rule_instance i JOIN ai_ops_rule r ON r.id=i.rule_id
                                AND r.plan_id=i.plan_id AND r.deleted=FALSE
                            LEFT JOIN ai_ops_fault_signal f ON f.rule_id=i.rule_id AND f.incident_id=c.id
                            WHERE i.probe_id=p.id AND i.plan_id=a.id AND i.status<>'RETIRED'
                                AND i.rule_version=g.binding_version AND f.recovered_at IS NULL
                                AND ((c.probe_id=p.id AND c.rule_id=i.rule_id AND c.probe_version=p.version
                                    AND c.binding_version=i.rule_version) OR (f.probe_id=p.id AND f.probe_version=p.version
                                    AND f.binding_version=i.rule_version))))
                    )
                )))
            ) THEN 'FIRING' ELSE COALESCE(p.last_status,'PENDING') END
            """;
    private static final String FAILURES = " IN ('FAILED','UNKNOWN','UNHEALTHY','STALE')";

    private static String legacy(String planPredicate) {
        return "(p.trigger_mode<>'ACTIVE' AND (" + (planPredicate.isEmpty()
                ? "NULLIF(TRIM(p.alert_json),'') IS NOT NULL OR " : "")
                + "EXISTS (SELECT 1 " + HOST + " WHERE i.probe_id=p.id" + planPredicate + ")"
                + " OR EXISTS (SELECT 1 " + NETWORK + planPredicate + ")))";
    }

    private static String subscription(String predicate) {
        return "EXISTS (SELECT 1 FROM monitor_subscription s " + SUB_PLAN
                + " WHERE s.trigger_id=t.id AND " + VISIBLE_SUB + predicate + ")";
    }

    private static final String RULE_COUNT = "((SELECT COUNT(*) FROM monitor_trigger t WHERE " + TRIGGER
            + ") + CASE WHEN " + legacy("") + " THEN 1 ELSE 0 END)";
    private static final String SAMPLE_TIME = """
            (CASE WHEN p.sample_revision=p.collection_revision AND p.sample_at IS NOT NULL
                    AND (o.observed_at IS NULL OR o.observed_at<=p.sample_at)
                THEN p.sample_at ELSE o.observed_at END)
            """;
    private static final String PROBE_SCOPE = """
            FROM monitor_probe p
            LEFT JOIN monitor_probe_observation o ON o.probe_id=p.id AND o.probe_version=p.version
            WHERE
            """;

    private static final String DISPLAY_TARGET = """
            COALESCE((SELECT NULLIF(a.hostname,'') FROM host_identity h JOIN agent a ON a.id=h.agent_id
                WHERE h.agent_id=p.target_agent_id AND h.active=1 AND h.generation=p.target_generation AND h.generation>0
                AND (a.lifecycle_state IS NULL OR a.lifecycle_state<>'DELETING')
                AND CAST(a.id AS BINARY(256))=CAST(h.agent_id AS BINARY(256))
                AND CAST(h.agent_id AS BINARY(256))=CAST(p.target_agent_id AS BINARY(256))
                AND CAST(p.target AS BINARY(256))=CAST(p.target_agent_id AS BINARY(256))
                AND CHAR_LENGTH(p.target)=CHAR_LENGTH(p.target_agent_id)),p.target)
            """;

    Scope pageScope(long actor, Filter filter, Map<String, String> params) {
        var scope = scope(actor, filter);
        String target = DISPLAY_TARGET;
        String sort = params.getOrDefault("grid.sort", "").strip();
        boolean sortTarget = Set.of("target", "-target").contains(sort);
        boolean searchesTarget = !normalized(filter.q()).isEmpty() || params.containsKey("grid.target")
                || params.containsKey("grid.search") || sortTarget;
        if (filter.planId() != null && searchesTarget) target = planTargets(actor, filter.planId(), scope.args());
        // Search both identifiers, but sort solely by the visible label.
        String searchableTarget = "CONCAT(" + target + ",'\n',p.target)";
        var grid = ListQuery.of(params, Map.of("probe", "p.name", "target", searchableTarget,
                "status", STATUS, "rules", RULE_COUNT),
                Map.of("value", SAMPLE_TIME, "lastRunAt", "p.last_run_at"), Set.of("status", "rules"));
        scope.args().putAll(grid.values());
        String where = scope.where();
        if (scope.args().containsKey("q")) {
            where += " AND (LOCATE(:q,LOWER(p.name))>0 OR LOCATE(:q,LOWER(p.target))>0 OR LOCATE(:q,LOWER("
                    + target + "))>0 OR " + legacy(PLAN_SEARCH) + " OR EXISTS (SELECT 1 FROM monitor_trigger t WHERE "
                    + TRIGGER + " AND " + RULE_SEARCH + "))";
        }
        String order = sortTarget ? target + (sort.startsWith("-") ? " DESC," : " ASC,") : grid.order();
        return new Scope(where + grid.where(), scope.args(), scope.priority(), order);
    }

    private static final String PLAN_SEARCH = " AND LOCATE(:q,LOWER(a.name))>0";
    private static final String RULE_SEARCH = "(LOCATE(:q,LOWER(t.name))>0 OR LOCATE(:q,LOWER(t.metric))>0 OR "
            + subscription(PLAN_SEARCH) + ")";

    // Only a plan view displays subscription ports. Reuse the endpoint parser before ordering or paging.
    private String planTargets(long actor, long planId, Map<String, Object> args) {
        var scope = scope(actor, new Filter(null, "TCP", null, null, planId, null, null, null));
        var cases = new StringBuilder();
        jdbc.query("SELECT p.id,p.target,p.config_json " + PROBE_SCOPE + scope.where() + " AND p.managed=FALSE",
                scope.args(), rs -> {
                    String host = rs.getString("target");
                    String endpoint = tcpTarget(host, rs.getString("config_json"));
                    if (Objects.equals(host, endpoint)) return;
                    String key = "endpoint" + args.size();
                    cases.append(" WHEN :").append(key).append("Id THEN :").append(key);
                    args.put(key + "Id", rs.getLong("id"));
                    args.put(key, endpoint);
                });
        return cases.isEmpty() ? DISPLAY_TARGET : "(CASE p.id" + cases + " ELSE " + DISPLAY_TARGET + " END)";
    }

    /** The same predicate selects IDs and totals. All interpolated expressions are fixed SQL fragments. */
    record Scope(String where, Map<String, Object> args, String priority, String order) {}

    Scope scope(long actor, Filter filter) {
        var args = new HashMap<String, Object>();
        args.put("actor", actor);
        var sql = new StringBuilder(OWNER);
        String priority = "";
        if (filter.probeId() != null) {
            sql.append(" AND p.id=:probe");
            args.put("probe", filter.probeId());
        }
        if (filter.kind() != null && !filter.kind().isBlank()) {
            sql.append(" AND p.kind=:kind");
            args.put("kind", filter.kind().strip().toUpperCase(Locale.ROOT));
        }
        String status = normalized(filter.status());
        if (!status.isEmpty()) sql.append(" AND (").append(switch (status) {
            case "healthy" -> STATUS + "='HEALTHY'";
            case "unhealthy" -> STATUS + FAILURES;
            case "firing" -> STATUS + "='FIRING'";
            default -> throw new BusinessException(400, "MONITOR_STATUS_INVALID");
        }).append(")");
        String rules = normalized(filter.rules());
        if (!rules.isEmpty()) {
            if (!Set.of("with", "without", "inactive").contains(rules)) {
                throw new BusinessException(400, "MONITOR_RULE_FILTER_INVALID");
            }
            sql.append(" AND ").append("without".equals(rules) ? "NOT " : "")
                    .append("(").append(legacy("")).append(" OR EXISTS (SELECT 1 FROM monitor_trigger t WHERE ")
                    .append(TRIGGER).append("))");
        }
        String q = normalized(filter.q());
        if (!q.isEmpty()) {
            args.put("q", q);
            priority = "CASE WHEN " + RULE_SEARCH + " THEN 0 ELSE 1 END,";
        }
        if (filter.planId() != null || filter.triggerId() != null || filter.subscriptionId() != null) {
            String plan = filter.planId() == null ? "" : " AND a.id=:plan";
            String sub = filter.subscriptionId() == null ? "" : " AND s.id=:subscription";
            String match = (filter.triggerId() == null ? "" : "t.id=:trigger AND ")
                    + (plan.isEmpty() && sub.isEmpty() ? "1=1" : subscription(plan + sub));
            args.put("plan", filter.planId());
            args.put("trigger", filter.triggerId());
            args.put("subscription", filter.subscriptionId());
            sql.append(" AND (");
            if (filter.triggerId() == null && sub.isEmpty()) sql.append(legacy(plan)).append(" OR ");
            sql.append("EXISTS (SELECT 1 FROM monitor_trigger t WHERE ").append(TRIGGER)
                    .append(" AND ").append(match).append("))");
            priority = "CASE WHEN " + match + " THEN 0 ELSE 1 END," + priority;
        }
        return new Scope(sql.toString(), args, priority, "");
    }

    private static String normalized(String text) {
        return text == null ? "" : text.strip().toLowerCase(Locale.ROOT);
    }

    Summary summary(long actor) {
        return jdbc.queryForObject("""
                SELECT COUNT(*),COUNT(CASE WHEN state_code<>'PAUSED' THEN 1 END),
                    COUNT(CASE WHEN state_code='HEALTHY' THEN 1 END),
                    COUNT(CASE WHEN state_code%s THEN 1 END),
                    COUNT(CASE WHEN state_code='FIRING' THEN 1 END)
                FROM (SELECT %s AS state_code FROM monitor_probe p WHERE %s) states
                """.formatted(FAILURES, STATUS, OWNER), Map.of("actor", actor),
                (rs, n) -> new Summary(rs.getLong(1), rs.getLong(2), rs.getLong(3), rs.getLong(4), rs.getLong(5)));
    }

    long count(Scope scope, Summary summary) {
        if (OWNER.equals(scope.where())) return summary.total();
        return jdbc.queryForObject("SELECT COUNT(*) " + PROBE_SCOPE + scope.where(), scope.args(), Long.class);
    }

    MonitorProbe detail(long actor, long id) {
        return jdbc.query("SELECT p.* FROM monitor_probe p WHERE p.id=:id AND " + OWNER,
                Map.of("actor", actor, "id", id), BeanPropertyRowMapper.newInstance(MonitorProbe.class))
                .stream().findFirst().orElseThrow(MonitorProjection::notFound);
    }

    record Plan(PlanChoice choice, long version, String type, Set<String> targets, Set<String> endpoints) {}

    Map<Long, Plan> plans(long actor) {
        Map<Long, Plan> plans = new LinkedHashMap<>();
        jdbc.query("""
                SELECT id,name,enabled,wake_enabled,wake_version,version,definition_json
                FROM ai_ops_plan WHERE actor_id=:actor AND deleted=FALSE ORDER BY id DESC
                """, Map.of("actor", actor), rs -> {
            var choice = new PlanChoice(rs.getLong("id"), rs.getString("name"), rs.getBoolean("enabled"),
                    rs.getBoolean("wake_enabled"), rs.getLong("wake_version"));
            JsonNode definition = parse(rs.getString("definition_json"));
            plans.put(choice.id(), new Plan(choice, rs.getLong("version"), definition.path("targetType").asText(""),
                    strings(definition.path("targetIds")), strings(definition.path("networkTargets"))));
        });
        return plans;
    }

    private static Set<String> strings(JsonNode array) {
        if (!array.isArray()) return Set.of();
        var values = new HashSet<String>();
        array.forEach(item -> values.add(item.asText()));
        return values;
    }

    private JsonNode parse(String text) {
        if (text != null && !text.isBlank()) {
            try {
                var value = store.read(text, JsonNode.class);
                if (value != null) return value;
            } catch (IllegalStateException invalid) {
                // A malformed saved contract must not break the rest of the page.
            }
        }
        return com.fasterxml.jackson.databind.node.MissingNode.getInstance();
    }

    record Source(ProbeSummary probe, String mode, boolean shellAllowed, String status, String alert, String config,
                  String primary, Map<String, String> units, Sample sample, Coverage coverage) {}

    private static final String SOURCE_FIELDS = """
            p.id,p.kind,p.enabled,p.managed,p.version,p.collection_revision,p.result_contract_json,
            p.target_agent_id,p.target_generation,p.trigger_mode,p.consume_shell_version,p.alert_json,p.interval_seconds,
            p.script_content IS NULL AS script_free,
            CASE WHEN p.kind IN ('HEARTBEAT','CLUSTER') OR p.kind IN ('HTTP','TCP','PING','BANDWIDTH') AND (p.managed=TRUE OR
                 (p.kind='HTTP' AND NULLIF(TRIM(p.alert_json),'') IS NULL)) THEN p.config_json END AS config_json
            """;

    List<Source> sources(Scope scope, int limit, long offset) {
        var args = new HashMap<>(scope.args());
        args.put("limit", limit);
        args.put("offset", offset);
        args.put("planScope", args.get("plan") != null);
        return jdbc.query("""
                SELECT p.name,p.target,p.timeout_seconds,p.last_run_at,
                       p.last_status,p.alert_state,p.retention_enabled,p.retention_days,
                       p.sample_at,p.sample_revision,p.sample_trusted,o.observed_at,
                       p.coverage_revision,p.coverage_expected,p.coverage_count,
                       CASE WHEN :planScope=TRUE AND p.kind='TCP' AND p.managed=FALSE THEN p.config_json END AS tcp_config,
                       %s AS state_code,
                """.formatted(STATUS) + SOURCE_FIELDS + PROBE_SCOPE + scope.where()
                + " ORDER BY " + scope.order() + "p.id DESC" + (limit > 0 ? " LIMIT :limit OFFSET :offset" : ""),
                args, (rs, row) -> source(rs, true));
    }

    List<Long> candidateIds(Scope scope, Set<String> agents, Set<String> clusters) {
        return jdbc.query("SELECT p.id,p.target_agent_id,p.kind,p.target " + PROBE_SCOPE + scope.where(),
                scope.args(), (rs, row) -> {
                    agents.add(rs.getString(2));
                    if ("CLUSTER".equals(rs.getString(3))) clusters.add(rs.getString(4));
                    return rs.getLong(1);
                });
    }

    Scope matchingGates(Scope scope, List<Long> ids, Predicate<Source> predicate) {
        var matches = new ArrayList<Long>();
        jdbc.query("SELECT p.target," + SOURCE_FIELDS + " FROM monitor_probe p WHERE p.id IN (:ids)",
                Map.of("ids", ids), rs -> {
                    var source = source(rs, false);
                    if (predicate.test(source)) matches.add(source.probe().id());
                });
        scope.args().put("inactive", matches);
        return new Scope(OWNER + (matches.isEmpty() ? " AND 1=0" : " AND p.id IN (:inactive)"),
                scope.args(), scope.priority(), scope.order());
    }

    private Source source(ResultSet rs, boolean display) throws SQLException {
        String kind = rs.getString("kind");
        var passive = MonitorPassiveContract.read(store, rs);
        var units = AiOpsNativeMonitors.METRICS.get(kind);
        String contract = null;
        if (units == null) {
            units = new LinkedHashMap<>();
            JsonNode metrics = parse(rs.getString("result_contract_json")).path("metrics");
            if (metrics.isArray()) {
                for (JsonNode metric : metrics) {
                    String key = metric.path("key").asText("");
                    String unit = metric.path("unit").asText("");
                    if (!key.isBlank() && key.length() <= 64 && unit.length() <= 32) units.put(key, unit);
                }
            }
            if (!units.isEmpty()) {
                contract = store.json(Map.of("metrics", units.entrySet().stream()
                        .map(e -> Map.of("key", e.getKey(), "unit", e.getValue())).toList()));
            } else {
                units.put("value", "");
            }
        }
        String primary = switch (kind) {
            case "HTTP" -> "response_ms";
            case "TCP" -> "success_percent";
            case "PING" -> "packet_loss_percent";
            case "BANDWIDTH" -> "mbps";
            default -> units.keySet().iterator().next();
        };
        String target = rs.getString("target");
        if (display && "TCP".equals(kind)) target = tcpTarget(target, rs.getString("tcp_config"));
        var probe = new ProbeSummary(rs.getLong("id"), display ? rs.getString("name") : null, kind, rs.getBoolean("enabled"),
                target, display ? rs.getInt("interval_seconds") : 0, display ? rs.getInt("timeout_seconds") : 0,
                display ? time(rs, "last_run_at") : null, display ? rs.getString("last_status") : null,
                display ? rs.getString("alert_state") : null,
                rs.getBoolean("managed"), rs.getLong("version"), rs.getLong("collection_revision"), contract,
                rs.getString("target_agent_id"), rs.getObject("target_generation", Long.class),
                display && rs.getBoolean("retention_enabled"), display ? rs.getInt("retention_days") : 0,
                passive == null ? null : passive.aggregation());
        boolean allowed = "SHELL".equals(kind) && !probe.managed()
                && Objects.equals(rs.getObject("consume_shell_version", Long.class), probe.collectionRevision());
        return new Source(probe, rs.getString("trigger_mode"), allowed, display ? rs.getString("state_code") : null, rs.getString("alert_json"),
                rs.getString("config_json"), primary, units, display ? sample(rs, probe.collectionRevision()) : null,
                display && passive != null ? coverage(rs, probe) : null);
    }

    // Plan subscriptions need the actual port. Keep raw config private and the bare host for native scope checks.
    private String tcpTarget(String host, String config) {
        var port = parse(config).path("port");
        if (host == null || !port.isIntegralNumber() || !port.canConvertToInt()) return host;
        try {
            String authority = host.contains(":") ? "[" + host + "]" : host;
            return AiOpsNetworkEndpoint.parse(authority + ":" + port.intValue()).value();
        } catch (BusinessException invalid) {
            return host;
        }
    }

    record Sample(LocalDateTime at, boolean trusted) {}

    private static Sample sample(ResultSet rs, long revision) throws SQLException {
        var at = Objects.equals(rs.getObject("sample_revision", Long.class), revision) ? time(rs, "sample_at") : null;
        var observed = time(rs, "observed_at");
        // Equal timestamps do not prove that an ordinary reading was the trusted observation.
        if (observed != null && (at == null || observed.isAfter(at))) return new Sample(observed, true);
        return at == null ? null : new Sample(at, rs.getBoolean("sample_trusted"));
    }

    record Coverage(int expected, int covered) {}

    private static Coverage coverage(ResultSet rs, ProbeSummary probe) throws SQLException {
        // The latest window may be partial or missing even when the last valid sample is older.
        if (!Objects.equals(rs.getObject("coverage_revision", Long.class), probe.collectionRevision())) return null;
        Integer expected = rs.getObject("coverage_expected", Integer.class);
        Integer covered = rs.getObject("coverage_count", Integer.class);
        if (expected == null || covered == null || covered < 0 || covered > expected
                || "HEARTBEAT".equals(probe.kind()) && expected != 1) return null;
        return new Coverage(expected, covered);
    }

    Map<Long, List<TrendBucket>> trends(List<Source> sources, Map<Long, List<RuleView>> rules) {
        var result = new HashMap<Long, List<TrendBucket>>();
        Map<String, Set<Long>> byMetric = new HashMap<>();
        for (var source : sources) {
            long id = source.probe().id();
            byMetric.computeIfAbsent(source.primary(), k -> new HashSet<>()).add(id);
            for (var rule : rules.get(id)) {
                if (rule.metric() != null && source.units().containsKey(rule.metric())) {
                    byMetric.computeIfAbsent(rule.metric(), k -> new HashSet<>()).add(id);
                }
            }
        }
        var predicates = new StringJoiner(" OR ");
        var args = new HashMap<String, Object>();
        int index = 0;
        for (var entry : byMetric.entrySet()) {
            predicates.add("(b.probe_id IN (:ids" + index + ") AND b.metric_key=:metric" + index + ")");
            args.put("ids" + index, entry.getValue());
            args.put("metric" + index, entry.getKey());
            index++;
        }
        var now = LocalDateTime.now();
        args.put("start", now.minusHours(6).truncatedTo(ChronoUnit.HOURS));
        args.put("end", now);
        jdbc.query("""
                SELECT b.probe_id,b.metric_key,b.latest_value,b.unit,b.last_at
                FROM monitor_probe_trend b JOIN monitor_probe p ON p.id=b.probe_id AND p.version=b.probe_version
                WHERE b.bucket_start BETWEEN :start AND :end AND (%s)
                ORDER BY b.probe_id,b.bucket_start
                """.formatted(predicates), args, rs -> {
            result.computeIfAbsent(rs.getLong("probe_id"), k -> new ArrayList<>()).add(new TrendBucket(
                    rs.getString("metric_key"), rs.getDouble("latest_value"), rs.getString("unit"), time(rs, "last_at")));
        });
        return result;
    }

    record Link(long probeId, Long ruleId, long version, boolean enabled, long planId, long bindingVersion,
                String agent, Long generation, boolean owned, String endpoint, String reason, Long signalVersion,
                Long incidentId, boolean firing, LocalDateTime firedAt, LocalDateTime probeCreated) {}

    /** One host instance or several external plan links can consume the condition stored on a legacy probe. */
    Map<Long, List<Link>> links(long actor, Collection<Long> ids) {
        var result = new HashMap<Long, List<Link>>();
        jdbc.query("""
                SELECT b.*,p.created_at AS probe_created,g.plan_version,c.id AS incident,c.status AS incident_status,c.started_at,
                       f.recovered_at AS member_recovery
                FROM (
                    SELECT i.probe_id,i.plan_id,i.rule_id,r.version,r.enabled,i.rule_version AS binding_version,
                           i.agent_id,i.generation,TRUE AS owned,NULL AS endpoint,
                           CASE WHEN r.probe_revision<>i.rule_version THEN 'REVISION_CHANGED'
                                WHEN k.rule_id IS NOT NULL AND (d.decided_at IS NULL OR d.status<>'approved'
                                    OR d.decided_by IS NULL OR d.decided_by<>:actor OR d.submitted_by<>:actor
                                    OR d.source<>'ai_ops_collector') THEN 'APPROVAL_REQUIRED'
                                WHEN i.status<>'ACTIVE' THEN 'INSTANCE_PAUSED' END AS reason,
                           k.probes_json
                """ + HOST + """
                    LEFT JOIN ai_ops_collector_consent k ON k.rule_id=r.id AND k.plan_id=r.plan_id
                    LEFT JOIN dispatch_confirmation d ON d.pending_task_id=k.pending_task_id
                    WHERE i.probe_id IN (:ids)
                    UNION ALL
                    SELECT n.probe_id,n.plan_id,NULL,COALESCE(m.version,p.version),COALESCE(m.desired_enabled,TRUE),
                           n.link_version,n.agent_id,n.generation,p.managed,COALESCE(m.endpoint,u.endpoint),
                           CASE WHEN p.managed=TRUE AND (m.probe_id IS NULL OR m.probe_version<>p.version
                                    OR n.agent_id IS NOT NULL OR n.generation IS NOT NULL) THEN 'REVISION_CHANGED'
                                WHEN u.probe_id IS NOT NULL AND u.probe_version<>p.version THEN 'REVISION_CHANGED' END,
                           NULL
                    FROM ai_ops_network_probe n JOIN ai_ops_plan a ON a.id=n.plan_id AND a.actor_id=:actor AND a.deleted=FALSE
                    JOIN monitor_probe p ON p.id=n.probe_id
                    LEFT JOIN ai_ops_native_monitor m ON m.probe_id=n.probe_id AND m.plan_id=n.plan_id AND m.retired=FALSE
                    LEFT JOIN ai_ops_network_reuse u ON u.probe_id=n.probe_id AND u.plan_id=n.plan_id
                    WHERE n.probe_id IN (:ids) AND n.linked=TRUE
                ) b JOIN monitor_probe p ON p.id=b.probe_id AND p.trigger_mode<>'ACTIVE'
                LEFT JOIN ai_ops_signal_state g ON g.plan_id=b.plan_id AND g.probe_id=b.probe_id
                LEFT JOIN ai_ops_incident c ON c.id=g.incident_id AND c.actor_id=:actor AND c.plan_id=b.plan_id
                    AND c.subscription_id IS NULL AND c.status IN ('FIRING','RECOVERED')
                    AND g.probe_version=p.version AND g.binding_version=b.binding_version
                    AND ((c.probe_id=b.probe_id AND c.probe_version=p.version AND c.binding_version=b.binding_version
                        AND (c.rule_id=b.rule_id OR (c.rule_id IS NULL AND b.rule_id IS NULL)))
                        OR EXISTS (SELECT 1 FROM ai_ops_fault_signal fs WHERE fs.incident_id=c.id AND fs.rule_id=b.rule_id
                            AND fs.probe_id=b.probe_id AND fs.probe_version=p.version AND fs.binding_version=b.binding_version))
                LEFT JOIN ai_ops_fault_signal f ON f.incident_id=c.id AND f.rule_id=b.rule_id
                ORDER BY b.probe_id,b.plan_id
                """, Map.of("ids", ids, "actor", actor), rs -> {
            long id = rs.getLong("probe_id");
            String agent = rs.getString("agent_id");
            Long generation = rs.getObject("generation", Long.class);
            String reason = rs.getString("reason");
            String grants = rs.getString("probes_json");
            if (grants != null && !granted(parse(grants), id, agent, generation)) reason = "APPROVAL_REQUIRED";
            result.computeIfAbsent(id, k -> new ArrayList<>()).add(new Link(id, rs.getObject("rule_id", Long.class),
                    rs.getLong("version"), rs.getBoolean("enabled"), rs.getLong("plan_id"),
                    rs.getLong("binding_version"), agent, generation, rs.getBoolean("owned"), rs.getString("endpoint"),
                    reason, rs.getObject("plan_version", Long.class), rs.getObject("incident", Long.class),
                    "FIRING".equals(rs.getString("incident_status")) && time(rs, "member_recovery") == null,
                    time(rs, "started_at"), time(rs, "probe_created")));
        });
        return result;
    }

    private boolean granted(JsonNode grants, long id, String agent, Long generation) {
        if (grants.isArray()) for (var grant : grants) {
            if (grant.path("probeId").asLong() == id && Objects.equals(grant.path("agentId").asText(), agent)
                    && Objects.equals(grant.path("generation").asLong(), generation)) return true;
        }
        return false;
    }

    record Host(long generation, String hostname, Map<String, LocalDateTime> joinedAt) {
        boolean covers(Set<String> clusters, LocalDateTime boundAt) {
            if (boundAt == null) return false;
            // Any surviving membership in the plan can carry the original grant.
            for (String cluster : clusters) {
                var joined = joinedAt.get(cluster);
                if (joined != null && !joined.isAfter(boundAt)) return true;
            }
            return false;
        }
    }

    Map<String, Host> hosts(Set<String> agents) {
        var result = new HashMap<String, Host>();
        if (!agents.isEmpty()) jdbc.query("""
                SELECT h.agent_id,h.generation,a.hostname,m.cluster_id,m.created_at AS joined_at
                FROM host_identity h JOIN agent a ON a.id=h.agent_id
                LEFT JOIN cluster_agent m ON m.agent_id=h.agent_id
                    AND CAST(m.agent_id AS BINARY(256))=CAST(h.agent_id AS BINARY(256))
                WHERE h.active=1 AND h.generation>0 AND h.agent_id IN (:agents)
                    AND (a.lifecycle_state IS NULL OR a.lifecycle_state<>'DELETING')
                    AND CAST(a.id AS BINARY(256))=CAST(h.agent_id AS BINARY(256))
                """, Map.of("agents", agents), rs -> {
            long generation = rs.getLong("generation");
            String hostname = rs.getString("hostname");
            var host = result.computeIfAbsent(rs.getString("agent_id"), k -> new Host(generation, hostname, new HashMap<>()));
            String cluster = rs.getString("cluster_id");
            if (cluster != null) {
                // As in AiOpsMembership, undated rows predate timestamped membership writes.
                host.joinedAt().put(cluster, Objects.requireNonNullElse(time(rs, "joined_at"), LocalDateTime.MIN));
            }
        });
        return result;
    }

    record Cluster(int expected, Set<String> agents) {
        boolean available() { return expected <= MonitorPassiveScope.MAX_MEMBERS && !agents.isEmpty(); }
    }

    Map<String, Cluster> clusters(Set<String> selected, Collection<Plan> plans) {
        if (selected.isEmpty()) return Map.of();
        var targets = new HashSet<>(selected);
        for (var plan : plans) {
            if ("cluster".equals(plan.type()) && !Collections.disjoint(selected, plan.targets())) targets.addAll(plan.targets());
        }
        var ids = new HashSet<Long>();
        for (String target : targets) {
            try {
                long id = Long.parseLong(target);
                if (id > 0 && Long.toString(id).equals(target)) ids.add(id);
            } catch (NumberFormatException ignored) {
                // A malformed target has no addressable cluster.
            }
        }
        if (ids.isEmpty()) return Map.of();
        var result = new HashMap<String, Cluster>();
        jdbc.query("""
                SELECT m.cluster_id,m.agent_id,m.expected,h.agent_id AS identity_id,a.id AS host_id
                FROM (
                    SELECT cluster_id,agent_id,COUNT(*) OVER (PARTITION BY cluster_id) AS expected,
                           ROW_NUMBER() OVER (PARTITION BY cluster_id ORDER BY agent_id) AS pos
                    FROM cluster_agent WHERE cluster_id IN (:ids)
                ) m JOIN cluster c ON c.id=m.cluster_id
                LEFT JOIN host_identity h ON h.agent_id=m.agent_id AND h.active=1 AND h.generation>0
                LEFT JOIN agent a ON a.id=h.agent_id AND (a.lifecycle_state IS NULL OR a.lifecycle_state<>'DELETING')
                WHERE m.pos<=:limit
                """, Map.of("ids", ids, "limit", MonitorPassiveScope.MAX_MEMBERS + 1), rs -> {
            int expected = rs.getInt("expected");
            var cluster = result.computeIfAbsent(rs.getString("cluster_id"), k -> new Cluster(expected, new HashSet<>()));
            String id = rs.getString("agent_id");
            if (id.equals(rs.getString("identity_id")) && id.equals(rs.getString("host_id"))) cluster.agents().add(id);
        });
        return result;
    }

    Map<Long, Long> triggerCounts(long actor, Collection<Long> ids) {
        var result = new HashMap<Long, Long>();
        jdbc.query("""
                SELECT probe_id,COUNT(*) FROM monitor_trigger
                WHERE probe_id IN (:ids) AND owner_id=:actor AND retired=FALSE GROUP BY probe_id
                """, Map.of("actor", actor, "ids", ids), rs -> {
            result.put(rs.getLong(1), rs.getLong(2));
        });
        return result;
    }

    Map<Long, Set<Long>> triggerPlans(long actor, Collection<Long> ids) {
        var result = new HashMap<Long, Set<Long>>();
        jdbc.query("""
                SELECT DISTINCT t.probe_id,a.id FROM monitor_trigger t JOIN monitor_subscription s ON s.trigger_id=t.id
                JOIN ai_ops_plan a ON a.id=s.plan_id AND a.actor_id=:actor AND a.deleted=FALSE
                WHERE t.probe_id IN (:ids) AND t.owner_id=:actor AND t.retired=FALSE
                    AND s.retired=FALSE AND s.destination=CONCAT('PLAN:',a.id)
                """, Map.of("actor", actor, "ids", ids), rs -> {
            result.computeIfAbsent(rs.getLong(1), k -> new HashSet<>()).add(rs.getLong(2));
        });
        return result;
    }

    record Trigger(long probeId, long id, long version, long revision, String name, String metric, String unit,
                   String comparator, double threshold, int consecutive, Double recoveryThreshold, int recoveryConsecutive,
                   boolean enabled, boolean firing, boolean recovering, LocalDateTime lastFiredAt, Integer windowSeconds) {}

    private static final String TRIGGER_FIELDS = """
            t.probe_id,t.id,t.version,t.collection_revision,t.name,t.metric,t.unit,t.comparator,t.threshold,
            t.consecutive,t.recovery_threshold,t.recovery_consecutive,t.enabled,t.firing,t.clear_count,t.last_fired_at,t.window_seconds
            """;

    List<Trigger> triggers(Scope scope, Collection<Long> ids, int limit, long offset) {
        var args = new HashMap<>(scope.args());
        args.put("ids", ids);
        args.put("limit", limit);
        args.put("offset", offset);
        String where = " WHERE t.probe_id IN (:ids) AND t.owner_id=:actor AND t.retired=FALSE";
        // Rank only the page's trigger IDs, before expanding subscriptions. Deep links take precedence in the preview.
        String query = limit == 0 ? """
                SELECT %s FROM (
                    SELECT t.id,ROW_NUMBER() OVER (PARTITION BY t.probe_id ORDER BY %s t.id DESC) AS pos
                    FROM monitor_trigger t %s
                ) ranked JOIN monitor_trigger t ON t.id=ranked.id
                WHERE ranked.pos<=:preview ORDER BY t.probe_id,ranked.pos
                """.formatted(TRIGGER_FIELDS, scope.priority(), where)
                : "SELECT " + TRIGGER_FIELDS + " FROM monitor_trigger t" + where + " ORDER BY t.id DESC LIMIT :limit OFFSET :offset";
        args.put("preview", MonitorProjection.PREVIEW);
        return jdbc.query(query, args, (rs, row) -> new Trigger(rs.getLong("probe_id"), rs.getLong("id"),
                rs.getLong("version"), rs.getLong("collection_revision"), rs.getString("name"),
                rs.getString("metric"), rs.getString("unit"), rs.getString("comparator"), rs.getDouble("threshold"),
                rs.getInt("consecutive"), rs.getObject("recovery_threshold", Double.class),
                rs.getInt("recovery_consecutive"), rs.getBoolean("enabled"), rs.getBoolean("firing"),
                rs.getBoolean("firing") && rs.getInt("clear_count") > 0, time(rs, "last_fired_at"),
                rs.getObject("window_seconds", Integer.class)));
    }

    record NetworkGrant(long owner, long binding, MonitorAiBinding.Grant grant) {
        boolean current(AiOpsStore store, Plan plan, ProbeSummary probe, String metric) {
            return grant != null && grant.allowed(store, owner, plan.choice().id(), plan.endpoints(), binding,
                    metric, probe.id(), probe.version());
        }
    }

    private static NetworkGrant grant(long owner, ResultSet rs) throws SQLException {
        if (rs.getObject("grant_actor") == null) return null;
        // Only an owner rebind removes the pin. A foreign change supplies neither a grant nor a release.
        var grant = "AI_SUBSCRIBE".equals(rs.getString("grant_action"))
                ? new MonitorAiBinding.Grant(rs.getLong("grant_actor"), rs.getString("grant_snapshot")) : null;
        return new NetworkGrant(owner, rs.getLong("binding_revision"), grant);
    }

    record Destination(long id, long version, String destination, Long planId, boolean enabled, String metric,
                       String agent, Long generation, Long incidentId, NetworkGrant grant, LocalDateTime boundAt) {}

    Map<Long, List<Destination>> destinations(long actor, List<Trigger> triggers) {
        var result = new HashMap<Long, List<Destination>>();
        if (triggers.isEmpty()) return result;
        jdbc.query("""
                SELECT s.trigger_id,s.id,s.version,s.destination,s.plan_id,s.enabled,s.authorized_metric,
                       s.agent_id,s.generation,i.id AS incident,s.binding_revision,
                       g.actor_id AS grant_actor,g.action AS grant_action,
                       CASE WHEN g.actor_id=:actor THEN g.snapshot_json END AS grant_snapshot,
                """ + BOUND_AT + """
                FROM monitor_subscription s JOIN monitor_trigger t ON t.id=s.trigger_id
                JOIN monitor_probe p ON p.id=t.probe_id AND p.created_by=t.owner_id AND t.owner_id=:actor
                """ + SUB_PLAN + HOST_GRANT + NETWORK_GRANT + """
                LEFT JOIN ai_ops_incident i ON i.id=s.incident_id AND i.actor_id=:actor AND i.plan_id=a.id
                    AND i.probe_id=t.probe_id AND i.subscription_id=s.id AND i.binding_revision=s.binding_revision
                    AND i.trigger_id=t.id AND i.trigger_episode=t.episode
                    AND i.status IN ('FIRING','RECOVERED')
                WHERE s.trigger_id IN (:ids) AND
                """ + VISIBLE_SUB + " ORDER BY s.trigger_id,s.id",
                Map.of("actor", actor, "ids", triggers.stream().map(Trigger::id).toList()), rs -> {
            result.computeIfAbsent(rs.getLong("trigger_id"), k -> new ArrayList<>()).add(new Destination(
                    rs.getLong("id"), rs.getLong("version"), rs.getString("destination"),
                    rs.getObject("plan_id", Long.class), rs.getBoolean("enabled"), rs.getString("authorized_metric"),
                    rs.getString("agent_id"), rs.getObject("generation", Long.class), rs.getObject("incident", Long.class),
                    grant(actor, rs), time(rs, "bound_at")));
        });
        return result;
    }

    record Gate(String metric, Long planId, String agent, Long generation, boolean blocked, NetworkGrant grant,
                LocalDateTime boundAt) {}

    /** Collapse thresholds and destinations to distinct scope checks. Only exact host membership and the
     * saved JSON contracts still need interpretation in Java, identical to the visible rule projection. */
    Map<Long, List<Gate>> gates(long actor, Collection<Long> ids) {
        var result = new HashMap<Long, List<Gate>>();
        // Every grouped grant must be covered. Preserve an explicit OUT_OF_SCOPE null even beside a newer grant.
        jdbc.query("""
                SELECT checks.*,auth.actor_id AS grant_actor,auth.action AS grant_action,
                       CASE WHEN auth.actor_id=:actor THEN auth.snapshot_json END AS grant_snapshot FROM (
                SELECT t.probe_id,t.metric,s.plan_id,s.agent_id,s.generation,s.binding_revision,g.id AS grant_id,
                       CASE WHEN COUNT(s.bound_at)=COUNT(s.id) THEN MIN(s.bound_at) END AS bound_at,
                       MAX(CASE WHEN t.enabled=FALSE OR t.collection_revision<>p.collection_revision
                            OR t.comparator NOT IN ('GT','GTE','LT','LTE','EQ','NE') OR s.id IS NULL OR s.enabled=FALSE
                            OR s.plan_enabled=FALSE OR s.wake_enabled=FALSE
                            OR CAST(s.authorized_metric AS BINARY(256))<>CAST(t.metric AS BINARY(256))
                            OR (p.kind IN ('CLUSTER','HEARTBEAT') AND (t.unit IS NULL OR t.unit<>'%'))
                            OR (p.target_agent_id IS NULL AND (s.agent_id IS NOT NULL OR s.generation IS NOT NULL))
                            OR (p.target_agent_id IS NOT NULL AND
                                (s.agent_id IS NULL OR s.generation IS NULL OR s.generation<>p.target_generation OR
                                 CAST(s.agent_id AS BINARY(256))<>CAST(p.target_agent_id AS BINARY(256))))
                            THEN 1 ELSE 0 END) AS blocked
                FROM monitor_trigger t JOIN monitor_probe p ON p.id=t.probe_id
                LEFT JOIN (
                    SELECT s.id,s.trigger_id,s.enabled,s.authorized_metric,s.plan_id,s.binding_revision,
                           s.agent_id,s.generation,a.enabled AS plan_enabled,a.wake_enabled,
                """ + BOUND_AT + """
                    FROM monitor_subscription s
                """ + SUB_PLAN + HOST_GRANT + " WHERE " + VISIBLE_SUB + """
                ) s ON s.trigger_id=t.id
                """ + NETWORK_GRANT + """
                WHERE t.owner_id=:actor AND t.retired=FALSE AND t.probe_id IN (:ids)
                GROUP BY t.probe_id,t.metric,s.plan_id,s.agent_id,s.generation,s.binding_revision,g.id
                ) checks LEFT JOIN monitor_subscription_change auth ON auth.id=checks.grant_id
                """, Map.of("ids", ids, "actor", actor), rs -> {
            result.computeIfAbsent(rs.getLong("probe_id"), k -> new ArrayList<>()).add(new Gate(
                    rs.getString("metric"), rs.getObject("plan_id", Long.class), rs.getString("agent_id"),
                    rs.getObject("generation", Long.class), rs.getBoolean("blocked"), grant(actor, rs), time(rs, "bound_at")));
        });
        return result;
    }
}

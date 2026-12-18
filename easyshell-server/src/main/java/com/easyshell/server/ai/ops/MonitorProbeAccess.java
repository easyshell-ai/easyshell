package com.easyshell.server.ai.ops;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.monitor.model.MonitorProbe;
import com.easyshell.server.monitor.service.MonitorProbeService;
import org.springframework.jdbc.core.BeanPropertyRowMapper;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.util.*;

import static com.easyshell.server.ai.ops.MonitorTriggerPolicy.*;

/** Owner-scoped compatibility API and the common retirement guard for both delete routes. */
@Service
public class MonitorProbeAccess {
    private final MonitorProjectionQueries queries;
    private final AiOpsStore store;
    private final MonitorTriggerPolicy policy;
    private final NamedParameterJdbcTemplate jdbc;

    MonitorProbeAccess(MonitorProjectionQueries queries, AiOpsStore store, AiOpsTargets targets) {
        this.queries = queries;
        this.store = store;
        this.policy = new MonitorTriggerPolicy(store, targets);
        this.jdbc = new NamedParameterJdbcTemplate(store.jdbc);
    }

    public boolean ownsPlan(Object principal, long id) {
        return principal instanceof Long actor && store.optional("""
                SELECT id FROM ai_ops_plan WHERE id=? AND actor_id=? AND deleted=FALSE
                """, (rs, n) -> rs.getLong(1), id, actor).isPresent();
    }

    public MonitorProbeService.Summary summary(long actor) {
        policy.active(actor);
        return queries.summary(actor);
    }

    public List<MonitorProbe> list(long actor) {
        var scope = scope(actor, null);
        return jdbc.query("SELECT p.* FROM monitor_probe p WHERE " + scope.where() + " ORDER BY p.id DESC",
                scope.args(), BeanPropertyRowMapper.newInstance(MonitorProbe.class));
    }

    public void readable(long actor, long id) {
        var scope = scope(actor, id);
        if (jdbc.queryForList("SELECT p.id FROM monitor_probe p WHERE " + scope.where(), scope.args(), Long.class)
                .isEmpty()) throw MonitorProjection.notFound();
    }

    private MonitorProjectionQueries.Scope scope(long actor, Long id) {
        policy.active(actor);
        return queries.scope(actor, new MonitorProjection.Filter(null, null, null, null, null, id, null, null));
    }

    public void checkInput(long actor, MonitorProbeService.ProbeInput input) {
        policy.active(actor);
        if (input != null && "SHELL".equalsIgnoreCase(Objects.toString(input.kind(), "").strip())) {
            String agent = Objects.toString(input.targetAgentId(), "").strip();
            if (agent.isEmpty() || !queries.hosts(Set.of(agent)).containsKey(agent)) throw conflict("TARGET_CHANGED");
        }
    }

    public void editable(long actor, long id, MonitorProbeService.ProbeInput input) {
        checkInput(actor, input);
        var source = policy.lock(actor, id);
        if ("CLUSTER".equals(source.kind()) || "HEARTBEAT".equals(source.kind())) throw conflict("PROBE_PASSIVE");
        if (input != null && !Objects.equals(input.alertJson(), source.alert())) {
            var destinations = policy.notifications(input.alertJson());
            if (!destinations.isEmpty() && store.jdbc.queryForList("""
                    SELECT s.destination FROM monitor_trigger t JOIN monitor_subscription s ON s.trigger_id=t.id
                    WHERE t.probe_id=? AND t.retired=FALSE AND s.retired=FALSE AND s.plan_id IS NULL
                    """, String.class, id).stream().anyMatch(destinations::contains)) {
                throw conflict("LEGACY_DESTINATION");
            }
        }
    }

    public void manual(long actor, long id) {
        policy.active(actor);
        policy.lock(actor, id);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public long runnableVersion(long actor, long id) {
        policy.active(actor);
        var source = policy.lock(actor, id);
        if ("CLUSTER".equals(source.kind()) || "HEARTBEAT".equals(source.kind())) throw conflict("PROBE_PASSIVE");
        policy.current(source);
        return source.version();
    }

    public record Impact(String token, long ruleCount, long planCount, boolean canRetire, Long adoptionTriggerId) {}

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Impact impact(long actor, long id) {
        policy.active(actor);
        var source = policy.lock(actor, id);
        return preview(actor, source);
    }

    Impact preview(long actor, Source source) {
        long id = source.id();
        var links = queries.links(actor, List.of(id)).getOrDefault(id, List.of());
        var plans = new HashSet<>(queries.triggerPlans(actor, List.of(id)).getOrDefault(id, Set.of()));
        links.forEach(link -> plans.add(link.planId()));
        boolean legacy = !"ACTIVE".equals(source.mode())
                && (!links.isEmpty() || source.alert() != null && !source.alert().isBlank());
        long count = queries.triggerCounts(actor, List.of(id)).getOrDefault(id, 0L) + (legacy ? 1 : 0);
        boolean allowed = count == 0 && "LEGACY".equals(source.mode()) && !referenced(id);
        // Include retired associations too: attach-then-remove must invalidate an old confirmation.
        var stamp = store.jdbc.queryForMap("""
                SELECT (SELECT COALESCE(MAX(t.id),0) FROM monitor_trigger t WHERE t.probe_id=p.id) AS last_trigger,
                    (SELECT COALESCE(SUM(n.link_version),0) FROM ai_ops_network_probe n WHERE n.probe_id=p.id) AS links,
                    p.trigger_cutover_run_id,p.retention_enabled,p.retention_days
                FROM monitor_probe p WHERE p.id=?
                """, id);
        Long mapping = null;
        if ("ACTIVE".equals(source.mode())) {
            mapping = adoptionTrigger(actor, source);
            // Bind a freeze to the exact set of rules and subscriptions, even when counts are unchanged.
            stamp.put("bindings", store.jdbc.queryForList("""
                    SELECT t.id AS rule_id,t.version AS rule_version,s.id AS binding_id,s.version AS binding_version
                    FROM monitor_trigger t LEFT JOIN monitor_subscription s ON s.trigger_id=t.id
                    WHERE t.probe_id=? AND t.retired=FALSE ORDER BY t.id,s.id
                    """, id));
        }
        String token = digest(store.json(List.of(actor, id, source.version(), source.revision(), source.mode(),
                stamp, allowed, new TreeSet<>(plans))));
        return new Impact(token, count, plans.size(), allowed, mapping);
    }

    Long adoptionTrigger(long actor, Source source) {
        return store.optional("""
                SELECT c.trigger_id FROM monitor_trigger_change c JOIN monitor_trigger t ON t.id=c.trigger_id
                WHERE c.actor_id=? AND c.action='ADOPT_SHADOW' AND t.probe_id=? AND t.owner_id=?
                    AND t.collection_revision=? ORDER BY c.id DESC LIMIT 1
                """, (rs, n) -> rs.getLong(1), actor, source.id(), actor, source.revision()).orElse(null);
    }

    private boolean referenced(long id) {
        // Never rely on visible counts for write authorization. Hidden and disabled references still protect data.
        return jdbc.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM monitor_probe WHERE id=:id AND alert_state='FIRING')
                    OR EXISTS(SELECT 1 FROM monitor_trigger WHERE probe_id=:id AND retired=FALSE)
                    OR EXISTS(SELECT 1 FROM monitor_trigger t JOIN monitor_subscription s ON s.trigger_id=t.id
                        WHERE t.probe_id=:id AND s.retired=FALSE)
                    OR EXISTS(SELECT 1 FROM ai_ops_network_probe WHERE probe_id=:id AND linked=TRUE)
                    OR EXISTS(SELECT 1 FROM ai_ops_native_monitor WHERE probe_id=:id AND retired=FALSE)
                    OR EXISTS(SELECT 1 FROM ai_ops_rule_instance WHERE probe_id=:id AND status<>'RETIRED')
                    OR EXISTS(SELECT 1 FROM ai_ops_incident WHERE probe_id=:id AND status='FIRING')
                    OR EXISTS(SELECT 1 FROM monitor_probe_run WHERE probe_id=:id AND
                        (status='RUNNING' OR evaluation_state IN ('PENDING','FAILED')
                         OR dispatch_state IN ('LEGACY','UNBOUND','BOUND','UNKNOWN')))
                    OR EXISTS(SELECT 1 FROM monitor_trigger t JOIN monitor_subscription s ON s.trigger_id=t.id
                        JOIN monitor_delivery d ON d.subscription_id=s.id
                        WHERE t.probe_id=:id AND d.status IN ('PENDING','FAILED','SENDING','UNKNOWN'))
                """, Map.of("id", id), Boolean.class);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void retire(long actor, long id, String token) {
        if (token == null || token.isBlank()) throw invalid("IMPACT_TOKEN");
        retireChecked(actor, id, token);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void delete(long actor, long id) {
        retireChecked(actor, id, null);
    }

    private void retireChecked(long actor, long id, String token) {
        policy.active(actor);
        boolean retired = store.optional("""
                SELECT retired_at FROM monitor_probe WHERE id=? AND created_by=? AND managed=FALSE FOR UPDATE
                """, (rs, n) -> rs.getTimestamp(1) != null, id, actor).orElseThrow(MonitorProjection::notFound);
        if (retired) return;
        var impact = preview(actor, policy.lock(actor, id));
        if (!impact.canRetire() || token != null && !token.equals(impact.token())) throw conflict("IMPACT_CHANGED");
        store.jdbc.update("""
                UPDATE monitor_probe SET enabled=FALSE,retired_at=CURRENT_TIMESTAMP(6),next_run_at=NULL,
                    consume_shell_version=NULL,version=version+1,updated_at=CURRENT_TIMESTAMP(6) WHERE id=?
                """, id);
    }
}

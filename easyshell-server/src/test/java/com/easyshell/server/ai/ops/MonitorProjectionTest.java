package com.easyshell.server.ai.ops;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.monitor.service.MonitorProbeService.Summary;
import com.easyshell.server.security.ActiveUser;
import com.easyshell.server.support.TemplateH2Database;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static com.easyshell.server.ai.ops.MonitorViews.*;
import static org.assertj.core.api.Assertions.*;

class MonitorProjectionTest {
    private static final ActiveUser USER = new ActiveUser(41L, "owner");
    private static final ActiveUser OTHER = new ActiveUser(42L, "other");
    private static final String STATUS = "{\"metric\":\"status_code\",\"comparator\":\"GTE\",\"threshold\":500}";
    private static final LocalDateTime NOW = LocalDateTime.now().minusMinutes(5).withNano(123456000);
    private final AtomicInteger connections = new AtomicInteger();
    private final ObjectMapper json = new ObjectMapper().findAndRegisterModules()
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
    private JdbcTemplate jdbc;
    private MonitorProjectionController api;

    @BeforeEach
    void setup() {
        // No enclosing transaction: one physical checkout per statement makes N+1 regressions observable.
        var data = new DriverManagerDataSource(TemplateH2Database.newUrl(), "sa", "") {
            @Override
            public Connection getConnection() throws SQLException {
                connections.incrementAndGet();
                return super.getConnection();
            }
        };
        jdbc = new JdbcTemplate(data);
        var store = new AiOpsStore(jdbc, json);
        var queries = new MonitorProjectionQueries(store);
        api = new MonitorProjectionController(new MonitorProjection(queries, store, new AiOpsIncidentContext(store, null)));
        plan(19, USER, "plan-19", "{}");
        plan(20, OTHER, "hidden-plan", "{}");
    }

    @Test
    void columnFiltersUseEffectiveRulesAndExactHealthBeforePaging() {
        probe(21, "HTTP", STATUS);
        probe(22, "HTTP", null);
        probe(23, "HTTP", null);
        jdbc.update("UPDATE monitor_probe SET last_status=CASE WHEN id=23 THEN 'UNHEALTHY' ELSE 'HEALTHY' END");
        var first = api.page(1, 1, null, null, null, null, null, null, null, null, USER,
                java.util.Map.of("grid.status", "HEALTHY", "grid.sort", "-rules")).getData();
        assertThat(first.total()).isEqualTo(2);
        assertThat(first.items()).extracting(r -> r.probe().id()).containsExactly(21L);
        var filtered = api.page(1, 1, null, null, null, null, null, null, null, null, USER,
                java.util.Map.of("grid.rules", "1", "grid.sort", "value")).getData();
        assertThat(filtered.total()).isOne();
        assertThat(filtered.items()).extracting(Row::ruleCount).containsExactly(1L);
    }

    @Test
    void ownerScopePrecedesCountsSearchReverseLinksAndFullDetail() throws Exception {
        probe(21, "HTTP", null);
        probe(22, "HTTP", STATUS);
        probe(23, "HTTP", STATUS);
        probe(24, "HTTP", null);
        jdbc.update("UPDATE monitor_probe SET created_by=42,name='hidden-probe' WHERE id=22");
        jdbc.update("UPDATE monitor_probe SET retired_at=NOW(6) WHERE id=23");
        network(20, 21);
        network(19, 22);
        trigger(31, 21);
        jdbc.update("UPDATE monitor_trigger SET owner_id=42,name='hidden-rule',firing=TRUE WHERE id=31");
        trigger(32, 24);
        subscription(201, 32, 20);
        subscription(202, 32, 19);
        var page = page(null, null, null);
        assertThat(page.total()).isEqualTo(2);
        assertThat(page.summary().total()).isEqualTo(2);
        assertThat(page.summary().alerting()).isZero();
        assertThat(page.plans()).extracting(PlanChoice::id).containsExactly(19L);
        assertThat(page.items()).extracting(Row::planCount).containsExactly(1L, 0L);
        assertThat(page.items()).extracting(Row::ruleCount).containsExactly(1L, 0L);
        assertThat(json.writeValueAsString(page)).doesNotContain("hidden-", "PLAN:20");
        assertThat(page("hidden", null, null).total()).isZero();
        assertThat(page(null, "with", 20L).total()).isZero();
        assertThat(page(null, "without", null).total()).isOne();
        assertThat(page("plan-19", null, null).total()).isOne();
        assertThat(api.plan(19, USER).getData().items()).extracting(r -> r.probe().id()).containsExactly(24L);
        assertThat(api.page(1, 5, null, null, null, null, null, null, null, 201L, USER).getData().items()).isEmpty();
        assertThat(api.page(1, 5, null, null, null, null, null, null, 31L, null, USER).getData().items()).isEmpty();
        assertThatThrownBy(() -> api.plan(20, USER)).isInstanceOf(BusinessException.class).hasMessage("AI_OPS_PLAN_NOT_FOUND");
        assertThatThrownBy(() -> api.detail(22, USER)).isInstanceOf(BusinessException.class).hasMessage("MONITOR_PROBE_NOT_FOUND");
        assertThatThrownBy(() -> api.children(21, 1, 10, OTHER)).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> api.detail(23, USER)).isInstanceOf(BusinessException.class);
    }

    @Test
    void planSubscriptionsExposeTheExactTcpEndpointWithoutRawConfigOrOtherOwnersProbes() throws Exception {
        probe(21, "TCP", null);
        trigger(31, 21);
        subscription(201, 31, 19);
        jdbc.update("UPDATE ai_ops_plan SET definition_json=? WHERE id=19", "{\"networkTargets\":[\"db.example:5432\"]}");
        jdbc.update("UPDATE monitor_trigger SET metric='success_percent',unit='%',comparator='LT',threshold=100");
        jdbc.update("UPDATE monitor_subscription SET authorized_metric='success_percent'");
        jdbc.update("UPDATE monitor_probe SET target='db.example',config_json=?", "{\"port\":5432,\"attempts\":3}");

        var plan = api.plan(19, USER).getData();
        assertThat(plan.items()).singleElement().satisfies(row -> {
            assertThat(row.probe().target()).isEqualTo("db.example:5432");
            assertThat(row.rules()).extracting(RuleView::source, RuleView::eligible).containsExactly(tuple("TRIGGER", true));
        });
        assertThat(json.writeValueAsString(plan)).doesNotContain("configJson", "attempts", "snapshot");
        assertThat(one(21).probe().target()).isEqualTo("db.example");
        assertThat(page("db.example:5432", null, 19L).total()).isOne();
        assertThat(api.page(1, 10, null, null, null, null, 19L, null, null, null, USER,
                java.util.Map.of("grid.target", ":5432", "grid.sort", "target")).getData().total()).isOne();
        jdbc.update("UPDATE monitor_probe SET target='2001:DB8::1',config_json=?", "{\"port\":5433}");
        assertThat(api.page(1, 1, null, null, null, null, 19L, null, 31L, 201L, USER)
                .getData().items().get(0).probe().target()).isEqualTo("[2001:db8::1]:5433");
        jdbc.update("UPDATE monitor_probe SET config_json=?", "{\"port\":65536}");
        assertThat(api.plan(19, USER).getData().items().get(0).probe().target()).isEqualTo("2001:DB8::1");
        jdbc.update("UPDATE monitor_probe SET created_by=42,config_json=?", "{\"port\":5432}");
        assertThat(api.plan(19, USER).getData().items()).isEmpty();
    }

    @Test
    void linkedDefaultsArePlanOnlyAndMalformedConditionsNeverBecomeProtocolDefaults() {
        List<String> kinds = List.of("HTTP", "HTTP", "TCP", "PING", "BANDWIDTH", "HTTP");
        for (int i = 0; i < kinds.size(); i++) {
            probe(i + 1, kinds.get(i), i == 5 ? "{malformed" : null);
            network(19, i + 1);
        }
        jdbc.update("UPDATE monitor_probe SET config_json='{\"expectedStatus\":204}' WHERE id=2");
        probe(7, "HTTP", null);
        var page = page(null, "with", 19L);
        assertThat(page.total()).isEqualTo(6);
        var rules = page.items().stream().map(row -> row.rules().get(0)).toList();
        assertThat(rules).extracting(RuleView::source).containsOnly("NETWORK");
        assertThat(rules.get(0).reason()).isEqualTo("INVALID_CONDITION");
        assertThat(rules.subList(1, 6)).extracting(RuleView::metric, RuleView::comparator, RuleView::threshold)
                .containsExactly(tuple("success_percent", "LT", 100d), tuple("packet_loss_percent", "GT", 0d),
                        tuple("success_percent", "LT", 100d), tuple("status_code", "NE", 204d),
                        tuple("status_code", "GTE", 400d));
        assertThat(rules.subList(1, 6)).allSatisfy(rule -> {
            assertThat(rule.eligible()).isTrue();
            assertThat(rule.canEdit()).isFalse();
            assertThat(rule.subscriptions()).extracting(SubscriptionView::destination).containsExactly("PLAN:19");
        });
        assertThat(page(null, "inactive", null).total()).isOne();
        assertThat(page(null, "without", null).items()).extracting(r -> r.probe().id()).containsExactly(7L);
    }

    @Test
    void standaloneNotificationAndPlanConsumersHaveDifferentEffectiveComparatorsAndFences() {
        probe(1, "HTTP", """
                {"metric":"status_code","comparator":"NE","threshold":200,
                 "notifyChannels":[" WeCom ","wechat-work","inapp","mail"]}
                """);
        network(19, 1);
        var rule = one(1).rules().get(0);
        assertThat(rule.subscriptions()).extracting(SubscriptionView::destination, SubscriptionView::eligible)
                .containsExactly(tuple("PLAN:19", true), tuple("NOTIFY:inapp", false),
                        tuple("NOTIFY:wechat-work", false), tuple("NOTIFY:mail", false));
        jdbc.update("UPDATE ai_ops_signal_state SET plan_version=2");
        assertThat(one(1).rules().get(0).subscriptions().get(0).reason()).isEqualTo("SIGNAL_STALE");
        jdbc.update("UPDATE ai_ops_signal_state SET plan_version=1");
        jdbc.update("""
                INSERT INTO ai_ops_network_reuse(plan_id,probe_id,probe_version,endpoint,source_session_id)
                VALUES(19,1,0,'https://target','session')
                """);
        assertThat(one(1).rules().get(0).subscriptions().get(0).reason()).isEqualTo("REVISION_CHANGED");
        jdbc.update("UPDATE monitor_probe SET alert_json=?,alert_state='FIRING' WHERE id=1", STATUS);
        jdbc.update("UPDATE ai_ops_network_probe SET linked=FALSE");
        var independent = one(1).rules().get(0);
        assertThat(independent.source()).isEqualTo("ALERT");
        assertThat(independent.firing()).isTrue();
        assertThat(independent.subscriptions()).extracting(SubscriptionView::destination).containsExactly("NOTIFY:inapp");
        jdbc.update("UPDATE monitor_probe SET trigger_mode='ACTIVE'");
        assertThat(one(1).ruleCount()).isZero();
        assertThat(page(null, "with", null).summary().alerting()).isZero();
    }

    @Test
    void managedHostConditionUsesPhysicalProbeAndActualInstanceScope() {
        host();
        probe(21, "SHELL", "{\"metric\":\"value\",\"comparator\":\"GT\",\"threshold\":80}");
        jdbc.update("UPDATE monitor_probe SET managed=TRUE,created_at=? WHERE id=21", NOW);
        jdbc.update("UPDATE ai_ops_plan SET definition_json=? WHERE id=19", "{\"targetType\":\"cluster\",\"targetIds\":[\"9\"]}");
        jdbc.update("INSERT INTO cluster_agent(cluster_id,agent_id) VALUES(9,'host')");
        jdbc.update("""
                INSERT INTO ai_ops_rule(id,plan_id,version,probe_revision,definition_json,enabled)
                VALUES(6,19,5,3,'{"scriptContent":"do-not-fetch","threshold":20}',TRUE)
                """);
        jdbc.update("""
                INSERT INTO ai_ops_rule_instance(rule_id,plan_id,agent_id,generation,probe_id,rule_version,status)
                VALUES(6,19,'host',8,21,3,'ACTIVE')
                """);
        signal(19, 21);
        var row = api.plan(19, USER).getData().items().get(0);
        assertThat(row.canEdit() || row.canAddRule() || row.canRun() || row.canRetire()).isFalse();
        var rule = row.rules().get(0);
        assertThat(rule.source()).isEqualTo("HOST");
        assertThat(rule.legacyRuleId()).isEqualTo(6);
        assertThat(rule.legacyProbeId()).isEqualTo(21);
        assertThat(rule.threshold()).isEqualTo(80);
        assertThat(rule.subscriptions().get(0).eligible()).isTrue();
        jdbc.update("UPDATE cluster_agent SET created_at=?", NOW.plusNanos(1000));
        var stale = page(null, "inactive", 19L);
        assertThat(stale.total()).isOne();
        assertThat(stale.items().get(0).rules().get(0).subscriptions()).extracting(SubscriptionView::reason)
                .containsExactly("OUT_OF_SCOPE", "OUT_OF_SCOPE");
        jdbc.update("DELETE FROM cluster_agent");
        assertThat(one(21).rules().get(0).reason()).isEqualTo("OUT_OF_SCOPE");
        jdbc.update("UPDATE host_identity SET generation=9 WHERE agent_id='host'");
        assertThat(one(21).rules().get(0).reason()).isEqualTo("TARGET_CHANGED");
        jdbc.update("UPDATE ai_ops_rule_instance SET status='RETIRED'");
        assertThat(api.plan(19, USER).getData().items()).isEmpty();
    }

    @Test
    void legacyNetworkGrantUsesTheOpenEpisodeNotTheAgeOfTheSharedProbe() {
        host();
        probe(1, "HTTP", STATUS);
        network(19, 1);
        jdbc.update("UPDATE monitor_probe SET created_at=?", NOW.minusDays(1));
        jdbc.update("UPDATE ai_ops_plan SET definition_json=? WHERE id=19", "{\"targetType\":\"cluster\",\"targetIds\":[\"9\"]}");
        jdbc.update("INSERT INTO cluster_agent(cluster_id,agent_id,created_at) VALUES(9,'host',?)", NOW);
        jdbc.update("UPDATE ai_ops_network_probe SET agent_id='host',generation=8");
        jdbc.update("""
                INSERT INTO ai_ops_incident(id,plan_id,probe_id,probe_version,binding_version,actor_id,target,status,
                    agent_id,generation,session_id,trigger_json,latest_json,trend_json,started_at,updated_at)
                VALUES(33,19,1,4,2,41,'https://target','FIRING','host',8,'network','{}','{}','{}',?,?)
                """, NOW, NOW);
        jdbc.update("UPDATE ai_ops_signal_state SET incident_id=33,binding_version=2,probe_version=4");
        assertThat(page(null, "inactive", null).total()).isZero();
        assertThat(one(1).rules().get(0).subscriptions().get(0).incidentId()).isEqualTo(33);
        jdbc.update("UPDATE cluster_agent SET created_at=?", NOW.plusNanos(1000));
        var rule = page(null, "inactive", null).items().get(0).rules().get(0);
        assertThat(rule.subscriptions()).extracting(SubscriptionView::reason).containsExactly("OUT_OF_SCOPE", null);
        assertThat(rule.subscriptions().get(0).incidentId()).isNull();
        assertThat(rule.eligible()).isTrue();
        jdbc.update("UPDATE ai_ops_incident SET status='RECOVERED'");
        assertThat(page(null, "inactive", null).total()).isZero();
        assertThat(one(1).rules().get(0).subscriptions().get(0).incidentId()).isNull();
    }

    @Test
    void managedNetworkNeedsCurrentEndpointAndPlanWakeDoesNotSuppressIndependentNotifications() {
        probe(1, "HTTP", STATUS);
        network(19, 1);
        jdbc.update("UPDATE ai_ops_plan SET definition_json=? WHERE id=19", "{\"networkTargets\":[\"https://target\"]}");
        jdbc.update("UPDATE monitor_probe SET managed=TRUE WHERE id=1");
        jdbc.update("""
                INSERT INTO ai_ops_native_monitor(probe_id,plan_id,version,probe_version,endpoint,definition_json,desired_enabled)
                VALUES(1,19,6,4,'https://target','{}',TRUE)
                """);
        assertThat(one(1).rules().get(0).subscriptions()).allMatch(SubscriptionView::eligible);
        jdbc.update("UPDATE ai_ops_plan SET wake_enabled=FALSE WHERE id=19");
        assertThat(one(1).rules().get(0).subscriptions()).extracting(SubscriptionView::eligible)
                .containsExactly(false, true);
        jdbc.update("UPDATE monitor_probe SET target='https://changed'");
        assertThat(one(1).rules().get(0).reason()).isEqualTo("OUT_OF_SCOPE");
        assertThat(page(null, "inactive", null).total()).isOne();
    }

    @Test
    void defaultNetworkConditionProjectsOnlyItsCurrentIncidentAndFiringTime() {
        probe(1, "HTTP", null);
        network(19, 1);
        jdbc.update("""
                INSERT INTO ai_ops_incident(id,plan_id,probe_id,probe_version,binding_version,actor_id,target,status,
                    session_id,trigger_json,latest_json,trend_json,started_at,updated_at)
                VALUES(33,19,1,4,2,41,'https://target','FIRING','network','{}','{}','{}',?,?)
                """, NOW, NOW);
        jdbc.update("UPDATE ai_ops_signal_state SET incident_id=33,binding_version=2,probe_version=4");
        var firing = api.page(1, 20, null, null, "firing", null, null, null, null, null, USER).getData();
        assertThat(firing.summary().alerting()).isOne();
        var rule = firing.items().get(0).rules().get(0);
        assertThat(rule.lastFiredAt()).isEqualTo(NOW);
        assertThat(rule.firing()).isTrue();
        assertThat(rule.subscriptions().get(0).incidentId()).isEqualTo(33);
        jdbc.update("UPDATE ai_ops_network_probe SET link_version=3");
        assertThat(page(null, null, null).summary().alerting()).isZero();
        assertThat(one(1).rules().get(0).subscriptions().get(0).incidentId()).isNull();
    }

    @Test
    void latestValidSampleIsDistinctFromLastRunAndFromOldTrustedEvidence() throws Exception {
        host();
        probe(1, "SHELL", null);
        jdbc.update("""
                UPDATE monitor_probe SET last_run_at=?,last_status='FAILED',sample_at=?,sample_revision=7,
                    sample_trusted=FALSE,script_content='private-script',
                    config_json='private-config',result_contract_json=?,collection_revision=7,consume_shell_version=7
                """, NOW.plusMinutes(1), NOW, """
                {"metrics":[{"key":"load","unit":"%","jsonPath":"$.privatePath","description":"secret"},
                            {"key":"other","unit":"s"}],"extra":"secret"}
                """);
        jdbc.update("""
                INSERT INTO monitor_probe_observation(probe_id,probe_version,run_id,observed_at,metrics_json)
                VALUES(1,4,1,?,'{}')
                """, NOW.minusMinutes(1));
        jdbc.update("""
                INSERT INTO monitor_probe_trend(probe_id,probe_version,metric_key,bucket_start,unit,sample_count,
                                                min_value,max_value,mean_value,latest_value,last_at)
                VALUES(1,4,'load',?,'%',2,5,9,7,9,?),(1,3,'load',?,'%',1,1,1,1,1,?),
                      (1,4,'other',?,'s',1,2,2,2,2,?)
                """, NOW.truncatedTo(ChronoUnit.HOURS), NOW, NOW, NOW, NOW, NOW);
        var row = one(1);
        assertThat(row.probe().lastRunAt()).isEqualTo(NOW.plusMinutes(1));
        assertThat(row.sampleAt()).isEqualTo(NOW);
        assertThat(row.trusted()).isFalse();
        assertThat(row.shellAllowed()).isTrue();
        assertThat(row.points()).containsExactly(new TrendBucket("load", 9, "%", NOW));
        assertThat(json.writeValueAsString(row)).contains(NOW.toString()).doesNotContain("private", "secret",
                "scriptContent", "configJson", "alertJson", "jsonPath", "runId");
        var detail = api.detail(1, USER).getData();
        assertThat(detail.getScriptContent()).isEqualTo("private-script");
        assertThat(detail.getConfigJson()).isEqualTo("private-config");
        assertThat(detail.getResultContractJson()).contains("$.privatePath");
        assertThat(detail.getLastRunAt()).isEqualTo(NOW.plusMinutes(1));
        assertThat(detail.getCreatedAt()).isNotNull();
        assertThat(detail.getUpdatedAt()).isNotNull();
        jdbc.update("UPDATE monitor_probe SET sample_trusted=TRUE");
        assertThat(one(1).trusted()).isTrue();
        jdbc.update("UPDATE monitor_probe SET collection_revision=8,version=5");
        var changed = one(1);
        assertThat(changed.sampleAt()).isNull();
        assertThat(changed.trusted()).isFalse();
    }

    @Test
    void onlyStrictlyNewerMatchingObservationsCanReplaceTheCurrentDisplayReading() {
        for (int id = 1; id <= 4; id++) probe(id, "HTTP", null);
        jdbc.update("UPDATE monitor_probe SET sample_at=?,sample_revision=1,collection_revision=1", NOW);
        jdbc.update("UPDATE monitor_probe SET collection_revision=2 WHERE id=4");
        var newer = NOW.plusNanos(1000);
        var older = NOW.minusMinutes(1);
        jdbc.update("""
                INSERT INTO monitor_probe_observation(probe_id,probe_version,run_id,observed_at,metrics_json)
                VALUES(1,4,1,?,'{}'),(2,4,2,?,'{}'),(3,3,3,?,'{}'),(4,4,4,?,'{}')
                """, NOW, newer, newer, older);
        assertThat(page(null, null, null).items()).extracting(row -> row.probe().id(), Row::sampleAt, Row::trusted)
                .containsExactly(tuple(4L, older, true), tuple(3L, NOW, false),
                        tuple(2L, newer, true), tuple(1L, NOW, false));
    }

    @Test
    void subscriptionBindingSurvivesPauseRevisionButCannotPointToAnOlderGrant() {
        host();
        probe(1, "SHELL", null);
        jdbc.update("UPDATE monitor_probe SET consume_shell_version=1");
        jdbc.update("UPDATE ai_ops_plan SET definition_json=? WHERE id=19", "{\"targetType\":\"agent\",\"targetIds\":[\"host\"]}");
        trigger(6, 1);
        subscription(30, 6, 19);
        jdbc.update("""
                UPDATE monitor_trigger SET probe_version=1,metric='value',firing=TRUE,episode=2,last_fired_at=?,
                    clear_count=1,recovery_threshold=70,recovery_consecutive=3
                """, NOW);
        jdbc.update("""
                UPDATE monitor_subscription SET version=7,binding_revision=2,agent_id='host',generation=8,
                    authorized_metric='value',incident_id=33
                """);
        jdbc.update("""
                INSERT INTO ai_ops_incident(id,plan_id,probe_id,probe_version,binding_version,actor_id,target,status,
                    agent_id,generation,session_id,trigger_json,latest_json,trend_json,started_at,updated_at,
                    subscription_id,subscription_version,binding_revision,trigger_id,trigger_version,trigger_episode)
                VALUES(33,19,1,1,2,41,'host','FIRING','host',8,'case','{}','{}','{}',?,?,30,5,2,6,1,2)
                """, NOW, NOW);
        var rule = one(1).rules().get(0);
        assertThat(rule.recovering()).isTrue();
        assertThat(rule.lastFiredAt()).isEqualTo(NOW);
        assertThat(rule.eligible()).isTrue();
        assertThat(rule.subscriptions().get(0).incidentId()).isEqualTo(33);
        jdbc.update("INSERT INTO cluster_agent(cluster_id,agent_id,created_at) VALUES(9,'host',?)", NOW.plusSeconds(1));
        jdbc.update("UPDATE monitor_subscription SET created_at=?", NOW);
        jdbc.update("UPDATE ai_ops_plan SET definition_json=? WHERE id=19", "{\"targetType\":\"cluster\",\"targetIds\":[\"9\"]}");
        var stale = one(1).rules().get(0).subscriptions().get(0);
        assertThat(stale.reason()).isEqualTo("OUT_OF_SCOPE");
        assertThat(stale.incidentId()).isNull();
        jdbc.update("UPDATE ai_ops_plan SET definition_json=? WHERE id=19", "{\"targetType\":\"agent\",\"targetIds\":[\"host\"]}");
        assertThat(page(null, "inactive", null).total()).isZero();
        jdbc.update("UPDATE monitor_trigger SET enabled=FALSE,version=2 WHERE id=6");
        assertThat(one(1).rules().get(0).subscriptions().get(0).incidentId()).isEqualTo(33);
        jdbc.update("UPDATE monitor_trigger SET enabled=TRUE,version=3 WHERE id=6");
        assertThat(one(1).rules().get(0).subscriptions().get(0).incidentId()).isEqualTo(33);
        jdbc.update("UPDATE monitor_subscription SET binding_revision=3");
        assertThat(one(1).rules().get(0).subscriptions().get(0).incidentId()).isNull();
        jdbc.update("UPDATE ai_ops_plan SET wake_enabled=FALSE,wake_version=3");
        assertThat(one(1).rules().get(0).reason()).isEqualTo("WAKE_PAUSED");
        jdbc.update("UPDATE monitor_subscription SET authorized_metric='other'");
        assertThat(one(1).rules().get(0).reason()).isEqualTo("METRIC_NOT_AUTHORIZED");
        jdbc.update("UPDATE monitor_probe SET collection_revision=2");
        assertThat(one(1).shellAllowed()).isFalse();
        assertThat(one(1).rules().get(0).reason()).isEqualTo("REVISION_CHANGED");
        jdbc.update("UPDATE monitor_probe SET trigger_mode='SHADOW',collection_revision=1");
        assertThat(one(1).rules().get(0).reason()).isEqualTo("SHADOW");
    }

    @Test
    void concreteHostNeedsOneUnbrokenExactMembershipPerGrantEvenBeforeReconciliation() {
        host();
        probe(1, "HEARTBEAT", null);
        jdbc.update("""
                UPDATE monitor_probe SET target='host',target_agent_id='host',target_generation=8,
                    config_json='{"aggregation":"HOST"}',result_contract_json='{"metrics":[{"key":"cpu_percent","unit":"%"}]}'
                """);
        jdbc.update("UPDATE ai_ops_plan SET definition_json=? WHERE id=19",
                "{\"targetType\":\"cluster\",\"targetIds\":[\"9\",\"10\"]}");
        var rejoined = NOW.plusNanos(1000);
        jdbc.update("""
                INSERT INTO cluster_agent(cluster_id,agent_id,created_at)
                VALUES(9,'host',?),(10,'host',?),(11,'host',NULL)
                """, rejoined, NOW);
        for (int id : List.of(1, 2)) {
            trigger(id, 1);
            subscription(id, id, 19);
        }
        jdbc.update("INSERT INTO monitor_subscription(id,trigger_id,destination,authorized_metric) VALUES(3,1,'NOTIFY:inapp','cpu_percent')");
        jdbc.update("UPDATE monitor_trigger SET metric='cpu_percent',unit='%'");
        jdbc.update("UPDATE monitor_subscription SET agent_id='host',generation=8,authorized_metric='cpu_percent',created_at=?", NOW);
        jdbc.update("""
                INSERT INTO monitor_subscription_change(subscription_id,version,actor_id,action,snapshot_json,created_at)
                VALUES(1,2,41,'WAKE_RESUME','{}',?),(2,2,41,'REBIND','{}',?)
                """, rejoined, rejoined);
        assertThat(page(null, "inactive", null).total()).isZero();
        assertThat(one(1).rules()).allMatch(RuleView::eligible);
        jdbc.update("UPDATE cluster_agent SET agent_id='HOST' WHERE cluster_id=10");
        var inactive = page(null, "inactive", null);
        assertThat(inactive.total()).isOne();
        var rules = inactive.items().get(0).rules();
        assertThat(rules.get(0).subscriptions().get(0).eligible()).isTrue();
        assertThat(rules.get(1).subscriptions()).extracting(SubscriptionView::reason).containsExactly("OUT_OF_SCOPE", null);
        connections.set(0);
        assertThat(api.children(1, 2, 1, USER).getData().items().get(0)).isEqualTo(rules.get(1));
        int oneRule = connections.getAndSet(0);
        assertThat(api.children(1, 1, 2, USER).getData().items()).isEqualTo(rules);
        assertThat(connections.get()).isEqualTo(oneRule);
        jdbc.update("""
                INSERT INTO monitor_subscription_change(subscription_id,version,actor_id,action,snapshot_json,created_at)
                VALUES(1,3,41,'SCOPE_RETURNED','{}',?)
                """, rejoined);
        assertThat(page(null, "inactive", null).total()).isZero();
        jdbc.update("""
                INSERT INTO monitor_subscription_change(subscription_id,version,actor_id,action,snapshot_json,created_at)
                VALUES(1,4,41,'OUT_OF_SCOPE','{}',?)
                """, rejoined);
        assertThat(page(null, "inactive", null).total()).isOne();
        var blocked = api.plan(19, USER).getData().items().get(0).rules().get(1);
        assertThat(blocked.subscriptions()).extracting(SubscriptionView::eligible).containsExactly(false, true);
    }

    @Test
    void childPageAndDeepLinkFindOverflowRulesWithoutChangingParentCounts() {
        probe(1, "HTTP", STATUS);
        network(19, 1);
        for (int id = 1; id <= 53; id++) {
            trigger(id, 1);
            subscription(id, id, 19);
        }
        jdbc.update("UPDATE monitor_trigger SET name='needle',enabled=FALSE WHERE id=1");
        jdbc.update("UPDATE monitor_trigger SET retired=TRUE WHERE id=2");
        jdbc.update("UPDATE monitor_trigger SET firing=TRUE WHERE id=3");
        var row = one(1);
        assertThat(row.ruleCount()).isEqualTo(53);
        assertThat(row.planCount()).isOne();
        assertThat(row.rules()).hasSize(50);
        assertThat(row.rules()).noneMatch(RuleView::firing);
        assertThat(row.firing()).isTrue();
        jdbc.update("UPDATE monitor_probe SET trigger_mode='SHADOW'");
        assertThat(one(1).firing()).isFalse();
        jdbc.update("UPDATE monitor_probe SET trigger_mode='LEGACY'");
        var children = api.children(1, 2, 50, USER).getData();
        assertThat(children.total()).isEqualTo(53);
        assertThat(children.items()).extracting(RuleView::id).containsExactly(4L, 3L, 1L);
        var match = api.page(1, 20, "needle", "HTTP", null, "inactive", 19L, null, 1L, 1L, USER).getData();
        assertThat(match.total()).isOne();
        assertThat(match.items().get(0).rules()).extracting(RuleView::id).contains(1L);
        assertThat(api.page(1, 20, null, null, null, null, 19L, null, 1L, 3L, USER).getData().total()).isZero();
    }

    @Test
    void clusterCoverageAndPlanEligibilityUseOneBatchRegardlessOfPageSize() throws Exception {
        host();
        jdbc.update("INSERT INTO cluster(id,name,created_by) VALUES(9,'fleet',41)");
        jdbc.update("INSERT INTO cluster_agent(cluster_id,agent_id) VALUES(9,'host'),(9,'offline')");
        jdbc.update("UPDATE ai_ops_plan SET definition_json=? WHERE id=19", "{\"targetType\":\"cluster\",\"targetIds\":[\"9\"]}");
        for (int id = 1; id <= 20; id++) {
            probe(id, "CLUSTER", null);
            trigger(id, id);
            subscription(id, id, 19);
        }
        jdbc.update("""
                UPDATE monitor_probe SET target='9',config_json='{"aggregation":"AVERAGE"}',
                    coverage_revision=collection_revision,coverage_expected=2,coverage_count=1,
                    result_contract_json='{"metrics":[{"key":"memory_percent","unit":"%"}]}'
                """);
        jdbc.update("UPDATE monitor_trigger SET metric='memory_percent',unit='%'");
        jdbc.update("UPDATE monitor_subscription SET authorized_metric='memory_percent'");
        connections.set(0);
        assertThat(one(1).canAddRule()).isTrue();
        int one = connections.getAndSet(0);
        var all = page("probe-", null, null);
        assertThat(connections.get()).isEqualTo(one).isLessThanOrEqualTo(11);
        assertThat(all.items()).hasSize(20).allSatisfy(row -> {
            assertThat(row.probe().aggregation()).isEqualTo("AVERAGE");
            assertThat(row.expected()).isEqualTo(2);
            assertThat(row.covered()).isOne();
            assertThat(row.rules().get(0).eligible()).isTrue();
        });
        assertThat(json.writeValueAsString(all)).doesNotContain("members", "coverageRevision", "sampleRevision");
        assertThat(page(null, "inactive", null).total()).isZero();
        jdbc.update("UPDATE ai_ops_plan SET definition_json='{\"targetType\":\"cluster\",\"targetIds\":[\"19\"]}' WHERE id=19");
        assertThat(page(null, "inactive", null).total()).isEqualTo(20);
        assertThat(one(1).rules().get(0).reason()).isEqualTo("OUT_OF_SCOPE");
        jdbc.update("DELETE FROM cluster_agent");
        assertThat(one(1).canAddRule()).isFalse();
        assertThat(one(1).rules().get(0).reason()).isEqualTo("TARGET_CHANGED");
    }

    @Test
    void collapsedPageUsesIndependentSampleAndCoverageRevisionsWithoutReadingRawHistory() {
        host();
        for (int id = 1; id <= 20; id++) probe(id, id <= 6 ? "HEARTBEAT" : "HTTP", null);
        trigger(7, 7);
        subscription(7, 7, 19);
        jdbc.update("""
                UPDATE monitor_probe SET collection_revision=2,sample_at=?,sample_revision=2,sample_trusted=TRUE,
                    coverage_revision=2,coverage_expected=1,coverage_count=0
                """, NOW);
        jdbc.update("""
                UPDATE monitor_probe SET target='host',target_agent_id='host',target_generation=8,
                    config_json='{"aggregation":"HOST"}',result_contract_json='{"metrics":[{"key":"cpu_percent","unit":"%"}]}'
                WHERE kind='HEARTBEAT'
                """);
        jdbc.update("UPDATE monitor_probe SET sample_revision=1 WHERE id=1");
        jdbc.update("UPDATE monitor_probe SET coverage_revision=1 WHERE id=2");
        jdbc.update("UPDATE monitor_probe SET coverage_count=NULL WHERE id=3");
        jdbc.update("UPDATE monitor_probe SET coverage_count=2 WHERE id=4");
        jdbc.update("UPDATE monitor_probe SET coverage_count=-1 WHERE id=5");
        jdbc.update("UPDATE monitor_probe SET coverage_expected=NULL WHERE id=6");
        jdbc.update("""
                INSERT INTO monitor_probe_trend(probe_id,probe_version,metric_key,bucket_start,unit,sample_count,
                                                min_value,max_value,mean_value,latest_value,last_at)
                VALUES(1,4,'cpu_percent',?,'%',1,5,5,5,5,?)
                """, NOW.truncatedTo(ChronoUnit.HOURS), NOW);
        jdbc.execute("SET QUERY_STATISTICS TRUE");
        try {
            var rows = page(null, null, null).items();
            assertThat(rows).hasSize(20);
            assertThat(page(null, "inactive", 19L).items()).extracting(row -> row.probe().id()).containsExactly(7L);
            var missing = rows.get(19);
            assertThat(missing.points()).hasSize(1);
            assertThat(missing.sampleAt()).isNull();
            assertThat(missing.trusted()).isFalse();
            assertThat(missing.expected()).isOne();
            assertThat(missing.covered()).isZero();
            assertThat(rows.subList(0, 19)).allSatisfy(row -> {
                assertThat(row.sampleAt()).isEqualTo(NOW);
                assertThat(row.trusted()).isEqualTo("HTTP".equals(row.probe().kind()));
                assertThat(row.expected()).isNull();
                assertThat(row.covered()).isNull();
            });
            var statements = jdbc.queryForList("""
                    SELECT LOWER(sql_statement) FROM information_schema.query_statistics
                    WHERE LOWER(sql_statement) NOT LIKE '%query_statistics%'
                    """, String.class);
            assertThat(statements).anyMatch(sql -> sql.contains("monitor_probe_trend"))
                    .noneMatch(sql -> sql.contains("monitor_probe_run") || sql.contains("monitor_metric_point"));
        } finally {
            jdbc.execute("SET QUERY_STATISTICS FALSE");
        }
    }

    @Test
    void onlyAiNetworkGrantsPinTheSourceVersionAndApprovedEndpointUntilExplicitRebind() throws Exception {
        probe(1, "HTTP", null);
        jdbc.update("UPDATE ai_ops_plan SET definition_json=? WHERE id=19", "{\"networkTargets\":[\"https://target\"]}");
        for (int id : List.of(1, 2)) {
            trigger(id, 1);
            subscription(id, id, 19);
        }
        jdbc.update("""
                INSERT INTO monitor_subscription_change(subscription_id,version,actor_id,action,snapshot_json)
                VALUES(1,1,41,'AI_SUBSCRIBE',?),(1,2,41,'WAKE_RESUME','{}')
                """, """
                {"sessionId":"private-config","probeId":1,"probeVersion":4,"planId":19,"metric":"status_code",
                 "bindingRevision":1,"endpoint":"https://target"}
                """);
        assertThat(page(null, "inactive", null).total()).isZero();
        assertThat(one(1).rules()).allMatch(RuleView::eligible);
        jdbc.update("UPDATE ai_ops_plan SET definition_json='{}' WHERE id=19");
        assertThat(one(1).rules()).extracting(RuleView::eligible).containsExactly(true, false);
        jdbc.update("UPDATE ai_ops_plan SET definition_json=? WHERE id=19", "{\"networkTargets\":[\"https://target\"]}");
        jdbc.update("UPDATE monitor_probe SET enabled=FALSE,version=version+1");
        jdbc.update("UPDATE monitor_probe SET enabled=TRUE,version=version+1");
        var stale = page(null, "inactive", null);
        assertThat(stale.total()).isOne();
        assertThat(stale.items().get(0).rules()).extracting(RuleView::reason).containsExactly(null, "REVISION_CHANGED");
        assertThat(json.writeValueAsString(stale)).doesNotContain("private-config", "snapshot", "networkTargets");
        jdbc.update("""
                INSERT INTO monitor_subscription_change(subscription_id,version,actor_id,action,snapshot_json)
                VALUES(1,3,42,'REBIND','{"private":"other owner"}')
                """);
        assertThat(page(null, "inactive", null).total()).isOne();
        assertThat(one(1).rules()).extracting(RuleView::eligible).containsExactly(true, false);
        jdbc.update("""
                INSERT INTO monitor_subscription_change(subscription_id,version,actor_id,action,snapshot_json)
                VALUES(1,4,41,'REBIND','{}')
                """);
        assertThat(page(null, "inactive", null).total()).isZero();
        assertThat(one(1).rules()).allMatch(RuleView::eligible);
    }

    @Test
    void twentyProbesHaveTheSameStatementBudgetAsOneAndFiltersPageByProbe() {
        for (int i = 1; i <= 20; i++) {
            probe(i, "HTTP", STATUS);
            trigger(i, i);
            subscription(i, i, 19);
        }
        jdbc.update("UPDATE monitor_probe SET last_status='HEALTHY' WHERE id<=10");
        jdbc.update("UPDATE monitor_probe SET last_status='UNHEALTHY' WHERE id>10");
        jdbc.update("UPDATE monitor_trigger SET firing=TRUE WHERE probe_id>15");
        connections.set(0);
        assertThat(one(1).ruleCount()).isEqualTo(2);
        int one = connections.getAndSet(0);
        var all = page("probe-", null, null);
        assertThat(all.items()).hasSize(20);
        assertThat(connections.get()).isEqualTo(one).isLessThanOrEqualTo(10);
        assertThat(all.summary().alerting()).isEqualTo(5);
        assertThat(all.summary().healthy()).isEqualTo(10);
        assertThat(all.summary().failing()).isEqualTo(5);
        var page = api.page(2, 3, null, "http", "firing", "with", 19L, null, null, null, USER).getData();
        assertThat(page.total()).isEqualTo(5);
        assertThat(page.items()).extracting(row -> row.probe().id()).containsExactly(17L, 16L);
        assertThat(page.summary()).isEqualTo(all.summary());
    }

    @Test
    void anOpenAlertSupersedesCollectionHealthInRowsCountsAndBothFilters() {
        assertThat(page(null, null, null).summary()).isEqualTo(new Summary(0, 0, 0, 0, 0));
        for (int id = 1; id <= 6; id++) probe(id, "HTTP", STATUS);
        jdbc.update("UPDATE monitor_probe SET retired_at=CURRENT_TIMESTAMP WHERE id=6");
        jdbc.update("UPDATE monitor_probe SET last_status='HEALTHY',alert_state='FIRING' WHERE id IN (1,2)");
        jdbc.update("UPDATE monitor_probe SET enabled=FALSE WHERE id=2");
        jdbc.update("UPDATE monitor_probe SET last_status='STALE' WHERE id=3");
        jdbc.update("UPDATE monitor_probe SET last_status='HEALTHY' WHERE id=4");
        var page = page(null, null, null);
        assertThat(page.summary()).isEqualTo(new Summary(5, 4, 1, 1, 1));
        assertThat(page.items()).extracting(Row::status).containsExactly("PENDING", "HEALTHY", "STALE", "PAUSED", "FIRING");
        var alert = api.page(1, 10, null, null, "firing", null, null, null, null, null, USER,
                java.util.Map.of("grid.status", "FIRING")).getData();
        assertThat(alert.items()).singleElement().satisfies(row -> {
            assertThat(row.probe().lastStatus()).isEqualTo("HEALTHY");
            assertThat(row.firing()).isTrue();
        });
        for (String status : List.of("healthy", "unhealthy")) {
            assertThat(api.page(1, 10, null, null, status, null, null, null, null, null, USER)
                    .getData().total()).isOne();
        }
        assertThat(api.page(1, 10, null, null, null, null, null, null, null, null, USER,
                java.util.Map.of("grid.status", "HEALTHY")).getData().items()).extracting(r -> r.probe().id()).containsExactly(4L);
    }

    @Test
    void exposesOnlyTheLatestSecondaryRuleReadingWithoutMixingItIntoThePrimaryTrend() {
        probe(1, "HTTP", STATUS);
        jdbc.update("""
                INSERT INTO monitor_probe_trend(probe_id,probe_version,metric_key,bucket_start,unit,sample_count,
                                                min_value,max_value,mean_value,latest_value,last_at)
                VALUES(1,4,'response_ms',?,'ms',1,60,60,60,60,?),(1,4,'status_code',?,'',1,200,200,200,200,?),
                      (1,4,'status_code',?,'',1,503,503,503,503,?),(1,4,'body_bytes',?,'bytes',1,7,7,7,7,?)
                """, NOW, NOW, NOW.minusHours(1), NOW.minusHours(1), NOW, NOW, NOW, NOW);
        var row = one(1);
        assertThat(row.points()).containsExactly(new TrendBucket("response_ms", 60, "ms", NOW));
        assertThat(row.ruleReadings()).containsExactly(new TrendBucket("status_code", 503, "", NOW));
    }

    @Test
    void resolvesHostNamesOnlyForTheBoundGeneration() {
        host();
        probe(1, "SHELL", null);
        probe(2, "HTTP", null);
        assertThat(one(1).targetName()).isEqualTo("node");
        assertThat(page("node", null, null).total()).isOne();
        assertThat(page("host", null, null).total()).isOne();
        for (String identifier : List.of("node", "host")) {
            assertThat(api.page(1, 1, null, null, null, null, null, null, null, null, USER,
                    java.util.Map.of("grid.target", identifier)).getData().total()).isOne();
        }
        assertThat(api.page(1, 1, null, null, null, null, null, null, null, null, USER,
                java.util.Map.of("grid.sort", "target")).getData().items().get(0).probe().id()).isEqualTo(2);
        jdbc.update("UPDATE host_identity SET generation=9 WHERE agent_id='host'");
        assertThat(one(1).targetName()).isNull();
        assertThat(page("node", null, null).total()).isZero();
    }

    private Page page(String q, String rules, Long plan) {
        return api.page(1, 20, q, null, null, rules, plan, null, null, null, USER).getData();
    }

    private Row one(long id) {
        return api.page(1, 1, null, null, null, null, null, id, null, null, USER).getData().items().get(0);
    }

    private void plan(long id, ActiveUser actor, String name, String definition) {
        jdbc.update("INSERT INTO ai_ops_plan(id,actor_id,version,name,definition_json,enabled) VALUES(?,?,1,?,?,TRUE)",
                id, actor.id(), name, definition);
    }

    private void probe(long id, String kind, String alert) {
        boolean shell = "SHELL".equals(kind);
        jdbc.update("""
                INSERT INTO monitor_probe(id,name,kind,target,interval_seconds,timeout_seconds,created_by,version,
                    alert_json,target_agent_id,target_generation)
                VALUES(?,?,?,?,60,10,41,4,?,?,?)
                """, id, "probe-" + id, kind, shell ? "host" : "https://target", alert, shell ? "host" : null, shell ? 8L : null);
    }

    private void host() {
        jdbc.update("INSERT INTO agent(id,hostname,ip,status) VALUES('host','node','192.0.2.2',1)");
        jdbc.update("INSERT INTO host_identity(agent_id,generation,active) VALUES('host',8,1)");
    }

    private void network(long plan, long probe) {
        jdbc.update("INSERT INTO ai_ops_network_probe(plan_id,probe_id,link_version,linked) VALUES(?,?,2,TRUE)", plan, probe);
        signal(plan, probe);
    }

    private void signal(long plan, long probe) {
        jdbc.update("INSERT INTO ai_ops_signal_state(plan_id,probe_id,plan_version) VALUES(?,?,1)", plan, probe);
    }

    private void trigger(long id, long probe) {
        jdbc.update("""
                INSERT INTO monitor_trigger(id,probe_id,probe_version,owner_id,name,metric,comparator,threshold)
                VALUES(?,?,4,41,?,'status_code','GTE',500)
                """, id, probe, "trigger-" + id);
    }

    private void subscription(long id, long trigger, long plan) {
        jdbc.update("""
                INSERT INTO monitor_subscription(id,trigger_id,plan_id,destination,authorized_metric)
                VALUES(?,?,?,?,'status_code')
                """, id, trigger, plan, "PLAN:" + plan);
    }
}

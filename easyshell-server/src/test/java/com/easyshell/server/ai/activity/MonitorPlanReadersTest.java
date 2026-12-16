package com.easyshell.server.ai.activity;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.common.time.StorageTime;
import com.easyshell.server.model.entity.User;
import com.easyshell.server.monitor.service.MonitorPruningFixture;
import com.easyshell.server.monitor.service.MonitorRetentionService;
import com.easyshell.server.repository.UserRepository;
import com.easyshell.server.security.LiteUserAccess;
import com.easyshell.server.support.TemplateH2Database;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static com.easyshell.server.ai.activity.SiteReadContext.Origin.HUMAN_CHAT;
import static com.easyshell.server.ai.activity.SiteReadContext.Origin.USER_API;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class MonitorPlanReadersTest {
    private static final long OWNER = 811L;
    private static final long VIEWER = 812L;
    private static final String ZONE = "Asia/Shanghai";
    private static final Instant LO = Instant.parse("2026-12-13T16:00:00Z");
    private static final Instant HI = LO.plusSeconds(86400);
    private static final Instant NOW = HI.plusSeconds(20);
    private static final Set<String> CURRENT = Set.of("MONITOR_PROBE", "MONITOR_TRIGGER", "OPS_PLAN", "OPS_RULE");
    private static final Set<String> DATED = Set.of("MONITOR_RUN", "MONITOR_METRIC", "MONITOR_DELIVERY", "OPS_NOTICE");
    private static final String PAYLOAD = """
            {"evidence":{"probeId":11,"runId":21,"metric":"value","unit":"%","value":94,
            "comparator":"GT","threshold":80,"target":"https://PRIVATE","observationAgentId":"PRIVATE",
            "passive":{"members":[{"sampleId":"PRIVATE"}]}}}
            """;
    private final ObjectMapper json = new ObjectMapper();
    private JdbcTemplate db;
    private DataSourceTransactionManager transactions;
    private SiteRecords site;

    @BeforeEach
    void setup() {
        var source = new DriverManagerDataSource(TemplateH2Database.newUrl(";MODE=MySQL;DATABASE_TO_LOWER=TRUE"), "sa", "");
        db = new JdbcTemplate(source);
        db.update("""
                INSERT INTO sys_user(id,username,password,role,status)
                VALUES(811,'creator','PRIVATE','viewer',1),(812,'reader','PRIVATE','viewer',1)
                """);
        var users = mock(UserRepository.class);
        when(users.findById(anyLong())).thenAnswer(call -> {
            Long id = call.getArgument(0);
            var user = new User();
            user.setId(id);
            user.setStatus(db.queryForObject("SELECT status FROM sys_user WHERE id=?", Integer.class, id));
            return Optional.of(user);
        });
        transactions = new DataSourceTransactionManager(source);
        site = new SiteRecords(new LiteUserAccess(users), transactions,
                List.of(new MonitorProbeReader(db, json), new MonitorRunReader(db), new MonitorMetricReader(db),
                        new MonitorTriggerReader(db), new MonitorDeliveryReader(db, json), new PlanReader(db),
                        new PlanRuleReader(db, json), new PlanNoticeReader(db)), Clock.fixed(NOW, ZoneOffset.UTC), ZONE);
        seed();
    }

    @AfterEach void close() { db.execute("SHUTDOWN"); }

    private void seed() {
        var at = StorageTime.encode(LO);
        db.update("INSERT INTO host_identity(agent_id,generation,active) VALUES('host-A',3,1)");
        db.update("""
                INSERT INTO monitor_probe(id,name,kind,target,target_agent_id,target_generation,interval_seconds,
                    timeout_seconds,created_by,created_at,version,collection_revision,trigger_mode,config_json,
                    script_content,last_status,last_run_at,sample_at,sample_revision,sample_trusted)
                VALUES(11,'192.0.2.1','SHELL','https://PRIVATE','host-A',3,60,10,811,?,5,4,'ACTIVE','PRIVATE',
                    'echo PRIVATE','HEALTHY',?,?,4,TRUE)
                """, at.minusDays(5), at, at);
        runAndPoint(21, LO);
        db.update("""
                INSERT INTO monitor_probe_observation(probe_id,probe_version,run_id,observed_at,metrics_json)
                VALUES(11,5,21,?,'PRIVATE')
                """, at);
        db.update("""
                INSERT INTO monitor_probe_trend(probe_id,probe_version,metric_key,bucket_start,unit,sample_count,
                    min_value,max_value,mean_value,latest_value,last_at)
                VALUES(11,5,'value',?,'%',2,83,94,88.5,94,?),(11,4,'value',?,'%',1,999,999,999,999,?)
                """, at, at, at, at);
        db.update("""
                INSERT INTO monitor_trigger(id,probe_id,probe_version,collection_revision,owner_id,version,name,
                    metric,unit,comparator,threshold,consecutive,hit_count,firing,episode,last_fired_at,last_run_id)
                VALUES(31,11,5,4,811,6,'PRIVATE','value','%','GT',91,3,3,TRUE,7,?,21)
                """, at);
        db.update("""
                INSERT INTO monitor_trigger_change(trigger_id,version,action,actor_id,snapshot_json,created_at)
                VALUES(31,6,'REPLACE_CONDITION',811,'PRIVATE',?)
                """, at);
        db.update("""
                INSERT INTO ai_ops_plan(id,actor_id,version,name,definition_json,enabled,wake_enabled,wake_version,
                    updated_at,reconciliation_error)
                VALUES(41,811,8,'PRIVATE','PRIVATE',TRUE,FALSE,3,?,'PRIVATE')
                """, at);
        db.update("""
                INSERT INTO ai_ops_rule(id,plan_id,version,probe_revision,definition_json,enabled)
                VALUES(51,41,4,3,'{"collector":"CUSTOM_SHELL","comparator":"GT","threshold":75,
                    "scriptContent":"echo PRIVATE","metricUnit":"PRIVATE","reason":"PRIVATE"}',TRUE)
                """);
        db.update("""
                INSERT INTO ai_ops_rule_change(rule_id,version,action,actor_id,definition_json,reason,changed_at)
                VALUES(51,4,'UPDATE',811,'PRIVATE','PRIVATE',?)
                """, at);
        db.update("""
                INSERT INTO ai_ops_rule_instance(rule_id,plan_id,agent_id,generation,probe_id,rule_version,status)
                VALUES(51,41,'host-A',3,11,3,'ACTIVE'),(51,41,'token-PRIVATE',4,12,3,'PAUSED')
                """);
        db.update("""
                INSERT INTO monitor_subscription(id,trigger_id,destination,authorized_metric,binding_revision,
                    plan_id,agent_id,generation)
                VALUES(61,31,'PLAN:41','value',2,41,'host-A',3),
                      (62,31,'NOTIFY:PRIVATE','value',2,NULL,'host-A',3)
                """);
        delivery(71, 61, 7, "FIRING", LO, "DONE", null);
        db.update("""
                INSERT INTO ai_ops_incident(id,plan_id,probe_id,probe_version,binding_version,actor_id,target,agent_id,
                    generation,status,session_id,trigger_json,latest_json,trend_json,started_at,updated_at,
                    subscription_id,binding_revision,trigger_episode,trigger_id,trigger_version)
                VALUES(81,41,11,5,4,811,'PRIVATE','host-A',3,'FIRING','PRIVATE','PRIVATE','PRIVATE','PRIVATE',?,?,
                    61,2,7,31,5)
                """, at, at);
        db.update("""
                INSERT INTO ai_ops_start(session_id,plan_id,plan_version,incident_id,actor_id,status,error,created_at)
                VALUES('PRIVATE',41,7,81,811,'INTERRUPTED','PRIVATE',?)
                """, at);
        notice(91, LO);
    }

    private void runAndPoint(long id, Instant instant) {
        var at = StorageTime.encode(instant);
        db.update("""
                INSERT INTO monitor_probe_run(id,probe_id,probe_version,collection_revision,status,started_at,finished_at,
                    dispatch_actor_id,dispatch_agent_id,dispatch_generation,run_intent,evaluation_state,reading_valid,
                    trusted,message,result_json,error_code)
                VALUES(?,11,5,4,'HEALTHY',?,?,811,'host-A',3,'SCHEDULED','DONE',TRUE,TRUE,'PRIVATE','PRIVATE','PRIVATE')
                """, id, at, at);
        db.update("""
                INSERT INTO monitor_metric_point(id,probe_id,run_id,metric_key,value_double,value_text,unit,recorded_at)
                VALUES(?,11,?,'value',94,'PRIVATE','%',?)
                """, id + 100, id, at);
    }

    private void delivery(long id, long subscription, int episode, String edge, Instant when, String state, String error) {
        db.update("""
                INSERT INTO monitor_delivery(id,subscription_id,subscription_version,binding_revision,trigger_version,
                    episode,run_id,edge,payload_json,created_at,status,error,attempts)
                VALUES(?,?,1,2,5,?,21,?,?,?,?,?,2)
                """, id, subscription, episode, edge, PAYLOAD, StorageTime.encode(when), state, error);
    }

    private void notice(long id, Instant instant) {
        var utc = LocalDateTime.ofInstant(instant, ZoneOffset.UTC);
        db.update("""
                INSERT INTO ai_ops_notice(id,incident_id,user_id,notice_type,event_key,channel,title,body,state,created_at,claimed_at)
                VALUES(?,81,811,'FAILED',?,'PRIVATE','PRIVATE','PRIVATE','DELIVERED',?,?)
                """, id, "PRIVATE-" + id, utc, utc.plusNanos(123456000));
    }

    private static Map<String, Object> query(String domain, Map<String, Object> filters) {
        var request = new LinkedHashMap<>(filters);
        request.put("domain", domain);
        request.put("basis", CURRENT.contains(domain) ? "CURRENT" : "STARTED_IN_PERIOD");
        return request;
    }

    private JsonNode search(String domain, Map<String, Object> filters) {
        return json.valueToTree(site.search(VIEWER, query(domain, filters), ZONE));
    }

    private JsonNode read(String ref) { return json.valueToTree(site.read(VIEWER, ref)); }

    @Test
    void eachDomainHasTheSameSharedListDetailAndBatchProjectionAcrossActorsAndEntrypoints() {
        var domains = site.domains(VIEWER);
        var expected = new HashSet<>(CURRENT);
        expected.addAll(DATED);
        assertThat(domains).extracting(SiteRecordReader.Domain::domain).containsExactlyInAnyOrderElementsOf(expected);
        var refs = new HashSet<String>();
        for (var domain : domains) {
            var input = query(domain.domain(), Map.of());
            assertThat(domain.bases()).containsExactly(input.get("basis").toString());
            var chat = site.search(VIEWER, input, ZONE, HUMAN_CHAT);
            var api = site.search(OWNER, input, ZONE, USER_API);
            chat.remove("queryRef");
            api.remove("queryRef");
            assertThat(chat).isEqualTo(api);
            JsonNode page = json.valueToTree(chat);
            assertThat(page.at("/counts/total").asInt(-1)).as(domain.domain()).isOne();
            assertThat(page.path("items").size()).isOne();
            var item = page.at("/items/0");
            String ref = item.path("ref").asText();
            refs.add(ref);
            assertThat(ref).startsWith(domain.prefix() + ":");
            assertThat(item.path("status").asText()).isNotBlank();
            if (domain.filters().contains("status")) {
                assertThat(search(domain.domain(), Map.of("status", item.path("status").asText()))
                        .at("/counts/total").asInt(-1)).isOne();
            }
            assertThat(item.path("title").asText()).isNotBlank();
            assertThat(item.has("startedAt")).isEqualTo(DATED.contains(domain.domain()));
            assertThat(page.has("from")).isEqualTo(DATED.contains(domain.domain()));
            if (CURRENT.contains(domain.domain())) assertThat(page.path("periodKind").asText()).isEqualTo("CURRENT");
            var detail = site.read(VIEWER, ref, HUMAN_CHAT);
            assertThat(detail).isEqualTo(site.read(OWNER, ref, USER_API)).containsEntry("title", item.path("title").asText())
                    .containsEntry("ref", ref).containsEntry("status", item.path("status").asText());
            assertThat(chat + " " + detail).doesNotContain("PRIVATE", "192.0.2.1", "host-A", "https://", "echo ");
            var absent = domain.prefix() + ":99999";
            assertThat(site.visibleTitles(VIEWER, Set.of(absent, ref, ref + "~old")))
                    .containsExactlyEntriesOf(Map.of(ref, item.path("title").asText()));
            JsonNode replay = json.valueToTree(site.projections(VIEWER, domain.domain(), Set.of(absent, ref)));
            assertThat(replay.get(ref)).isEqualTo(item);
            assertThatThrownBy(() -> site.read(VIEWER, absent)).isInstanceOf(BusinessException.class);
        }
        assertThat(site.visibleTitles(VIEWER, refs)).hasSize(expected.size());
        db.update("UPDATE sys_user SET status=0 WHERE id=?", VIEWER);
        assertThatThrownBy(() -> site.visibleTitles(VIEWER, refs)).isInstanceOf(BusinessException.class);
        for (var domain : domains) {
            assertThatThrownBy(() -> search(domain.domain(), Map.of())).isInstanceOf(BusinessException.class);
            String ref = refs.stream().filter(key -> key.startsWith(domain.prefix() + ":")).findFirst().orElseThrow();
            assertThatThrownBy(() -> site.read(VIEWER, ref)).isInstanceOf(BusinessException.class);
        }
    }

    @Test
    void exactScopeAndUnsupportedFiltersAreCheckedBeforeCounting() {
        for (var description : site.domains(VIEWER)) {
            String domain = description.domain();
            assertThat(search(domain, Map.of("host", "host-A", "generation", 3)).at("/counts/total").asInt(-1))
                    .as(domain).isOne();
            var empty = search(domain, Map.of("host", "host-A", "generation", 4));
            assertThat(empty.at("/counts/total").asInt(-1)).as(domain).isZero();
            assertThat(empty.path("coverage").asText()).isEqualTo("COMPLETE");
            assertThat(empty.path("items").isEmpty()).isTrue();
            assertThat(search(domain, Map.of("host", "host-a")).at("/counts/total").asInt(-1)).isZero();
            assertThatThrownBy(() -> search(domain, Map.of("host", "token-PRIVATE"))).isInstanceOf(BusinessException.class);
            assertThatThrownBy(() -> search(domain, Map.of("host", "192.0.2.1"))).isInstanceOf(BusinessException.class);
            assertThatThrownBy(() -> search(domain, Map.of("status", "INVENTED"))).isInstanceOf(BusinessException.class);
            assertThatThrownBy(() -> search(domain, Map.of("groupBy", "INVESTIGATION_STATUS")))
                    .isInstanceOf(BusinessException.class);
            if (description.filters().contains("operatorId")) {
                assertThat(search(domain, Map.of("operatorFilter", "ME")).at("/counts/total").asInt(-1)).isZero();
                assertThat(search(domain, Map.of("operatorFilter", "SPECIFIC", "operatorId", OWNER))
                        .at("/counts/total").asInt(-1)).isOne();
            } else {
                assertThatThrownBy(() -> search(domain, Map.of("operatorFilter", "ME"))).isInstanceOf(BusinessException.class);
            }
            for (String field : List.of("probeId", "planId")) {
                if (description.filters().contains(field)) {
                    assertThat(search(domain, Map.of(field, 9999)).at("/counts/total").asInt(-1)).isZero();
                } else {
                    assertThatThrownBy(() -> search(domain, Map.of(field, 9999))).isInstanceOf(BusinessException.class);
                }
            }
            if (CURRENT.contains(domain)) {
                assertThatThrownBy(() -> search(domain, Map.of("period", Map.of("kind", "TODAY"))))
                        .isInstanceOf(BusinessException.class);
            } else {
                assertThatThrownBy(() -> site.search(VIEWER, Map.of("domain", domain, "basis", "CURRENT"), ZONE))
                        .isInstanceOf(BusinessException.class);
            }
        }
    }

    @Test
    void datedCohortsIncludeTheLowerBoundExcludeMidnightAndKeepMicrosecondsThroughPaging() {
        var last = HI.minusNanos(1000);
        runAndPoint(22, last);
        runAndPoint(23, HI);
        notice(92, last);
        notice(93, HI);
        delivery(72, 61, 7, "RECOVERED", last, "DONE", null);
        delivery(73, 61, 8, "FIRING", HI, "PENDING", null);
        for (String domain : DATED) {
            var first = search(domain, Map.of("limit", 1));
            assertThat(first.at("/counts/total").asInt(-1)).as(domain).isEqualTo(2);
            assertThat(first.at("/items/0/startedAt").asText()).isEqualTo(last.toString());
            var second = search(domain, Map.of("limit", 1, "cursor", first.path("nextCursor").asText()));
            assertThat(second.at("/items/0/startedAt").asText()).isEqualTo(LO.toString());
            assertThat(second.at("/counts/total").asInt(-1)).isEqualTo(2);
            var today = search(domain, Map.of("period", Map.of("kind", "TODAY")));
            assertThat(today.at("/counts/total").asInt(-1)).isOne();
            assertThat(today.at("/items/0/startedAt").asText()).isEqualTo(HI.toString());
        }
        var notice = read("ops_notice:91");
        assertThat(notice.path("claimedAt").asText()).isEqualTo(LO.plusNanos(123456000).toString());
        assertThat(notice.at("/missing/deliveredAt").asText()).isEqualTo("DELIVERY_TIME_NOT_RECORDED");
    }

    @Test
    void deliveryEdgesKeepFrozenConditionAndDifferentiateRetriesNotificationAndAiInvestigation() {
        delivery(72, 61, 7, "RECOVERED", LO.plusSeconds(2), "DONE", null);
        delivery(73, 62, 7, "FIRING", LO, "SKIPPED", "SCOPE_CHANGED");
        var page = search("MONITOR_DELIVERY", Map.of("probeId", 11, "limit", 1));
        assertThat(page.at("/counts/total").asInt()).isEqualTo(3);
        assertThat(page.at("/counts/deliveryAttempts").asInt()).isEqualTo(6);
        assertThat(page.at("/counts/firingEdges").asInt()).isEqualTo(2);
        assertThat(page.at("/counts/linkedTriggerEpisodes").asInt()).isOne();
        assertThat(page.at("/counts/recoveryEdges").asInt()).isOne();
        assertThat(page.at("/counts/linkedIncidents").asInt()).isOne();
        assertThat(search("MONITOR_DELIVERY", Map.of("planId", 41, "status", "DONE")).at("/counts/total").asInt())
                .isEqualTo(2);
        var trigger = read("monitor_trigger:31");
        assertThat(trigger.path("consecutive").asInt()).isEqualTo(3);
        assertThat(trigger.path("hitCount").asInt()).isEqualTo(3);
        assertThat(trigger.path("threshold").asInt()).isEqualTo(91);
        assertThat(trigger.at("/subscriptions/0/currentGate").asText()).isEqualTo("WAKE_PAUSED");
        var edge = read("monitor_delivery:71");
        assertThat(edge.at("/condition/threshold").asInt()).isEqualTo(80);
        assertThat(edge.path("incidentRef").asText()).isEqualTo("ops:81");
        assertThat(edge.path("investigationStatus").asText()).isEqualTo("INTERRUPTED");
        var notification = read("monitor_delivery:73");
        assertThat(notification.path("destinationKind").asText()).isEqualTo("NOTIFICATION");
        assertThat(notification.path("reason").asText()).isEqualTo("SCOPE_CHANGED");
        assertThat(notification.has("incidentRef")).isFalse();
        assertThat(read("monitor_run:21").path("deliveries").size()).isEqualTo(3);
        var plan = read("ops_plan:41");
        assertThat(plan.path("version").asInt()).isEqualTo(8);
        assertThat(plan.at("/incidents/0/investigationPlanVersion").asInt()).isEqualTo(7);
        assertThat(plan.at("/rules/0/ref").asText()).isEqualTo("ops_rule:51");
        assertThat(read("ops_rule:51").at("/condition/threshold").asInt()).isEqualTo(75);
        db.update("UPDATE monitor_subscription SET binding_revision=3,agent_id='replacement',generation=4 WHERE id=61");
        assertThat(search("MONITOR_DELIVERY", Map.of("host", "replacement", "generation", 4)).at("/counts/total").asInt(-1))
                .isZero();
        db.update("UPDATE monitor_delivery SET payload_json='PRIVATE',error='PRIVATE' WHERE id=71");
        var missing = read("monitor_delivery:71");
        assertThat(missing.at("/missing/condition").asText()).isEqualTo("EDGE_EVIDENCE_UNAVAILABLE");
        assertThat(missing.toString()).doesNotContain("PRIVATE");
    }

    @Test
    void liveReadingsRequireMatchingRevisionGenerationFreshnessAndTrust() {
        var stale = read("monitor_probe:11");
        assertThat(stale.path("sampleStatus").asText()).isEqualTo("STALE");
        assertThat(stale.has("currentMetrics")).isFalse();
        assertThat(stale.path("trends").size()).isOne();
        assertThat(stale.at("/trends/0/mean").asDouble()).isEqualTo(88.5);
        runAndPoint(22, HI);
        var at = StorageTime.encode(HI);
        db.update("UPDATE monitor_probe SET last_run_at=?,sample_at=? WHERE id=11", at, at);
        db.update("UPDATE monitor_probe_observation SET run_id=22,observed_at=? WHERE probe_id=11", at);
        var fresh = read("monitor_probe:11");
        assertThat(fresh.at("/currentMetrics/0/value").asDouble()).isEqualTo(94);
        db.update("UPDATE monitor_probe SET sample_trusted=FALSE WHERE id=11");
        assertThat(read("monitor_probe:11").path("sampleStatus").asText()).isEqualTo("UNCONFIRMED");
        db.update("UPDATE monitor_probe SET sample_trusted=TRUE,last_status='FAILED' WHERE id=11");
        assertThat(read("monitor_probe:11").has("currentMetrics")).isFalse();
        db.update("UPDATE monitor_probe SET last_status='HEALTHY' WHERE id=11");
        db.update("UPDATE host_identity SET generation=4 WHERE agent_id='host-A'");
        assertThat(read("monitor_probe:11").path("sampleStatus").asText()).isEqualTo("GENERATION_CHANGED");
        assertThat(read("monitor_trigger:31").at("/subscriptions/0/currentGate").asText()).isEqualTo("GENERATION_CHANGED");
        assertThat(read("monitor_metric:121").path("sourceKind").asText()).isEqualTo("SHELL");
        db.update("UPDATE monitor_probe SET version=6,collection_revision=5 WHERE id=11");
        assertThat(read("monitor_run:21").at("/missing/sourceKind").asText()).isEqualTo("PROBE_REVISION_UNAVAILABLE");
        assertThat(read("monitor_probe:11").path("sampleStatus").asText()).isEqualTo("NOT_RECORDED");
        assertThat(read("monitor_trigger:31").at("/missing/triggerMode").asText()).isEqualTo("PROBE_REVISION_UNAVAILABLE");
        db.update("""
                UPDATE monitor_probe SET trigger_mode='LEGACY',alert_state='FIRING',
                    alert_json='{"metric":"value","threshold":70,"channels":["PRIVATE"]}' WHERE id=11
                """);
        var legacy = read("monitor_probe:11");
        assertThat(legacy.at("/legacyCondition/threshold").asInt()).isEqualTo(70);
        assertThat(legacy.at("/missing/legacyDelivery").asText()).isEqualTo("LEGACY_RECEIPT_NOT_RECORDED");
        assertThat(legacy.toString()).doesNotContain("PRIVATE");
    }

    @Test
    void retainedCountsUnknownMeasurementsAndBoundedRelatedRowsHaveDistinctCoverage() {
        db.update("UPDATE monitor_metric_point SET metric_key='token-PRIVATE',unit='PRIVATE' WHERE id=121");
        var metric = read("monitor_metric:121");
        assertThat(metric.path("value").isNull()).isTrue();
        assertThat(metric.toString()).doesNotContain("PRIVATE");
        db.update("UPDATE monitor_probe_run SET finished_at=? WHERE id=21", StorageTime.encode(LO.plusSeconds(20)));
        assertThat(retention().cleanupBatch(StorageTime.encode(NOW))).isOne();
        assertPruned(search("MONITOR_METRIC", Map.of("probeId", 11)), 0);
        assertComplete(search("MONITOR_RUN", Map.of("probeId", 11)), 1);
        assertThat(read("monitor_run:21").at("/missing/metrics").asText()).isEqualTo("POINTS_NOT_RETAINED");
        assertThat(site.visibleTitles(VIEWER, Set.of("monitor_metric:121"))).isEmpty();
        for (int id = 1; id <= 17; id++) {
            db.update("""
                    INSERT INTO monitor_subscription(trigger_id,destination,authorized_metric)
                    VALUES(31,?,'value')
                    """, "NOTIFY:PRIVATE-" + id);
        }
        assertThat(search("MONITOR_TRIGGER", Map.of()).at("/counts/total").asInt()).isOne();
        var trigger = read("monitor_trigger:31");
        assertThat(trigger.path("subscriptions").size()).isEqualTo(16);
        assertThat(trigger.at("/missing/subscriptions").asText()).isEqualTo("PREVIEW_LIMIT");
        assertThat(trigger.toString()).doesNotContain("PRIVATE");
    }

    @Test
    void cleanupAndWatermarksCommitTogetherAndSurviveLongerOrDisabledRetention() {
        var retention = retention();
        var now = StorageTime.encode(NOW);
        db.update("UPDATE monitor_probe SET raw_run_count=1 WHERE id=11");
        db.update("""
                INSERT INTO monitor_probe(id,name,kind,target,interval_seconds,timeout_seconds,created_by,created_at)
                VALUES(12,'untouched','TCP','PRIVATE',60,10,811,?)
                """, StorageTime.encode(LO.minusSeconds(86400)));
        new TransactionTemplate(transactions).executeWithoutResult(tx -> {
            assertThat(retention.cleanupBatch(now)).isEqualTo(2);
            assertThat(rawCount()).isZero();
            tx.setRollbackOnly();
        });
        assertThat(rawCount()).isOne();
        for (String domain : List.of("MONITOR_RUN", "MONITOR_METRIC")) assertComplete(search(domain, Map.of()), 1);

        assertThat(retention.cleanupBatch(now)).isEqualTo(2);
        assertThat(rawCount()).isZero();
        db.update("UPDATE monitor_probe SET retention_days=365 WHERE id=11");
        for (String domain : List.of("MONITOR_RUN", "MONITOR_METRIC")) {
            assertPruned(search(domain, Map.of("probeId", 11)), 0);
            assertComplete(search(domain, Map.of("probeId", 12)), 0);
            assertComplete(search(domain, Map.of("period", Map.of("kind", "DATE", "date", "2026-12-13"))), 0);
            assertComplete(search(domain, Map.of("period", Map.of("kind", "TODAY"))), 0);
        }
        db.update("UPDATE monitor_probe SET retention_enabled=FALSE,target_generation=4 WHERE id=11");
        for (String domain : List.of("MONITOR_RUN", "MONITOR_METRIC")) {
            assertPruned(search(domain, Map.of()), 0);
            assertPruned(search(domain, Map.of("host", "host-A", "generation", 3)), 0);
        }
        runAndPoint(22, LO.plusSeconds(60));
        for (String domain : List.of("MONITOR_RUN", "MONITOR_METRIC")) assertPruned(search(domain, Map.of()), 1);
    }

    @Test
    void capTracksActualEventTimesAcrossMidnightAndAnOlderCleanupBelowTheCap() {
        // The next ID has an earlier timestamp: the retained minimum cannot locate the cap victim.
        runAndPoint(22, LO.minusNanos(1_000));
        db.update("UPDATE monitor_probe_run SET finished_at=? WHERE id=21", StorageTime.encode(HI));
        db.update("UPDATE monitor_metric_point SET recorded_at=? WHERE run_id=21", StorageTime.encode(HI));
        db.update("""
                INSERT INTO monitor_probe_run(id,probe_id,probe_version,status,started_at,finished_at)
                SELECT run_id,11,5,'HEALTHY',?,? FROM SYSTEM_RANGE(1000,12997) AS numbers(run_id)
                """, StorageTime.encode(HI), StorageTime.encode(HI));
        db.update("UPDATE monitor_probe SET raw_run_count=12000 WHERE id=11");
        MonitorPruningFixture.trim(db, transactions, 11);
        var earlier = Map.<String, Object>of("period", Map.of("kind", "DATE", "date", "2026-12-12"));
        var today = Map.<String, Object>of("period", Map.of("kind", "TODAY"));
        assertComplete(search("MONITOR_RUN", earlier), 0);
        assertComplete(search("MONITOR_RUN", Map.of()), 1);
        db.update("""
                INSERT INTO monitor_probe_run(id,probe_id,probe_version,status,started_at,finished_at)
                VALUES(12998,11,5,'HEALTHY',?,?)
                """, StorageTime.encode(HI), StorageTime.encode(HI));
        db.update("UPDATE monitor_probe SET raw_run_count=12001 WHERE id=11");
        MonitorPruningFixture.trim(db, transactions, 11);
        assertThat(rawCount()).isEqualTo(12_000);
        assertPruned(search("MONITOR_RUN", Map.of()), 0);
        assertComplete(search("MONITOR_METRIC", Map.of()), 0);
        assertPruned(search("MONITOR_METRIC", today), 0);
        assertComplete(search("MONITOR_RUN", today), 11_999);

        assertThat(retention().cleanupBatch(StorageTime.encode(NOW))).isEqualTo(2);
        db.update("UPDATE monitor_probe SET retention_enabled=FALSE WHERE id=11");
        assertThat(rawCount()).isEqualTo(11_999);
        assertThat(db.queryForObject("SELECT COUNT(*) FROM monitor_probe_run WHERE probe_id=11", Long.class))
                .isEqualTo(rawCount());
        assertPruned(search("MONITOR_RUN", Map.of()), 0);
        assertPruned(search("MONITOR_METRIC", today), 0);
        for (String domain : List.of("MONITOR_RUN", "MONITOR_METRIC")) {
            assertPruned(search(domain, Map.of("period", Map.of("kind", "DATE", "date", "2026-12-13"))), 0);
            assertComplete(search(domain, earlier), 0);
        }
    }

    private MonitorRetentionService retention() {
        db.update("UPDATE monitor_retention_settings SET cleanup_time='00:00:00' WHERE id=1");
        db.update("UPDATE monitor_probe SET retention_enabled=TRUE,retention_days=1 WHERE id=11");
        return MonitorPruningFixture.retention(db, transactions);
    }

    private long rawCount() {
        return db.queryForObject("SELECT raw_run_count FROM monitor_probe WHERE id=11", Long.class);
    }

    private static void assertPruned(JsonNode page, int retained) {
        assertThat(page.path("coverage").asText()).isEqualTo("PARTIAL");
        assertThat(page.at("/missing/total").asText()).isEqualTo("RAW_HISTORY_RETENTION_LIMIT");
        assertThat(page.at("/counts/total").isNull()).isTrue();
        assertThat(page.at("/counts/totalAtLeast").asInt(-1)).isEqualTo(retained);
        assertThat(page.path("items").size()).isEqualTo(retained);
    }

    private static void assertComplete(JsonNode page, int total) {
        assertThat(page.path("coverage").asText()).isEqualTo("COMPLETE");
        assertThat(page.at("/counts/total").asInt(-1)).isEqualTo(total);
    }
}

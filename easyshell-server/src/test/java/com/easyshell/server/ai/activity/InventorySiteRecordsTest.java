package com.easyshell.server.ai.activity;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.dto.TaskTargetSnapshot;
import com.easyshell.server.model.entity.User;
import com.easyshell.server.repository.TaskTargetSnapshotRepository;
import com.easyshell.server.repository.UserRepository;
import com.easyshell.server.security.ActiveUser;
import com.easyshell.server.security.LiteUserAccess;
import com.easyshell.server.support.TemplateH2Database;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.PreparedStatementCreator;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static com.easyshell.server.common.time.StorageTime.encode;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class InventorySiteRecordsTest {
    private static final long ALICE = 801;
    private static final long BOB = 802;
    private static final String ZONE = "Asia/Shanghai";
    private static final Instant NOW = Instant.parse("2026-12-15T01:00:00Z");
    private static final Instant START = Instant.parse("2026-12-13T16:00:00Z");
    private static final Instant END = Instant.parse("2026-12-14T16:00:00Z");
    private static final List<String> DOMAINS = List.of("HOST", "SOFTWARE", "SOFTWARE_CHANGE", "CLUSTER", "CLUSTER_CHANGE", "SCRIPT");
    private final ObjectMapper json = new ObjectMapper();
    private JdbcTemplate db;
    private SiteRecords site;
    private int batches;

    @BeforeEach
    void open() {
        var source = new DriverManagerDataSource(TemplateH2Database.newUrl(";MODE=MySQL;DATABASE_TO_LOWER=TRUE"), "sa", "");
        db = new JdbcTemplate(source) {
            @Override
            public void query(PreparedStatementCreator creator, RowCallbackHandler callback) {
                batches++;
                super.query(creator, callback);
            }
        };
        db.update("""
                INSERT INTO sys_user(id,username,password,role,status)
                VALUES(801,'owner','HIDDEN','viewer',1),(802,'viewer','HIDDEN','viewer',1)
                """);
        var users = mock(UserRepository.class);
        when(users.findById(anyLong())).thenAnswer(call -> {
            Long id = call.getArgument(0);
            var user = new User();
            user.setId(id);
            user.setStatus(db.queryForObject("SELECT status FROM sys_user WHERE id=?", Integer.class, id));
            return Optional.of(user);
        });
        var facts = new HostFactsProjection(json, 86400, 86400, 3600, 3600);
        site = new SiteRecords(new LiteUserAccess(users), new DataSourceTransactionManager(source), List.of(
                new HostRecords(db, facts), new SoftwareRecords(db), new SoftwareChangeRecords(db),
                new ClusterRecords(db), new ClusterChangeRecords(db), new ScriptRecords(db)),
                Clock.fixed(NOW, ZoneOffset.UTC), ZONE);
        host("edge", 3, 1);
    }

    @AfterEach
    void shutdown() { db.execute("SHUTDOWN"); }

    @Test
    void apiAndChatShareOnlyTheSameSafeFactsAcrossAccountsAndBatchEveryDomain() {
        host("192.0.2.22", 2, 2);
        software();
        clusters();
        scripts();
        var api = new ActivityController(site);
        var actor = new ActiveUser(BOB, "viewer");
        var labels = new LinkedHashMap<String, String>();
        assertThat(site.domains(BOB)).extracting(SiteRecordReader.Domain::domain)
                .containsExactlyInAnyOrderElementsOf(DOMAINS);
        for (String domain : DOMAINS) {
            var criteria = query(domain);
            var chat = new LinkedHashMap<>(site.search(ALICE, criteria, ZONE));
            var page = new LinkedHashMap<>(api.search(criteria, actor).getData());
            chat.remove("queryRef");
            page.remove("queryRef");
            assertThat(page).as(domain).isEqualTo(chat);
            assertSafe(page);
            JsonNode result = json.valueToTree(page);
            assertThat(result.at("/counts/total").asInt()).as(domain).isGreaterThan(0);
            var rows = new LinkedHashMap<String, JsonNode>();
            for (JsonNode row : result.path("items")) {
                String ref = row.get("ref").asText();
                labels.put(ref, row.get("title").asText());
                rows.put(ref, row);
                var detail = api.read(ref, actor).getData();
                assertThat(detail).isEqualTo(site.read(ALICE, ref))
                        .containsEntry("title", labels.get(ref)).containsEntry("status", row.get("status").asText());
                assertSafe(detail);
            }
            JsonNode projected = json.valueToTree(site.projections(BOB, domain, rows.keySet()));
            assertThat(projected).isEqualTo(json.valueToTree(rows));
        }
        batches = 0;
        assertThat(site.visibleTitles(BOB, labels.keySet())).isEqualTo(labels);
        assertThat(batches).isEqualTo(DOMAINS.size());
        assertSafe(labels);
        assertThat(db.queryForObject("SELECT COUNT(*) FROM task", Long.class)).isZero();
    }

    @Test
    void overviewCountsActiveIdentitiesBeforePagingAndSeparatesHeartbeatFromLiveness() {
        host("offline", 1, 0);
        host("unstable", 1, 2);
        host("retired", 1, 1);
        db.update("UPDATE host_identity SET active=0 WHERE agent_id='retired'");
        db.update("UPDATE agent SET last_heartbeat=? WHERE id='unstable'", encode(NOW.minusSeconds(92)));
        db.update("UPDATE agent SET last_heartbeat=?,last_heartbeat_epoch_ms=?,registered_at=? WHERE id='edge'",
                encode(START), NOW.minusMillis(500).toEpochMilli(), encode(START));
        db.update("""
                INSERT INTO resource_ai_agent(id,resource_type,resource_id,resource_generation,display_name,template_key,created_at)
                VALUES('old-ai','HOST','edge',2,'HIDDEN','HIDDEN',?),('current-ai','HOST','edge',3,'HIDDEN','HIDDEN',?)
                """, encode(START), encode(END));
        var page = search("HOST", "limit", 1);
        assertThat(page.has("from")).isFalse();
        assertThat(page.has("toExclusive")).isFalse();
        assertThat(page.path("items").size()).isOne();
        assertThat(page.at("/counts/total").asLong()).isEqualTo(3);
        for (String key : List.of("online", "offline", "unstable", "missingHeartbeat", "staleHeartbeat", "aiIdentities")) {
            assertThat(page.at("/counts/" + key).asInt()).as(key).isOne();
        }
        assertThat(page.at("/missing/lastHeartbeatAt").asText()).isEqualTo("NOT_RECORDED");
        String next = page.get("nextCursor").asText();
        var second = search("HOST", "limit", 1, "cursor", next);
        assertThat(ref(second)).isNotEqualTo(ref(page));
        assertThat(second.path("counts")).isEqualTo(page.path("counts"));
        assertThatThrownBy(() -> site.search(ALICE, query("HOST", "limit", 1, "cursor", next), ZONE))
                .isInstanceOf(BusinessException.class);
        var selected = search("HOST", "host", "edge", "generation", 3, "status", "ONLINE");
        assertThat(selected.path("periodKind").asText()).isEqualTo("CURRENT");
        assertThat(selected.at("/items/0/lastHeartbeatAt").asText()).isEqualTo(NOW.minusMillis(500).toString());
        assertThat(selected.at("/items/0/registeredAt").asText()).isEqualTo(START.toString());
        assertThat(selected.at("/items/0/heartbeatState").asText()).isEqualTo("RECENT");
        assertThat(search("HOST", "status", "UNSTABLE").at("/items/0/heartbeatState").asText()).isEqualTo("STALE");
        assertThat(search("HOST", "host", "edge", "generation", 2).at("/counts/total").asLong()).isZero();
        assertThat(search("HOST", "host", "EDGE").at("/counts/total").asLong()).isZero();
        String ref = ref(selected);
        assertThat(site.read(BOB, ref)).containsEntry("aiAgentId", "current-ai").doesNotContainKey("operatedBy");
        db.update("UPDATE host_identity SET generation=4 WHERE agent_id='edge'");
        unavailable(ref);
        assertThat(site.read(BOB, ref(search("HOST", "host", "edge"))))
                .containsEntry("aiIdentity", "NOT_RECORDED").doesNotContainKey("aiAgentId");
    }

    @Test
    void exactGenerationAndSampleTimeFenceMetricsFactsAndInstallationRoles() {
        install();
        job("facts");
        job("inventory");
        db.update("""
                INSERT INTO host_inventory_run(agent_id,generation,actor_id,task_id,job_id,evidence_ref,status,
                    started_at,deadline_at,finished_at,receipt_id,sections_json)
                VALUES('edge',3,801,'inventory','inventory','HIDDEN','COMPLETED',?,?,?,'HIDDEN',
                    '[{"source":"RPM","state":"LIMITED","items":[{"name":"HIDDEN","detail":"HIDDEN"}]}]')
                """, encode(START), encode(START.plusSeconds(40)), encode(START.plusSeconds(10)));
        db.update("""
                INSERT INTO host_facts_run(id,agent_id,generation,actor_id,task_id,job_id,probe_version,status,
                    started_at,deadline_at,finished_at)
                VALUES(17,'edge',3,801,'facts','facts','3','COMPLETED',?,?,?)
                """, encode(NOW.minusSeconds(45)), encode(NOW.plusSeconds(30)), encode(NOW.minusSeconds(30)));
        db.update("""
                INSERT INTO host_facts_section(agent_id,generation,section_code,attempt_run_id,last_attempt_at,
                    state,complete_run_id,observed_at,complete_facts)
                VALUES('edge',3,'OS',17,?,'COMPLETE',17,?,'{"distributionId":"ubuntu","other":"HIDDEN"}'),
                      ('edge',3,'CAPACITY',17,?,'COMPLETE',17,?,'{"ramBytes":"987654","cpuCores":"HIDDEN"}'),
                      ('edge',3,'PACKAGES',17,?,'FAILED',17,?,'{"mysqlServerInstalled":"true"}'),
                      ('edge',3,'SERVICES',17,?,'COMPLETE',17,?,'{"mysqlServerRunning":"true"}'),
                      ('edge',3,'CONTAINERS',17,?,'COMPLETE',17,?,'HIDDEN')
                """, encode(NOW), encode(NOW.minusSeconds(30)), encode(NOW), encode(NOW.minusSeconds(30)),
                encode(NOW), encode(NOW.minusSeconds(30)), encode(NOW), encode(NOW.minusSeconds(3600)),
                encode(NOW), encode(NOW.minusSeconds(30)));
        db.update("""
                UPDATE agent SET last_heartbeat=?,metric_generation=3,metric_sample_id='HIDDEN',
                metric_sampled_at=?,metric_received_at=?,cpu_usage=0,mem_usage=102,disk_usage=23 WHERE id='edge'
                """, encode(NOW), encode(NOW.minusSeconds(5)), encode(NOW));
        String ref = ref(search("HOST"));
        JsonNode record = json.valueToTree(site.read(BOB, ref));
        assertSafe(record);
        assertThat(record.at("/bootstrap/initiatedBy").asLong()).isEqualTo(ALICE);
        assertThat(record.at("/managedInstall/initiatedBy").asLong()).isEqualTo(BOB);
        assertThat(record.at("/managedInstall/verifiedAt").asText()).isEqualTo(START.toString());
        assertThat(record.at("/inventoryRun/finishedAt").asText()).isEqualTo(START.plusSeconds(10).toString());
        assertThat(record.at("/inventorySnapshot/sections/RPM/observations").asInt()).isOne();
        assertThat(record.at("/missing/inventory.RPM").asText()).isEqualTo("LIMITED");
        assertThat(record.at("/facts/OS/values/distribution").asText()).isEqualTo("UBUNTU");
        assertThat(record.at("/facts/CAPACITY/values/ramBytes").asLong()).isEqualTo(987654);
        assertThat(record.at("/facts/PACKAGES/status").asText()).isEqualTo("FAILED");
        assertThat(record.at("/facts/SERVICES/status").asText()).isEqualTo("STALE");
        assertThat(record.at("/facts/CONTAINERS/status").asText()).isEqualTo("UNKNOWN");
        assertThat(record.toString()).doesNotContain("mysqlServerRunning", "mysqlServerInstalled");
        assertThat(record.get("cpuPercent").asDouble()).isZero();
        assertThat(record.get("diskPercent").asDouble()).isEqualTo(23);
        assertThat(record.has("memPercent")).isFalse();
        db.update("UPDATE agent SET metric_sampled_at=? WHERE id='edge'", encode(NOW.minusSeconds(90)));
        JsonNode stale = json.valueToTree(site.read(BOB, ref));
        assertThat(stale.at("/missing/metrics").asText()).isEqualTo("STALE");
        assertThat(stale.has("cpuPercent")).isFalse();
        db.update("UPDATE host_identity SET generation=4 WHERE agent_id='edge'");
        unavailable(ref);
        JsonNode replacement = json.valueToTree(site.read(BOB, ref(search("HOST"))));
        assertThat(replacement.at("/missing/metrics").asText()).isEqualTo("NO_GENERATION_SAMPLE");
        assertThat(replacement.path("facts").isEmpty()).isTrue();
        assertThat(replacement.has("managedInstall")).isFalse();
        assertThat(replacement.has("bootstrap")).isFalse();
        assertThat(replacement.has("inventoryRun")).isFalse();
    }

    @Test
    void storedSoftwareSeparatesPreviousObservationsAndAuditedEditsFromLiveInstalls() {
        software();
        var all = search("SOFTWARE");
        assertThat(all.at("/counts/total").asLong()).isEqualTo(2);
        assertThat(all.at("/counts/previous").asLong()).isOne();
        assertThat(all.at("/missing/installedSoftware").asText()).isEqualTo("INVENTORY_RECORDS_ONLY");
        var previous = search("SOFTWARE", "host", "edge", "status", "PREVIOUS");
        assertThat(previous.at("/items/0/generation").isNull()).isTrue();
        assertThat(previous.at("/items/0/title").asText()).isEqualTo("nginx");
        assertThat(previous.at("/items/0/version").isNull()).isTrue();
        assertThat(search("SOFTWARE", "host", "edge", "generation", 3, "status", "PREVIOUS")
                .at("/counts/total").asLong()).isZero();
        var current = search("SOFTWARE", "host", "edge", "generation", 3);
        assertThat(current.at("/counts/total").asLong()).isOne();
        assertThat(current.at("/items/0/title").asText()).isEqualTo("PostgreSQL");
        assertThat(current.at("/items/0/version").asText()).isEqualTo("15.3");
        assertThat(search("SOFTWARE", "operatorFilter", "ME").at("/counts/total").asLong()).isZero();
        var changes = search("SOFTWARE_CHANGE", "operatorFilter", "SPECIFIC", "operatorId", ALICE,
                "host", "edge", "generation", 3, "status", "CREATE");
        assertThat(changes.at("/counts/total").asLong()).isOne();
        assertThat(changes.at("/items/0/startedAt").asText()).isEqualTo(START.toString());
        assertThat(search("SOFTWARE_CHANGE").at("/counts/total").asLong()).isOne();
        db.update("UPDATE host_inventory_entry SET deleted=TRUE WHERE generation=3");
        unavailable(ref(current));
        assertThat(site.read(BOB, ref(changes))).containsEntry("operatedBy", ALICE).doesNotContainKey("version");
        db.update("UPDATE host_identity SET active=0 WHERE agent_id='edge'");
        unavailable(ref(previous));
    }

    @Test
    void ruleChangeDatesAreCommitTimesAndNeverDerivedFromTheCurrentRoster() {
        clusters();
        var current = search("CLUSTER", "host", "edge", "generation", 3, "status", "ENABLED");
        assertThat(current.at("/counts/total").asLong()).isOne();
        assertThat(current.at("/items/0/memberCount").asLong()).isOne();
        assertThat(search("CLUSTER", "host", "edge", "generation", 2).at("/counts/total").asLong()).isZero();
        JsonNode cluster = json.valueToTree(site.read(BOB, ref(current)));
        assertThat(cluster.at("/currentMembers/0/generation").asLong()).isEqualTo(3);
        assertThat(cluster.at("/currentMembers/0/pinned").asBoolean()).isTrue();
        assertThat(cluster.get("ruleVersion").asLong()).isEqualTo(2);
        assertThat(cluster.at("/ruleBatches/0/status").asText()).isEqualTo("FAILED");
        assertThat(cluster.at("/ruleBatches/0/added").isMissingNode()).isTrue();
        assertThat(cluster.at("/ruleBatches/2/removed").asLong()).isOne();
        assertThat(cluster.at("/missing/membershipHistory").asText()).isEqualTo("NO_COMPLETE_MEMBERSHIP_SNAPSHOTS");
        var history = search("CLUSTER_CHANGE", "limit", 1);
        assertThat(history.at("/counts/total").asLong()).isEqualTo(2);
        assertThat(history.at("/counts/batches").asLong()).isOne();
        assertThat(history.at("/counts/added").asLong()).isOne();
        assertThat(history.at("/counts/removed").asLong()).isOne();
        assertThat(history.at("/missing/manualMembershipChanges").isTextual()).isTrue();
        var next = search("CLUSTER_CHANGE", "limit", 1, "cursor", history.get("nextCursor").asText());
        assertThat(ref(next)).isNotEqualTo(ref(history));
        assertThat(next.path("nextCursor").isNull()).isTrue();
        var removed = search("CLUSTER_CHANGE", "host", "edge", "generation", 2, "status", "REMOVE");
        assertThat(removed.at("/counts/total").asLong()).isOne();
        assertThat(search("CLUSTER_CHANGE", "host", "edge", "generation", 3).at("/counts/total").asLong()).isZero();
        assertThat(search("CLUSTER_CHANGE", "operatorFilter", "ME").at("/counts/total").asLong()).isZero();
        var detail = site.read(BOB, ref(removed));
        assertThat(detail).containsEntry("ruleVersion", 1L).containsEntry("generation", 2L)
                .containsEntry("memberBefore", true).containsEntry("reason", "TAG_ABSENT")
                .containsEntry("appliedAt", START.toString()).containsEntry("operatedBy", ALICE)
                .containsEntry("executionPrincipal", BOB);
        db.update("DELETE FROM cluster_agent WHERE cluster_id=44");
        assertThat(site.read(BOB, ref(removed))).isEqualTo(detail);
        assertThat(site.read(BOB, ref(current))).containsEntry("memberCount", 0L);
    }

    @Test
    void onlySharedLocalScriptRevisionsAndBoundedTaskReferencesAreVisible() {
        scripts();
        for (int i = 0; i < 22; i++) {
            db.update("""
                    INSERT INTO task(id,name,status,timeout_seconds,script_id,created_at,script_content)
                    VALUES(?,'HIDDEN',2,10,51,?,'HIDDEN')
                    """, "task-" + i, encode(START.plusSeconds(i)));
        }
        db.update("INSERT INTO task(id,name,status,timeout_seconds,script_id,created_at) VALUES('pending','HIDDEN',6,10,51,?)",
                encode(NOW));
        assertThat(search("SCRIPT").at("/counts/total").asLong()).isEqualTo(2);
        JsonNode script = json.valueToTree(site.read(BOB, "script:51"));
        assertSafe(script);
        assertThat(script.get("source").asText()).isEqualTo("LOCAL_LIBRARY");
        assertThat(script.get("version").asInt()).isEqualTo(4);
        assertThat(script.get("createdBy").asLong()).isEqualTo(ALICE);
        assertThat(script.has("operatedBy")).isFalse();
        assertThat(script.get("taskReferences").size()).isEqualTo(20);
        assertThat(script.at("/taskReferences/0/ref").asText()).isEqualTo("task:task-21");
        assertThat(script.at("/taskReferences/0/version").isMissingNode()).isTrue();
        assertThat(script.at("/missing/taskScriptVersion").asText()).isEqualTo("NOT_RECORDED_ON_TASK");
        assertThat(script.at("/missing/taskReferences").asText()).isEqualTo("DETAIL_LIMIT");
        unavailable("script:53");
        unavailable("script:54");
        db.update("UPDATE script SET is_public=FALSE WHERE id=51");
        unavailable("script:51");
        assertThat(site.visibleTitles(BOB, Set.of("script:51", "script:52", "script:53", "script:54")))
                .containsOnlyKeys("script:52");
    }

    @Test
    void unsupportedCriteriaNeverWidenAndAccountStatusIsRecheckedEvenForLabels() {
        for (String domain : DOMAINS) {
            invalid(domain, "planId", 1);
            invalid(domain, "probeId", 1);
            invalid(domain, "groupBy", "INVESTIGATION_STATUS");
            invalid(domain, "status", "online");
            invalid(domain, "basis", "ACTIVITY_IN_PERIOD");
            invalid(domain, "host", "192.0.2.22");
            invalid(domain, "limit", 51);
            if (!domain.endsWith("_CHANGE")) invalid(domain, "period", Map.of("kind", "TODAY"));
        }
        for (String domain : List.of("HOST", "CLUSTER", "SCRIPT")) invalid(domain, "operatorFilter", "ME");
        invalid("SCRIPT", "host", "edge");
        invalid("SCRIPT", "host", "edge", "generation", 3);
        var tooMany = IntStream.rangeClosed(1, SiteRecords.LABEL_BATCH_SIZE + 1)
                .mapToObj(n -> "script:" + n).collect(Collectors.toSet());
        assertThatThrownBy(() -> site.visibleTitles(BOB, tooMany)).isInstanceOf(BusinessException.class);
        String ref = ref(search("HOST"));
        db.update("UPDATE sys_user SET status=0 WHERE id=802");
        assertThatThrownBy(() -> site.search(BOB, query("HOST"), ZONE)).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> site.read(BOB, ref)).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> site.visibleTitles(BOB, Set.of(ref))).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> site.projections(BOB, "HOST", Set.of(ref))).isInstanceOf(BusinessException.class);
    }

    private void host(String id, long generation, int status) {
        db.update("INSERT INTO host_identity(agent_id,generation,active) VALUES(?,?,1)", id, generation);
        db.update("""
                INSERT INTO agent(id,status,hostname,ip,os,arch,agent_version,runtime_json)
                VALUES(?,?,'192.0.2.22','192.0.2.22','HIDDEN','HIDDEN','HIDDEN','HIDDEN')
                """, id, status);
    }

    private void job(String id) {
        db.update("INSERT INTO task(id,name,status,timeout_seconds) VALUES(?,'HIDDEN',0,30)", id);
        new TaskTargetSnapshotRepository(db).create(new TaskTargetSnapshot(id,
                List.of(new TaskTargetSnapshot.Target("edge", 3))));
        db.update("INSERT INTO job(id,task_id,agent_id,target_generation,status) VALUES(?,?,'edge',3,0)", id, id);
    }

    private void install() {
        db.update("""
                INSERT INTO agent_bootstrap_session(id,token_hash,agent_id,mode,operation,generation,server_url,status,
                    initiated_by,expires_at,created_at,completed_at,secret_encrypted)
                VALUES('sid','HIDDEN','edge','bound','INSTALL',3,'https://HIDDEN','COMPLETED',801,?,?,?,'HIDDEN')
                """, encode(END), encode(START), encode(START));
        db.update("""
                INSERT INTO host_provision_attempt(id,credential_id,initiated_by,actor_name,operation,target_revision,
                    status,owner_id,summary,stage_log,created_at,updated_at,deadline_at,bootstrap_session_id)
                VALUES('deploy',599,802,'HIDDEN','INSTALL',1,'INSTALLED_VERIFIED','HIDDEN','HIDDEN','HIDDEN',?,?,?,'sid')
                """, encode(START), encode(START), encode(END));
        db.update("""
                INSERT INTO host_managed_install(id,credential_id,attempt_id,install_nonce,target_revision,agent_id,arch,
                    host_key_sha256,binary_sha256,config_sha256,unit_sha256,unit_path,inventory_json,lifecycle,
                    created_at,updated_at,registration_verified_at)
                VALUES('install',599,'deploy','HIDDEN',1,'edge','amd64','HIDDEN','HIDDEN','HIDDEN','HIDDEN',
                    '/etc/HIDDEN','HIDDEN','INSTALLED',?,?,?)
                """, encode(START), encode(START), encode(START));
    }

    private void software() {
        db.update("""
                INSERT INTO host_inventory_entry(agent_id,generation,entry_id,revision,kind,name,name_key,version_value,
                    detail,created_origin,updated_origin,actor_id,confirmed,deleted,evidence_session_id,updated_at)
                VALUES('edge',3,'package:curated',2,'PACKAGE','PostgreSQL','HIDDEN','15.3','HIDDEN','HUMAN','HUMAN',
                    801,TRUE,FALSE,'HIDDEN',?),
                      ('edge',2,'package:curated',1,'PACKAGE','HIDDEN','HIDDEN','1','HIDDEN','HUMAN','HUMAN',
                    801,TRUE,FALSE,'HIDDEN',?),
                      ('edge',3,'package:deleted',1,'PACKAGE','HIDDEN','HIDDEN','1','HIDDEN','HUMAN','HUMAN',
                    801,TRUE,TRUE,'HIDDEN',?)
                """, encode(END), encode(START), encode(START));
        db.update("""
                INSERT INTO host_inventory_entry_audit(agent_id,generation,entry_id,revision,action,actor_id,origin,
                    chat_approved,changed_at,before_json,after_json)
                VALUES('edge',3,'package:curated',1,'CREATE',801,'HUMAN',FALSE,?,NULL,'HIDDEN'),
                      ('edge',3,'package:curated',2,'UPDATE',801,'HUMAN',FALSE,?,'HIDDEN','HIDDEN')
                """, encode(START), encode(END));
        db.update("""
                INSERT INTO host_software_inventory(agent_id,software_name,software_type,software_version,
                    is_docker_container,docker_image,listening_ports,detected_at)
                VALUES('edge','nginx','service','192.0.2.22',FALSE,'HIDDEN','HIDDEN',?)
                """, encode(START));
    }

    private void clusters() {
        db.update("""
                INSERT INTO cluster(id,name,created_by,description,membership_revision)
                VALUES(44,'production',801,'HIDDEN',9),(45,'/etc/HIDDEN',801,'HIDDEN',1)
                """);
        db.update("INSERT INTO cluster_agent(cluster_id,agent_id,created_at) VALUES(44,'edge',?)", encode(END));
        db.update("INSERT INTO cluster_rule_pin(cluster_id,agent_id,pinned_by,pinned_at) VALUES(44,'edge',801,?)", encode(END));
        db.update("""
                INSERT INTO cluster_rule_version(cluster_id,rule_version,name,rule_json,schedule_json,
                    auto_add_field_values_json,created_by,created_at)
                VALUES(44,1,'HIDDEN','HIDDEN','HIDDEN','HIDDEN',801,?),(44,2,'HIDDEN','HIDDEN','HIDDEN','HIDDEN',801,?)
                """, encode(START.minusSeconds(100)), encode(END));
        db.update("""
                INSERT INTO cluster_rule_current(cluster_id,rule_version,executor_id,status,pause_epoch)
                VALUES(44,2,802,'ENABLED',1)
                """);
        for (int id = 1; id <= 3; id++) {
            db.update("""
                    INSERT INTO cluster_rule_batch(id,cluster_id,rule_version,pause_epoch,executor_id,trigger_type,status,
                        queued_at,requested_by,finished_at,membership_revision,count_add,count_remove,lease_token,reason)
                    VALUES(?,44,1,1,802,'MANUAL',?,?,801,?,5,1,1,'HIDDEN','HIDDEN')
                    """, id, id == 3 ? "FAILED" : "APPLIED", encode(START.minusSeconds(2)), encode(id == 2 ? END : START));
            db.update("""
                    INSERT INTO cluster_rule_batch_target(batch_id,agent_id,generation,hostname,member_before,decision,
                        impact,reason,source,evidence_json)
                    VALUES(?,'edge',2,'HIDDEN',TRUE,'MISS','REMOVE','TAG_ABSENT','TAG','HIDDEN'),
                          (?,'other',1,'HIDDEN',FALSE,'MATCH','ADD','HIDDEN','HIDDEN','HIDDEN'),
                          (?,'steady',1,'HIDDEN',TRUE,'MATCH','RETAIN','HIDDEN','HIDDEN','HIDDEN')
                    """, id, id, id);
        }
    }

    private void scripts() {
        db.update("""
                INSERT INTO script(id,name,script_type,content,is_public,is_template,created_by,version,
                    description,supported_os,updated_at)
                VALUES(51,'health-check','shell','HIDDEN',TRUE,FALSE,801,4,'HIDDEN','linux,HIDDEN',?),
                      (52,'echo HIDDEN','HIDDEN','HIDDEN',TRUE,FALSE,801,1,'HIDDEN','',?),
                      (53,'HIDDEN','shell','HIDDEN',FALSE,FALSE,801,1,'HIDDEN','',?),
                      (54,'HIDDEN','shell','HIDDEN',TRUE,TRUE,801,1,'HIDDEN','',?)
                """, encode(START), encode(START), encode(START), encode(START));
    }

    private static Map<String, Object> query(String domain, Object... args) {
        var query = new LinkedHashMap<String, Object>();
        query.put("domain", domain);
        query.put("basis", domain.endsWith("_CHANGE") ? "STARTED_IN_PERIOD" : "CURRENT");
        for (int i = 0; i < args.length; i += 2) query.put((String) args[i], args[i + 1]);
        return query;
    }

    private JsonNode search(String domain, Object... args) {
        return json.valueToTree(site.search(BOB, query(domain, args), ZONE));
    }

    private String ref(JsonNode response) { return response.at("/items/0/ref").asText(); }

    private void invalid(String domain, Object... criteria) {
        assertThatThrownBy(() -> search(domain, criteria)).isInstanceOfSatisfying(BusinessException.class,
                e -> assertThat(e.getCode()).isEqualTo(400));
    }

    private void unavailable(String ref) {
        assertThatThrownBy(() -> site.read(BOB, ref)).isInstanceOfSatisfying(BusinessException.class,
                e -> assertThat(e.getCode()).isEqualTo(404));
        assertThat(site.visibleTitles(BOB, Set.of(ref))).isEmpty();
    }

    private void assertSafe(Object value) {
        assertThat(value.toString()).doesNotContain("HIDDEN", "192.0.2.22", "echo ", "/etc/", "https://",
                "token_hash", "stage_log", "rule_json", "evidence_session", "script_content", "grantId");
    }
}

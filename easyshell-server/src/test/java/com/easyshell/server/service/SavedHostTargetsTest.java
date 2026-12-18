package com.easyshell.server.service;

import com.easyshell.server.common.time.StorageTime;
import com.easyshell.server.model.vo.HostCredentialVO;
import com.easyshell.server.repository.AgentRepository;
import com.easyshell.server.repository.HostCredentialRepository;
import com.easyshell.server.security.LiteUserAccess;
import com.easyshell.server.service.impl.HostProvisionServiceImpl;
import com.easyshell.server.service.impl.SavedHostTargets;
import com.easyshell.server.support.TemplateH2Database;
import com.easyshell.server.util.CryptoUtils;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.Mockito.mock;

class SavedHostTargetsTest {
    private final JdbcTemplate db = new JdbcTemplate(new DriverManagerDataSource(TemplateH2Database.newUrl(), "sa", ""));
    private final ObjectMapper json = new ObjectMapper();
    private final HostProvisionServiceImpl service = new HostProvisionServiceImpl(mock(HostCredentialRepository.class),
            mock(AgentRepository.class), mock(CryptoUtils.class), mock(TransactionTemplate.class),
            new SavedHostTargets(db, new AgentRuntimeService(json, db)));

    SavedHostTargetsTest() {
        ReflectionTestUtils.setField(service, "users", mock(LiteUserAccess.class));
    }

    @AfterEach void close() { db.execute("SHUTDOWN"); }

    @Test void archivesKeepOnlyThePointedAttemptAndPublicTargetFields() throws Exception {
        db.update("""
                INSERT INTO host_credential(id,ip,ssh_port,ssh_username,auth_type,provision_status,host_name,agent_id,
                    latest_attempt_id,archived_at,created_at,updated_at,target_revision,eligible_revision,inspected_at,
                    bootstrap_session_id,host_key_sha256,ssh_password_encrypted,ssh_private_key_encrypted,provision_log,error_message)
                VALUES(1,'192.0.2.1',2222,'ops','key','FAILED','saved','stale','old',CURRENT_TIMESTAMP,
                       '2026-03-01','2026-03-02',4,3,'2026-02-01','session','pin','private-a','private-b','private-c','private-d'),
                      (2,'192.0.2.2',22,'ops','password','SAVED','other',NULL,'missing',NULL,
                       '2026-01-01',NULL,1,NULL,NULL,NULL,NULL,NULL,NULL,NULL,NULL)
                """);
        db.update("INSERT INTO agent(id,hostname,ip,status) VALUES('stale','stale','192.0.2.1',1)");
        db.update("""
                INSERT INTO host_provision_attempt(id,credential_id,initiated_by,actor_name,operation,status,owner_id,
                    summary,stage_log,created_at,updated_at,deadline_at)
                VALUES('old',1,1,'ops','INSPECT','FAILED','owner','FIXED','private-e','2026-01-01',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP),
                      ('new',1,1,'ops','INSTALL','FAILED','owner','OTHER','private-f','2026-02-01',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP),
                      ('unlinked',2,1,'ops','INSTALL','FAILED','owner','OTHER','private-g','2026-03-01',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)
                """);
        var count = new HostBatchReadCount(db);
        var rows = service.listUnified();
        assertThat(count.reads()).isOne();
        assertThat(rows).extracting(HostCredentialVO::getId).containsExactly(1L, 2L);
        var archived = rows.get(0);
        assertThat(archived.getArchived()).isTrue();
        assertThat(archived.getLatestAttemptId()).isEqualTo("old");
        assertThat(archived.getLatestAttemptOperation()).isEqualTo("INSPECT");
        assertThat(archived.getAttemptSummary()).isEqualTo("FIXED");
        assertThat(archived.getHostName()).isEqualTo("saved");
        assertThat(archived.getAgentId()).isNull();
        assertThat(archived.getTargetRevision()).isEqualTo(4L);
        assertThat(archived.getEligibleRevision()).isEqualTo(3L);
        assertThat(archived.getInspectedAt()).isEqualTo("2026-02-01 00:00:00.0");
        assertThat(archived.getBootstrapSessionId()).isEqualTo("session");
        assertThat(archived.getHostKeySha256()).isEqualTo("pin");
        assertThat(archived.getCreatedAt()).isEqualTo(StorageTime.iso(LocalDateTime.of(2026, 3, 1, 0, 0)));
        assertThat(archived.getProvisionLog()).isEmpty();
        assertThat(archived.getErrorMessage()).isNull();
        assertThat(json.writeValueAsString(rows)).doesNotContain("private-");
        assertThat(rows.get(1).getArchived()).isFalse();
        assertThat(rows.get(1).getLatestAttemptId()).isNull();
        assertThat(rows.get(1).getAttemptSummary()).isNull();
        assertThat(rows.get(1).getEligibleRevision()).isNull();
        assertThat(db.queryForObject("""
                SELECT LOWER(sql_statement) FROM information_schema.query_statistics
                WHERE LOWER(sql_statement) LIKE '%from host_credential c%'
                """, String.class)).doesNotContain("ssh_password", "ssh_private_key", "provision_log",
                "error_message", "stage_log", "install_nonce", "inventory_json", "c.agent_id", ".*");
    }

    @Test void ranksOnlyCurrentResolvableLinksAndCountsInstalledRowsIndependently() {
        seedTargets(6);
        db.update("""
                UPDATE agent SET hostname='live',cpu_cores=8,mem_total=4096,cpu_usage=10.5,lifecycle_state='DELETING',
                    runtime_json='{"agentVersion":"v2"}',runtime_generation=7,last_heartbeat='2026-03-03',
                    metric_generation=7,metric_sample_id='fixture',metric_sampled_at=?,metric_received_at=? WHERE id='host-2'
                """, StorageTime.now().minusSeconds(2), StorageTime.now().minusSeconds(1));
        db.update("INSERT INTO host_identity(agent_id,generation,active) VALUES('host-2',7,1)");
        db.update("INSERT INTO agent_bound_key(agent_id,generation,public_key) VALUES('host-2',7,'fixture')");
        install("a", 1, 2, "host-1", "INSTALLED", 2);
        install("b", 1, 2, "host-2", "UNKNOWN", 2);
        install("z", 1, 2, "host-3", "OPERATING", 1);
        install("c", 1, 2, "missing", "PREPARED", 3);
        install("d", 1, 1, "host-3", "INSTALLED", 4);
        install("e", 1, 2, "host-3", "UNINSTALLED", 5);
        install("f", 2, 1, "host-1", "INSTALLED", 1);
        install("g", 3, 2, "missing", "INSTALLED", 1);
        install("h", 4, 2, "host-2", "UNINSTALLED_RESIDUALS", 1);
        install("i", 5, 2, "host-5", "PREPARED", 1);
        install("j", 6, 2, "host-6", "OPERATING", 1);

        var rows = service.listAll();
        assertThat(rows).extracting(HostCredentialVO::getId, HostCredentialVO::getAgentId,
                HostCredentialVO::getManagedInstallAvailable).containsExactlyInAnyOrder(
                tuple(1L, "host-2", false), tuple(2L, null, true), tuple(3L, null, true),
                tuple(4L, "host-2", false), tuple(5L, "host-5", false), tuple(6L, "host-6", false));
        assertThat(rows).filteredOn(row -> "host-2".equals(row.getAgentId())).hasSize(2).allSatisfy(row -> {
            assertThat(row.getHostName()).isEqualTo("live");
            assertThat(row.getHostname()).isEqualTo("live");
            assertThat(row.getCpuCores()).isEqualTo(8);
            assertThat(row.getMemTotal()).isEqualTo(4096L);
            assertThat(row.getCpuUsage()).isEqualTo(10.5);
            assertThat(row.getLastHeartbeat()).isEqualTo(StorageTime.iso(LocalDateTime.of(2026, 3, 3, 0, 0)));
            assertThat(row.getAuthMode()).isEqualTo("bound");
            assertThat(row.getGeneration()).isEqualTo(7L);
            assertThat(row.getLifecyclePending()).isFalse();
            assertThat(row.getLifecycleState()).isEqualTo("DELETING");
            assertThat(row.getRuntime().getAgentVersion()).isEqualTo("v2");
        });
        db.update("UPDATE host_identity SET generation=8 WHERE agent_id='host-2'");
        assertThat(service.listAll()).filteredOn(row -> "host-2".equals(row.getAgentId())).hasSize(2).allSatisfy(row -> {
            assertThat(row.getCpuUsage()).isNull();
            assertThat(row.getRuntime()).isNull();
        });
    }

    @Test void queryGrowthDependsOnDistinctLinkedAgentsOnly() {
        var count = new HostBatchReadCount(db);
        assertThat(service.listAll()).isEmpty();
        assertThat(count.reads()).isOne();
        seedTargets(1002);
        install("shared", 1002, 2, "host-1", "PREPARED", 1);
        int previous = 0;
        for (int size : List.of(1, 100, 1000, 1001)) {
            db.update("""
                    INSERT INTO host_managed_install(id,credential_id,attempt_id,install_nonce,target_revision,agent_id,
                        arch,host_key_sha256,binary_sha256,config_sha256,unit_sha256,unit_path,inventory_json,lifecycle,
                        created_at,updated_at)
                    SELECT CONCAT('install-',id),id,'attempt','nonce',2,CONCAT('host-',id),'amd64','pin','bin',
                           'config','unit','path','[]','INSTALLED',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP
                    FROM host_credential WHERE id>? AND id<=?
                    """, previous, size);
            previous = size;
            var rows = service.listAll();
            assertThat(count.reads()).as("distinct agents: %s", size).isEqualTo(size <= 1000 ? 4 : 7);
            assertThat(rows).hasSize(1002).filteredOn(row -> row.getAgentId() != null).hasSize(size + 1);
            assertThat(rows).filteredOn(HostCredentialVO::getManagedInstallAvailable).hasSize(size);
        }
    }

    private void seedTargets(int size) {
        db.update("""
                INSERT INTO host_credential(id,ip,ssh_port,ssh_username,auth_type,provision_status,target_revision)
                SELECT x,'192.0.2.1',22,'ops','password','SAVED',2 FROM SYSTEM_RANGE(1,?)
                """, size);
        db.update("INSERT INTO agent(id,hostname,ip,status) SELECT CONCAT('host-',id),'agent',ip,1 FROM host_credential");
    }

    private void install(String id, long credential, long revision, String agent, String lifecycle, int day) {
        db.update("""
                INSERT INTO host_managed_install(id,credential_id,attempt_id,install_nonce,target_revision,agent_id,
                    arch,host_key_sha256,binary_sha256,config_sha256,unit_sha256,unit_path,inventory_json,lifecycle,
                    created_at,updated_at)
                VALUES(?,?,'attempt','nonce',?,?,'amd64','pin','bin','config','unit','path','[]',?,?,CURRENT_TIMESTAMP)
                """, id, credential, revision, agent, lifecycle, LocalDateTime.of(2026, 1, day, 0, 0));
    }
}

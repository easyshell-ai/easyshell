package com.easyshell.server.service;

import com.easyshell.server.model.entity.Agent;
import com.easyshell.server.support.TemplateH2Database;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.List;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

class AgentRuntimeBatchTest {
    private final JdbcTemplate jdbc = new JdbcTemplate(new DriverManagerDataSource(
            TemplateH2Database.newUrl(";MODE=MySQL;DATABASE_TO_LOWER=TRUE"), "sa", ""));
    private final AgentRuntimeService runtime = new AgentRuntimeService(new ObjectMapper(), jdbc);

    @Test
    void onlySavedSshAllocationsAreHiddenUntilRegistration() {
        jdbc.update("INSERT INTO sys_user(id,username,password,role,status) VALUES(7,'operator','hash','USER',1)");
        var now = Instant.now();
        for (String id : List.of("saved", "manual", "old-generation", "registered")) {
            jdbc.update("INSERT INTO agent(id,hostname,ip,status) VALUES(?,'same-name','0.0.0.0',0)", id);
            jdbc.update("INSERT INTO host_identity(agent_id,generation,active) VALUES(?,1,1)", id);
            session(id, id, "WAITING", "bound", now, now.plusSeconds(120));
        }
        jdbc.update("UPDATE agent_bootstrap_session SET generation=1");
        jdbc.update("UPDATE host_identity SET generation=2 WHERE agent_id='old-generation'");
        jdbc.update("UPDATE agent SET agent_version='2.0.7' WHERE id='registered'");
        jdbc.update("""
                INSERT INTO host_credential(ip,ssh_port,ssh_username,auth_type,provision_status,bootstrap_session_id)
                SELECT id,22,'root','key','FAILED',id FROM agent WHERE id<>'manual'
                """);
        assertThat(runtime.inventory(7L)).extracting(Agent::getId)
                .containsExactlyInAnyOrder("manual", "old-generation", "registered");
        assertThat(runtime.detail(7L, "saved")).isPresent();
        var targets = new com.easyshell.server.service.impl.SavedHostTargets(jdbc, runtime).list();
        assertThat(targets).filteredOn(t -> "saved".equals(t.getBootstrapSessionId()))
                .singleElement().satisfies(t -> assertThat(t.getAgentId()).isNull());
        jdbc.update("UPDATE agent SET registered_at=CURRENT_TIMESTAMP WHERE id='saved'");
        assertThat(runtime.inventory(7L)).extracting(Agent::getId).contains("saved");
    }

    @Test
    void inventoryJoinsCurrentAccountAndGenerationInOneReadWithoutReturningStaleSamples() {
        jdbc.update("INSERT INTO sys_user(id,username,password,role,status) VALUES(7,'operator','hash','USER',1)");
        var now = com.easyshell.server.common.time.StorageTime.now().minusSeconds(1);
        jdbc.update("""
                INSERT INTO agent(id,hostname,ip,status,metric_generation,metric_sample_id,metric_sampled_at,
                        metric_received_at,cpu_usage,mem_usage,runtime_generation,runtime_json)
                SELECT CONCAT('h',n),'fixture','192.0.2.1',1,3,'sample',?,?,0,43,3,'{"agentVersion":"test"}'
                FROM SYSTEM_RANGE(1,1003) AS ids(n)
                """, now, now);
        jdbc.update("INSERT INTO host_identity(agent_id,generation,active) SELECT id,3,1 FROM agent");
        jdbc.update("UPDATE host_identity SET generation=4 WHERE agent_id='h2'");
        jdbc.update("UPDATE host_identity SET active=0 WHERE agent_id='h1001'");
        jdbc.update("UPDATE host_identity SET agent_id='H1002' WHERE agent_id='h1002'");
        jdbc.update("DELETE FROM host_identity WHERE agent_id='h1003'");
        jdbc.update("UPDATE agent SET metric_sampled_at=? WHERE id='h3'", now.minusSeconds(100));
        jdbc.update("INSERT INTO agent_bound_key(agent_id,generation,public_key) VALUES('h1',3,'fixture')");
        var count = new HostBatchReadCount(jdbc);
        var rows = runtime.inventory(7L);
        assertThat(count.reads()).isOne();
        assertThat(rows).hasSize(1000).extracting(Agent::getId).doesNotContain("h1001", "h1002", "h1003");
        assertThat(rows.get(0).getAuthMode()).isEqualTo("bound");
        assertThat(rows.get(0).getCpuUsage()).isZero();
        assertThat(rows.get(0).getRuntime().getAgentVersion()).isEqualTo("test");
        var replaced = rows.stream().filter(a -> a.getId().equals("h2")).findFirst().orElseThrow();
        assertThat(replaced.getGeneration()).isEqualTo(4L);
        assertThat(replaced.getRuntime()).isNull();
        assertThat(replaced.getMemUsage()).isNull();
        assertThat(runtime.detail(7L, "h2")).hasValueSatisfying(detail -> {
            assertThat(detail.getRuntime()).isNull();
            assertThat(detail.getMemUsage()).isNull();
            assertThat(detail.getGeneration()).isEqualTo(4L);
        });
        assertThat(count.reads()).isOne();
        assertThat(runtime.detail(7L, "H1")).isEmpty();
        assertThat(rows.stream().filter(a -> a.getId().equals("h3")).findFirst().orElseThrow().getCpuUsage()).isNull();
        jdbc.update("UPDATE sys_user SET status=0 WHERE id=7");
        assertThat(runtime.inventory(7L)).isEmpty();
        assertThat(runtime.inventory(8L)).isEmpty();
    }

    @Test
    void readsOnlyTwoSetsPerThousandDistinctHosts() {
        var agents = IntStream.rangeClosed(1, 1001).mapToObj(n -> agent("host-" + n)).toList();
        jdbc.batchUpdate("INSERT INTO host_identity(agent_id,generation,active) VALUES(?,?,1)",
                IntStream.rangeClosed(1, 1001).mapToObj(n -> new Object[]{"host-" + n, n}).toList());
        var count = new HostBatchReadCount(jdbc);
        runtime.enrich(List.of());
        assertThat(count.reads()).isZero();
        for (int size : List.of(1, 42, 100, 1000, 1001)) {
            runtime.enrich(agents.subList(0, size));
            assertThat(count.reads()).as("hosts: %s", size).isEqualTo(size <= 1000 ? 2 : 4);
            for (int index = 0; index < size; index++) {
                assertThat(agents.get(index).getGeneration()).isEqualTo(index + 1L);
                assertThat(agents.get(index).getAuthMode()).isEqualTo("legacy");
                assertThat(agents.get(index).getLifecyclePending()).isFalse();
            }
        }
    }

    @Test
    void latestUnexpiredSessionOnlyOverridesNeverRegisteredHostsAndParsingIsPerInstance() {
        jdbc.update("INSERT INTO host_identity(agent_id,generation,active) VALUES('shared',7,1),('inactive',11,0)");
        jdbc.update("INSERT INTO agent_bound_key(agent_id,generation,public_key) VALUES('shared',7,'fixture')");
        var now = Instant.now();
        session("a", "shared", "WAITING", "bound", now, now.plusSeconds(120));
        session("b", "shared", "WAITING", "legacy", now, now.plusSeconds(120));
        session("c", "shared", "WAITING", "bound", now.plusSeconds(1), now.minusSeconds(1));
        session("d", "shared", "FAILED", "bound", now.plusSeconds(2), now.plusSeconds(120));
        session("e", "allocated", "WAITING", "bound", now, now.plusSeconds(120));
        var never = agent("shared");
        never.setRuntimeGeneration(7L);
        never.setRuntimeJson("{\"agentVersion\":\"test\"}");
        var beat = agent("shared");
        beat.setRuntimeGeneration(7L);
        beat.setLastHeartbeat(LocalDateTime.now());
        beat.setRuntimeJson("bad snapshot");
        var version = agent("shared");
        version.setAgentVersion("test");
        var registered = agent("shared");
        registered.setRegisteredAt(LocalDateTime.now());
        var inactive = agent("inactive");
        inactive.setGeneration(11L);
        var allocated = agent("allocated");
        var blank = agent(" ");
        runtime.enrich(Arrays.asList(beat, null, never, inactive, allocated, version, registered, blank));
        assertThat(never.getAuthMode()).isEqualTo("legacy");
        assertThat(never.getGeneration()).isEqualTo(7L);
        assertThat(never.getRuntime().getAgentVersion()).isEqualTo("test");
        assertThat(beat.getRuntime()).isNull();
        for (var known : List.of(beat, version, registered)) {
            assertThat(known.getLifecyclePending()).isTrue();
            assertThat(known.getAuthMode()).isEqualTo("bound");
        }
        assertThat(allocated.getGeneration()).isNull();
        assertThat(allocated.getAuthMode()).isEqualTo("bound");
        assertThat(allocated.getLifecyclePending()).isTrue();
        assertThat(inactive.getGeneration()).isNull();
        assertThat(blank.getAuthMode()).isEqualTo("legacy");
        var single = agent("shared");
        runtime.enrich(single);
        assertThat(single.getAuthMode()).isEqualTo(never.getAuthMode());
        single.setAgentVersion("active");
        runtime.enrich(single);
        assertThat(single.getAuthMode()).isEqualTo("bound");
    }

    private static Agent agent(String id) {
        var agent = new Agent();
        agent.setId(id);
        return agent;
    }

    private void session(String id, String agent, String status, String mode, Instant created, Instant expires) {
        jdbc.update("""
                INSERT INTO agent_bootstrap_session(id,token_hash,agent_id,status,mode,operation,server_url,
                                                    initiated_by,created_at,expires_at)
                VALUES(?,?,?,?,?,'INSTALL','https://example.test',1,?,?)
                """, id, AgentBootstrapService.hash(id), agent, status, mode, Timestamp.from(created), Timestamp.from(expires));
    }
}

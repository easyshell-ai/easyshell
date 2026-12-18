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
        never.setRuntimeJson("{\"agentVersion\":\"test\"}");
        var beat = agent("shared");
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

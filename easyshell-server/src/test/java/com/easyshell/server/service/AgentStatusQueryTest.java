package com.easyshell.server.service;

import com.easyshell.server.common.time.StorageTime;
import com.easyshell.server.repository.AgentRepository;
import com.easyshell.server.repository.MetricSnapshotRepository;
import com.easyshell.server.support.MigratedH2TestSupport;
import com.easyshell.server.websocket.AgentWebSocketHandler;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.persistence.EntityManagerFactory;
import org.hibernate.SessionFactory;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

@DataJpaTest(showSql = false, properties = "spring.jpa.properties.hibernate.generate_statistics=true")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@ActiveProfiles("test")
class AgentStatusQueryTest extends MigratedH2TestSupport {
    @Autowired JdbcTemplate db;
    @Autowired AgentRepository agents;
    @Autowired EntityManagerFactory factory;
    @Autowired PlatformTransactionManager transactions;

    @Test
    void oneScanWithoutLocksForLongPeriodHosts() {
        var heartbeat = Instant.now().minusSeconds(100);
        db.update("INSERT INTO system_config(config_key,config_value) VALUES('agent.heartbeat.interval','60')");
        db.update("""
                INSERT INTO agent(id,hostname,ip,status,last_heartbeat_epoch_ms,last_heartbeat,runtime_generation,runtime_updated_at,runtime_json)
                SELECT CONCAT('host-',x),'host','127.0.0.1',1,?,?,3,?,? FROM SYSTEM_RANGE(1,1000)
                """, heartbeat.toEpochMilli(), StorageTime.encode(heartbeat), StorageTime.encode(heartbeat), AgentStatusMonitorTest.runtime(60));
        db.update("INSERT INTO host_identity(agent_id,generation,active) SELECT id,3,1 FROM agent WHERE id LIKE 'host-%'");
        db.update("""
                INSERT INTO agent_config_override(agent_id,config_json,updated_by,updated_at)
                SELECT id,'{"heartbeatInterval":120}',1,CURRENT_TIMESTAMP FROM agent WHERE id LIKE 'host-1%'
                """);
        var identities = mock(HostIdentityService.class);
        var monitor = monitor(identities);
        var stats = factory.unwrap(SessionFactory.class).getStatistics();
        stats.clear();
        monitor.checkAgentStatus();
        assertThat(stats.getPrepareStatementCount()).isOne();
        verifyNoInteractions(identities);
    }

    @Test
    void onlyLatestSameGenerationReportCanBridgeADownshiftAndLegacyTimesStillExpire() {
        Instant heartbeat = Instant.now().minusSeconds(130);
        db.update("INSERT INTO system_config(config_key,config_value,updated_at) VALUES('agent.heartbeat.interval','30',?)",
                StorageTime.encode(heartbeat.plusSeconds(110)));
        db.update("""
                INSERT INTO agent(id,hostname,ip,status,last_heartbeat,last_heartbeat_epoch_ms,
                                  runtime_generation,runtime_updated_at,runtime_json)
                SELECT CONCAT('node-',x),'host','127.0.0.1',1,?,?,3,?,? FROM SYSTEM_RANGE(1,6)
                """, StorageTime.encode(heartbeat), heartbeat.toEpochMilli(), StorageTime.encode(heartbeat),
                AgentStatusMonitorTest.runtime(120));
        db.update("INSERT INTO host_identity(agent_id,generation,active) SELECT id,3,1 FROM agent WHERE id LIKE 'node-%'");
        db.update("UPDATE agent SET runtime_generation=2 WHERE id='node-2'");
        db.update("UPDATE agent SET runtime_updated_at=? WHERE id='node-3'", StorageTime.encode(heartbeat.minusSeconds(1)));
        db.update("UPDATE agent SET last_heartbeat_epoch_ms=NULL,runtime_json=NULL WHERE id='node-4'");
        db.update("UPDATE agent SET last_heartbeat_epoch_ms=? WHERE id='node-5'", Instant.now().toEpochMilli());
        db.update("UPDATE host_identity SET active=0 WHERE agent_id='node-6'");
        var threshold = heartbeat.plusSeconds(70);
        assertThat(agents.findStatusCandidates(threshold.toEpochMilli(), StorageTime.encode(threshold)))
                .extracting(AgentRepository.HeartbeatStatus::getId)
                .containsExactlyInAnyOrder("node-1", "node-2", "node-3", "node-4");
        monitor(new HostIdentityService(db, agents)).checkAgentStatus();
        assertThat(db.queryForList("SELECT status FROM agent WHERE id LIKE 'node-%' ORDER BY id", Integer.class))
                .containsExactly(1, 0, 0, 0, 1, 1);
    }

    private AgentStatusMonitor monitor(HostIdentityService identities) {
        return new AgentStatusMonitor(agents, mock(MetricSnapshotRepository.class), mock(TaskService.class),
                mock(AgentWebSocketHandler.class), identities, new TransactionTemplate(transactions), new ObjectMapper());
    }
}

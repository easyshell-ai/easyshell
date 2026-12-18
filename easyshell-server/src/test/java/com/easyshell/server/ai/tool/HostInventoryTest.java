package com.easyshell.server.ai.tool;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.common.time.StorageTime;
import com.easyshell.server.repository.AgentRepository;
import com.easyshell.server.repository.AgentTagRepository;
import com.easyshell.server.repository.MetricSnapshotRepository;
import com.easyshell.server.repository.UserRepository;
import com.easyshell.server.service.ClusterCustomFieldService;
import com.easyshell.server.service.HostAclService;
import com.easyshell.server.service.HostIdentityService;
import com.easyshell.server.support.MigratedH2TestSupport;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.persistence.EntityManagerFactory;
import org.hibernate.SessionFactory;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import java.util.List;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

@DataJpaTest(showSql = false, properties = "spring.jpa.properties.hibernate.generate_statistics=true")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@ActiveProfiles("test")
class HostInventoryTest extends MigratedH2TestSupport {
    @Autowired JdbcTemplate db;
    @Autowired AgentRepository agents;
    @Autowired AgentTagRepository tags;
    @Autowired MetricSnapshotRepository snapshots;
    @Autowired UserRepository users;
    @Autowired EntityManagerFactory persistence;

    @Test void globalReadsBatchSharedTagsAndRecheckGenerationAtDisclosure() {
        db.update("INSERT INTO sys_user(id,username,password,status,role) VALUES(740,'fixture','unused',1,'USER')");
        db.update("""
                INSERT INTO agent(id,hostname,ip,status)
                SELECT CONCAT('h-',x),CONCAT('node-',x),'127.0.0.1',1 FROM SYSTEM_RANGE(1,502) AS ids(x)
                """);
        db.update("INSERT INTO host_identity(agent_id,generation,active) SELECT id,1,0 FROM agent");
        db.update("INSERT INTO tag(id,name) VALUES(10,'shared')");
        db.update("INSERT INTO agent_tag(agent_id,tag_id) SELECT id,10 FROM agent");
        db.update("INSERT INTO agent_tag(agent_id,tag_id) VALUES('h-1',11)");
        var acl = new HostAclService(new HostIdentityService(db, agents), users);
        var fields = spy(new ClusterCustomFieldService(db, new ObjectMapper()));
        var tool = new HostListTool(agents, tags, acl, fields).forUser(740L, "local");
        var stats = persistence.unwrap(SessionFactory.class).getStatistics();
        for (int n : List.of(0, 1, 500, 501)) {
            db.update("UPDATE host_identity SET active=1 WHERE agent_id IN (SELECT CONCAT('h-',x) FROM SYSTEM_RANGE(1,?) AS ids(x))", n);
            stats.clear();
            String text = tool.listHosts();
            assertThat(text).doesNotContain("node-502");
            assertThat(text.split("shared", -1)).hasSize(n + 1);
            if (n > 0) assertThat(text).contains("shared, unknown");
            assertThat(stats.getPrepareStatementCount()).isLessThanOrEqualTo(2L + 2 * ((n + 499) / 500));
        }
        assertThat(tool.listHostsByStatus(1)).contains("node-501").doesNotContain("node-502", "shared");
        assertThatThrownBy(() -> HostInventory.labels(tags, List.of("h-1"), true)).isInstanceOf(BusinessException.class);
        doAnswer(call -> {
            db.update("UPDATE host_identity SET generation=2 WHERE agent_id='h-501'");
            return call.callRealMethod();
        }).when(fields).forAgents(any());
        assertThatThrownBy(tool::listHosts).isInstanceOf(BusinessException.class);
    }

    @Test void inventoryDashboardAndFallbackUseOnlyCurrentSamplesWithoutChangingManagedAgents() {
        db.update("INSERT INTO sys_user(id,username,password,status,role) VALUES(740,'fixture','unused',1,'USER')");
        var now = StorageTime.now().minusSeconds(1);
        db.update("""
                INSERT INTO agent(id,hostname,ip,status,metric_generation,metric_sample_id,metric_sampled_at,
                                  metric_received_at,cpu_usage,mem_usage,disk_usage)
                SELECT CONCAT('h-',x),'shared','192.0.2.1',1,3,'sample',?,?,99,98,97
                FROM SYSTEM_RANGE(1,5) AS ids(x)
                """, now, now);
        db.update("INSERT INTO host_identity(agent_id,generation,active) SELECT id,3,1 FROM agent");
        db.update("UPDATE agent SET cpu_usage=0,mem_usage=85,disk_usage=NULL WHERE id='h-1'");
        db.update("UPDATE agent SET metric_sampled_at=? WHERE id='h-2'", now.minusSeconds(90));
        db.update("UPDATE host_identity SET generation=4 WHERE agent_id='h-3'");
        db.update("UPDATE agent SET metric_sample_id=NULL WHERE id='h-4'");
        db.update("UPDATE agent SET cpu_usage=90,mem_usage=NULL,disk_usage=101 WHERE id='h-5'");
        var acl = new HostAclService(new HostIdentityService(db, agents), users);
        var list = new HostListTool(agents, tags, acl, new ClusterCustomFieldService(db, new ObjectMapper()))
                .forUser(740L, "local");
        var monitor = new MonitoringTool(agents, snapshots, acl).forUser(740L, "local");
        var stats = persistence.unwrap(SessionFactory.class).getStatistics();
        stats.clear();

        assertThat(list.listHosts()).contains("CPU: 0.0%", "85.0%", "90.0%", "N/A")
                .doesNotContain("99.0%", "98.0%", "97.0%", "101.0%");
        assertThat(monitor.getDashboardStats()).contains("CPU: 45.0%", "85.0%", "N/A", "ID: h-1", "ID: h-5")
                .doesNotContain("ID: h-2", "ID: h-3", "ID: h-4", "101.0%");
        assertThat(monitor.getHostMetrics("h-1", 1)).contains("CPU: 0.0%", "85.0%", "N/A");
        for (String id : List.of("h-2", "h-3", "h-4")) {
            assertThat(monitor.getHostMetrics(id, 1)).contains("CPU: N/A").doesNotContain("%");
            var managed = agents.findById(id).orElseThrow();
            assertThat(managed.getGeneration()).isNull();
            assertThat(managed.getCpuUsage()).isEqualTo(99.0);
        }
        agents.flush();
        assertThat(stats.getEntityUpdateCount()).isZero();
    }
}

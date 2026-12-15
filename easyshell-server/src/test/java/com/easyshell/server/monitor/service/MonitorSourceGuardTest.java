package com.easyshell.server.monitor.service;

import com.easyshell.server.ai.ops.MonitorSourceFence;
import com.easyshell.server.monitor.model.MonitorProbe;
import com.easyshell.server.support.TemplateH2Database;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

class MonitorSourceGuardTest {
    @Test
    void passiveStopDoesNotRequireLiveTargetButResumeRequiresTheOriginalIdentity() {
        var jdbc = new JdbcTemplate(new DriverManagerDataSource(
                TemplateH2Database.newUrl(";MODE=MySQL;DATABASE_TO_LOWER=TRUE"), "sa", ""));
        var guard = new MonitorSourceGuard(jdbc, mock(MonitorSourceFence.class));
        jdbc.update("INSERT INTO sys_user(id,status,role,username,password) VALUES(73,1,'USER','owner','hash')");
        var source = new MonitorProbe();
        source.setId(42L);
        source.setCreatedBy(73L);
        source.setVersion(3L);
        source.setKind("HEARTBEAT");
        source.setTarget("host-a");
        source.setTargetAgentId("host-a");
        source.setTargetGeneration(4L);
        assertThat(guard.switchCollection(source, 73, 3, false)).isTrue();
        source.setEnabled(false);
        jdbc.update("INSERT INTO agent(id,hostname,ip,status) VALUES('host-a','node','127.0.0.1',1)");
        jdbc.update("INSERT INTO host_identity(agent_id,generation,active) VALUES('host-a',5,1)");
        assertThatThrownBy(() -> guard.switchCollection(source, 73, 3, true)).hasMessage("MONITOR_TARGET_CHANGED");
        jdbc.update("UPDATE host_identity SET generation=4 WHERE agent_id='host-a'");
        assertThat(guard.switchCollection(source, 73, 3, true)).isTrue();

        source.setKind("CLUSTER");
        source.setEnabled(true);
        source.setTarget("35");
        source.setTargetAgentId(null);
        source.setTargetGeneration(null);
        assertThat(guard.switchCollection(source, 73, 3, false)).isTrue();
        source.setEnabled(false);
        assertThatThrownBy(() -> guard.switchCollection(source, 73, 3, true)).hasMessage("MONITOR_TARGET_CHANGED");
        jdbc.update("INSERT INTO cluster(id,name) VALUES(35,'ops')");
        assertThat(guard.switchCollection(source, 73, 3, true)).isTrue();
        jdbc.update("UPDATE sys_user SET status=0 WHERE id=73");
        assertThatThrownBy(() -> guard.switchCollection(source, 73, 3, true)).hasMessage("ACCESS_DENIED");
    }
}

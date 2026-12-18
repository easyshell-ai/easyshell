package com.easyshell.server.service;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.entity.User;
import com.easyshell.server.repository.AgentRepository;
import com.easyshell.server.repository.UserRepository;
import com.easyshell.server.support.TemplateH2Database;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class ClusterCatalogTest {
    private static final class CountingJdbc extends JdbcTemplate {
        int statements;

        CountingJdbc() { super(new DriverManagerDataSource(TemplateH2Database.newUrl(), "sa", "")); }

        @Override protected void applyStatementSettings(java.sql.Statement statement) throws java.sql.SQLException {
            super.applyStatementSettings(statement);
            statements++;
        }
    }

    private final CountingJdbc db = new CountingJdbc();
    private final UserRepository users = mock(UserRepository.class);
    private final HostAclService access = spy(new HostAclService(new HostIdentityService(db, mock(AgentRepository.class)), users));
    private final AgentConnectionProbe sockets = mock(AgentConnectionProbe.class);
    private final ClusterCatalog catalog = new ClusterCatalog(db, access,
            new ClusterCustomFieldService(db, new ObjectMapper()), sockets);

    @BeforeEach void setup() {
        var user = new User();
        user.setStatus(1);
        when(users.findById(7L)).thenReturn(Optional.of(user));
        db.update("INSERT INTO cluster(id,name,membership_revision) VALUES(1,'empty',1),(2,'shared',3)");
        db.update("""
                INSERT INTO agent(id,hostname,ip,status,cpu_usage,mem_usage,disk_usage) VALUES
                ('live','live','192.0.2.1',0,10,20,NULL),('lost','lost','192.0.2.2',1,80,40,90),
                ('retired','retired','192.0.2.3',1,90,90,90)
                """);
        db.update("INSERT INTO host_identity(agent_id,generation,active) VALUES('live',2,1),('lost',3,1),('retired',4,0)");
        db.update("INSERT INTO cluster_agent(cluster_id,agent_id) VALUES(2,'retired'),(2,'lost'),(2,'live')");
        when(sockets.isConnected("live")).thenReturn(true);
    }

    @AfterEach void close() { db.execute("SHUTDOWN"); }

    @Test void visibleMembershipAndMetricsUseConstantQueryCountsAndOneProbePerHost() {
        db.statements = 0;
        assertThat(catalog.chatTargets(7)).containsExactly(
                new ClusterCatalog.ChatTarget(1, "empty", null, 1, List.of()),
                new ClusterCatalog.ChatTarget(2, "shared", null, 3, List.of("live", "lost")));
        int initialReads = db.statements;
        verifyNoInteractions(sockets);
        assertThat(initialReads).isEqualTo(4);
        db.batchUpdate("INSERT INTO cluster(id,name,membership_revision) VALUES(?,?,1)",
                java.util.stream.LongStream.rangeClosed(3, 102).mapToObj(id -> new Object[]{id, "cluster-" + id}).toList());
        db.update("INSERT INTO cluster_agent(cluster_id,agent_id) SELECT id,'live' FROM cluster WHERE id>=3");
        db.statements = 0;
        assertThat(catalog.chatTargets(7)).hasSize(102).last().satisfies(target ->
                assertThat(target.agentIds()).containsExactly("live"));
        assertThat(db.statements).isEqualTo(initialReads);
        db.statements = 0;
        var rows = catalog.list(7);
        assertThat(db.statements).isEqualTo(initialReads + 1);
        assertThat(rows.get(0).getAgentCount()).isZero();
        assertThat(rows.get(1).getAgentCount()).isEqualTo(2);
        assertThat(rows.get(1).getOnlineAgentCount()).isOne();
        assertThat(rows.get(1).getAvgCpuUsage()).isEqualTo(10);
        assertThat(rows.get(1).getAvgMemUsage()).isEqualTo(20);
        assertThat(rows.get(1).getAvgDiskUsage()).isNull();
        verify(sockets).isConnected("live");
        verify(sockets).isConnected("lost");
        verifyNoMoreInteractions(sockets);
    }

    @Test void byAgentUsesOnlyTheValidatedVisibleMembership() {
        db.update("INSERT INTO cluster_agent(cluster_id,agent_id) VALUES(1,'missing')");
        assertThat(catalog.byAgent(7, "live")).singleElement().satisfies(group -> {
            assertThat(group.getId()).isEqualTo(2L);
            assertThat(group.getAgentCount()).isEqualTo(2);
        });
        assertThatThrownBy(() -> catalog.byAgent(7, "retired")).isInstanceOfSatisfying(BusinessException.class,
                failure -> assertThat(failure.getCode()).isEqualTo(403));
    }

    @Test void missingAgentCannotMasqueradeAsAnInvisibleMember() {
        db.update("INSERT INTO cluster_agent(cluster_id,agent_id) VALUES(1,'missing')");
        assertThatThrownBy(() -> catalog.list(7)).isInstanceOfSatisfying(BusinessException.class,
                failure -> assertThat(failure.getCode()).isEqualTo(503));
        assertThatThrownBy(() -> catalog.chatTargets(7)).isInstanceOf(BusinessException.class);
    }

    @Test void staleMembershipAndReinstalledHostNeverPublishMixedViews() {
        for (String mutation : List.of("UPDATE cluster SET membership_revision=membership_revision+1 WHERE id=2",
                "UPDATE host_identity SET generation=generation+1 WHERE agent_id='live'",
                "UPDATE cluster_agent SET cluster_id=1 WHERE agent_id='live'")) {
            doAnswer(call -> { db.update(mutation); return Set.of("live"); }).when(access).requireActiveAgentIds(7);
            assertThatThrownBy(() -> catalog.chatTargets(7)).isInstanceOfSatisfying(BusinessException.class,
                    error -> assertThat(error.getErrorCode()).isEqualTo("CLUSTER_MEMBERS_UNAVAILABLE"));
        }
    }

    @Test void missingAccountAndFailedAccessReadCannotPublishAnEmptyFleet() {
        assertThatThrownBy(() -> catalog.chatTargets(8)).isInstanceOfSatisfying(BusinessException.class,
                failure -> assertThat(failure.getCode()).isEqualTo(403));
        when(users.findById(7L)).thenThrow(new DataAccessResourceFailureException("offline"));
        assertThatThrownBy(() -> catalog.chatTargets(7)).isInstanceOf(DataAccessResourceFailureException.class);
    }
}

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
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class ClusterCatalogTest {
    private static final class CountingJdbc extends JdbcTemplate {
        int statements;
        int changeAt;
        String change;

        CountingJdbc() { super(new DriverManagerDataSource(TemplateH2Database.newUrl(), "sa", "")); }

        @Override protected void applyStatementSettings(java.sql.Statement statement) throws java.sql.SQLException {
            super.applyStatementSettings(statement);
            statements++;
            if (statements == changeAt) update(change);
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
        db.update("INSERT INTO sys_user(id,username,password,role,status) VALUES(7,'reader','fixture','USER',1)");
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

    @Test void chatDetailReadsOnlyCurrentMembersAndFieldsFromTheRequestedCluster() {
        db.update("INSERT INTO cluster_agent(cluster_id,agent_id) VALUES(1,'missing'),(1,'live')");
        db.update("""
                INSERT INTO cluster_custom_field(id,cluster_id,label,field_type,sort_order,created_at) VALUES
                (10,2,'Environment','text',1,CURRENT_TIMESTAMP),(11,2,'Tiers','multi_select',0,CURRENT_TIMESTAMP),
                (12,1,'Private','text',0,CURRENT_TIMESTAMP)
                """);
        db.update("""
                INSERT INTO cluster_agent_field(cluster_id,agent_id,field_id,value_json,updated_at) VALUES
                (2,'live',10,'"production"',CURRENT_TIMESTAMP),(2,'live',11,'["a","b"]',CURRENT_TIMESTAMP),
                (2,'retired',10,'invalid',CURRENT_TIMESTAMP),(2,'live',12,'invalid',CURRENT_TIMESTAMP),
                (1,'live',12,'invalid',CURRENT_TIMESTAMP)
                """);
        db.statements = 0;
        var detail = catalog.chatDetail(7, 2);
        assertThat(db.statements).isEqualTo(7);
        assertThat(detail.name()).isEqualTo("shared");
        assertThat(detail.fields()).extracting(field -> field.getId()).containsExactly(11L, 10L);
        assertThat(detail.members()).containsExactly(
                new ClusterCatalog.ChatMember("live", "live", "192.0.2.1", 0,
                        Map.of(10L, "production", 11L, List.of("a", "b"))),
                new ClusterCatalog.ChatMember("lost", "lost", "192.0.2.2", 1, Map.of()));
        verify(access).matchesGenerations(7, Map.of("live", 2L, "lost", 3L));
        verify(access, never()).requireActiveAgentIds(anyLong());
        verifyNoInteractions(sockets);
        assertThatThrownBy(() -> catalog.chatDetail(7, 1)).isInstanceOf(BusinessException.class);
        db.update("UPDATE cluster_agent_field SET value_json='invalid' WHERE agent_id='live' AND field_id=10");
        assertThatThrownBy(() -> catalog.chatDetail(7, 2)).isInstanceOf(BusinessException.class);
    }

    @Test void chatDetailBatchesGenerationProofAndProjectionAcrossFiveHundredMembers() {
        db.batchUpdate("INSERT INTO agent(id,hostname,ip,status) VALUES(?,?,'192.0.2.4',1)",
                java.util.stream.IntStream.rangeClosed(1, 499).mapToObj(i -> new Object[]{"node-" + i, "node-" + i}).toList());
        db.update("INSERT INTO host_identity(agent_id,generation,active) SELECT id,5,1 FROM agent WHERE id LIKE 'node-%'");
        db.update("INSERT INTO cluster_agent(cluster_id,agent_id) SELECT 2,id FROM agent WHERE id LIKE 'node-%' AND id<>'node-99'");
        db.statements = 0;
        assertThat(catalog.chatDetail(7, 2).members()).hasSize(500);
        assertThat(db.statements).isEqualTo(7);
        db.update("INSERT INTO cluster_agent(cluster_id,agent_id) VALUES(2,'node-99')");
        db.statements = 0;
        var detail = catalog.chatDetail(7, 2);
        assertThat(db.statements).isEqualTo(9);
        assertThat(detail.members()).extracting(ClusterCatalog.ChatMember::id).hasSize(501).doesNotHaveDuplicates()
                .endsWith("node-99");
    }

    @Test void fieldChangesWithoutMembershipChangesInvalidateTheDetail() {
        db.update("INSERT INTO cluster_custom_field(id,cluster_id,label,field_type,created_at) VALUES(10,2,'Zone','text',CURRENT_TIMESTAMP)");
        db.statements = 0;
        db.changeAt = 6;
        db.change = "UPDATE cluster_custom_field SET label='Tier' WHERE id=10";
        assertThatThrownBy(() -> catalog.chatDetail(7, 2)).isInstanceOf(BusinessException.class);
    }

    @Test void chatDetailRejectsRevocationOrIdentityChangesAfterProjection() {
        for (String mutation : List.of("UPDATE cluster SET membership_revision=membership_revision+1 WHERE id=2",
                "UPDATE host_identity SET generation=generation+1 WHERE agent_id='live'",
                "UPDATE host_identity SET active=1 WHERE agent_id='retired'",
                "UPDATE cluster_agent SET cluster_id=1 WHERE agent_id='lost'",
                "UPDATE sys_user SET status=0 WHERE id=7")) {
            db.statements = 0;
            db.change = mutation;
            db.changeAt = 7;
            assertThatThrownBy(() -> catalog.chatDetail(7, 2)).as(mutation).isInstanceOfSatisfying(BusinessException.class,
                    failure -> assertThat(failure.getErrorCode()).isEqualTo("CLUSTER_MEMBERS_UNAVAILABLE"));
            assertThat(db.statements).isEqualTo(8);
        }
    }

    @Test void chatDetailRejectsAliasesOnMembershipIdentityAndFieldOwnerJoins() {
        db.update("UPDATE cluster_agent SET agent_id='LIVE' WHERE agent_id='live'");
        db.execute("ALTER TABLE cluster_agent ALTER COLUMN agent_id VARCHAR_IGNORECASE(64) NOT NULL");
        assertThatThrownBy(() -> catalog.chatDetail(7, 2)).isInstanceOf(BusinessException.class);
        db.update("DELETE FROM cluster_agent WHERE agent_id='LIVE'");
        db.update("UPDATE host_identity SET agent_id='LOST' WHERE agent_id='lost'");
        db.execute("ALTER TABLE host_identity ALTER COLUMN agent_id VARCHAR_IGNORECASE(64) NOT NULL");
        assertThatThrownBy(() -> catalog.chatDetail(7, 2)).isInstanceOf(BusinessException.class);
        db.update("DELETE FROM cluster_agent WHERE agent_id='lost'");
        db.update("INSERT INTO cluster_agent(cluster_id,agent_id) VALUES(2,'live')");
        db.execute("ALTER TABLE cluster_agent_field ALTER COLUMN agent_id VARCHAR_IGNORECASE(64) NOT NULL");
        assertThat(catalog.chatDetail(7, 2).members()).hasSize(1);
        db.update("INSERT INTO cluster_custom_field(id,cluster_id,label,field_type,created_at) VALUES(10,2,'Zone','text',CURRENT_TIMESTAMP)");
        db.update("INSERT INTO cluster_agent_field(cluster_id,agent_id,field_id,value_json,updated_at) VALUES(2,'LIVE',10,'\"secret\"',CURRENT_TIMESTAMP)");
        assertThatThrownBy(() -> catalog.chatDetail(7, 2)).isInstanceOf(BusinessException.class);
    }

    @Test void chatDetailRequiresAuthorityEvenForEmptyClustersAndNeverFallsBackAfterDenial() {
        assertThat(catalog.chatDetail(7, 1).members()).isEmpty();
        assertThatThrownBy(() -> catalog.chatDetail(8, 1)).isInstanceOf(BusinessException.class);
        doReturn(false).when(access).matchesGenerations(eq(7L), anyMap());
        db.statements = 0;
        assertThatThrownBy(() -> catalog.chatDetail(7, 2)).isInstanceOf(BusinessException.class);
        assertThat(db.statements).isOne();
    }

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

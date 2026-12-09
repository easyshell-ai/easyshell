package com.easyshell.server.service;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.dto.InventoryAppearance;
import com.easyshell.server.model.entity.User;
import com.easyshell.server.repository.AgentRepository;
import com.easyshell.server.repository.UserRepository;
import com.easyshell.server.security.LiteUserAccess;
import com.easyshell.server.service.provision.RegistrationDetectionService;
import com.easyshell.server.service.provision.RegistrationPostProcessService;
import com.easyshell.server.support.TemplateH2Database;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class InventoryAppearanceServiceTest {
    private static final InventoryAppearance BLUE_DATABASE = new InventoryAppearance("database", "blue");
    private static final InventoryAppearance DEFAULT = new InventoryAppearance(null, null);
    private static final String PROOF = "a".repeat(64);

    private JdbcTemplate jdbc;
    private TransactionTemplate tx;
    private InventoryAppearanceService appearance;
    private RegistrationPostProcessService registrations;

    @BeforeEach
    void setUp() {
        var source = new DriverManagerDataSource(TemplateH2Database.newUrl(";MODE=MySQL;DATABASE_TO_LOWER=TRUE"), "sa", "");
        jdbc = new JdbcTemplate(source);
        tx = new TransactionTemplate(new JdbcTransactionManager(source));
        var users = mock(UserRepository.class);
        var agents = mock(AgentRepository.class);
        var user = new User();
        user.setStatus(1);
        when(users.findById(1L)).thenReturn(Optional.of(user));
        appearance = new InventoryAppearanceService(jdbc, new LiteUserAccess(users),
                new HostAclService(new HostIdentityService(jdbc, agents), users), agents);
        registrations = new RegistrationPostProcessService(jdbc, mock(RegistrationDetectionService.class));
        ReflectionTestUtils.setField(registrations, "inventoryAppearance", appearance);
    }

    @Test
    void authenticatedRegistrationInheritsOnceAndDoesNotChangeAnUnrelatedHostWithTheSameAddress() {
        agent("registered", 1);
        agent("unrelated", 1);
        credential(11, "bootstrap", "registered", 1);
        jdbc.update("UPDATE agent_bootstrap_session SET mode='legacy',generation=NULL,status='CONSUMED' WHERE id='bootstrap'");
        tx.executeWithoutResult(ignored -> appearance.saveNewCredential(11, BLUE_DATABASE));
        assertThat(appearance.credential(1, 11).appearance()).isEqualTo(BLUE_DATABASE);
        assertThat(appearance.agent(1, "registered").appearance()).isEqualTo(DEFAULT);
        linkedInstall(11, "bootstrap", "registered", "install", PROOF);

        tx.executeWithoutResult(ignored -> registrations.enqueue("registered", 1, PROOF, null));
        assertThat(appearance.hosts(1).agents()).containsOnlyKeys("registered").containsEntry("registered", BLUE_DATABASE);
        assertThat(appearance.agent(1, "unrelated").appearance()).isEqualTo(DEFAULT);
        assertThatThrownBy(() -> appearance.updateCredential(1, 11, DEFAULT))
                .isInstanceOfSatisfying(BusinessException.class, error -> assertThat(error.getCode()).isEqualTo(409));

        tx.executeWithoutResult(ignored -> appearance.updateAgent(1, "registered", 1, DEFAULT));
        tx.executeWithoutResult(ignored -> registrations.enqueue("registered", 1, PROOF, null));
        assertThat(appearance.agent(1, "registered").appearance()).isEqualTo(DEFAULT);
        assertThat(appearance.credential(1, 11).appearance()).isEqualTo(BLUE_DATABASE);
    }

    @Test
    void ambiguousAndStaleLinksCannotClaimAppearance() {
        agent("registered", 2);
        credential(11, "bootstrap", "registered", 1);
        appearance.saveNewCredential(11, BLUE_DATABASE);
        linkedInstall(11, "bootstrap", "registered", "install", PROOF);
        tx.executeWithoutResult(ignored -> registrations.enqueue("registered", 2, PROOF, null));
        assertThat(appearance.agent(1, "registered").appearance()).isEqualTo(DEFAULT);

        jdbc.update("UPDATE agent_bootstrap_session SET generation=2 WHERE id='bootstrap'");
        credential(12, "duplicate-session", "registered", 2);
        linkedInstall(12, "duplicate-session", "registered", "ambiguous", "b".repeat(64));
        tx.executeWithoutResult(ignored -> registrations.enqueue("registered", 2, PROOF, null));
        assertThat(appearance.agent(1, "registered").appearance()).isEqualTo(DEFAULT);
    }

    @Test
    void requiresAnActiveAccountAndCurrentHostGenerationAndRejectsUnlistedAppearance() {
        agent("registered", 2);
        credential(11, "bootstrap", "registered", 2);
        assertThatThrownBy(() -> appearance.hosts(2)).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> appearance.credential(2, 11)).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> tx.executeWithoutResult(ignored ->
                appearance.updateAgent(1, "registered", 1, BLUE_DATABASE)))
                .isInstanceOfSatisfying(BusinessException.class, error -> assertThat(error.getCode()).isEqualTo(409));
        assertThatThrownBy(() -> appearance.updateCredential(1, 11, new InventoryAppearance("database", "#00f")))
                .isInstanceOfSatisfying(BusinessException.class, error -> assertThat(error.getCode()).isEqualTo(400));
        jdbc.update("UPDATE host_identity SET active=0 WHERE agent_id='registered'");
        assertThatThrownBy(() -> appearance.agent(1, "registered")).isInstanceOf(BusinessException.class);
    }

    @Test
    void clusterAppearanceDoesNotChangeMembershipRevisionOrPublishARule() {
        jdbc.update("INSERT INTO cluster(id,name,membership_revision) VALUES(11,'cluster',13)");
        jdbc.update("""
                INSERT INTO cluster_rule_version(cluster_id,rule_version,name,rule_json,schedule_json,
                    auto_add_field_values_json,created_by,created_at)
                VALUES(11,4,'cluster','{}','{}','{}',1,CURRENT_TIMESTAMP(6))
                """);
        jdbc.update("""
                INSERT INTO cluster_rule_current(cluster_id,rule_version,executor_id,status,pause_epoch)
                VALUES(11,4,1,'PAUSED',1)
                """);
        var newIcon = new InventoryAppearance("monitoring", "blue");
        tx.executeWithoutResult(ignored -> appearance.updateCluster(1, 11, newIcon));
        assertThat(appearance.cluster(1, 11).appearance()).isEqualTo(newIcon);
        assertThat(jdbc.queryForObject("SELECT membership_revision FROM cluster WHERE id=11", Long.class)).isEqualTo(13);
        assertThat(jdbc.queryForObject("SELECT name FROM cluster WHERE id=11", String.class)).isEqualTo("cluster");
        assertThat(jdbc.queryForObject("SELECT rule_version FROM cluster_rule_current WHERE cluster_id=11", Long.class)).isEqualTo(4);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM cluster_rule_batch WHERE cluster_id=11", Long.class)).isZero();
        tx.executeWithoutResult(ignored -> appearance.updateCluster(1, 11, DEFAULT));
        assertThat(appearance.cluster(1, 11).appearance()).isEqualTo(DEFAULT);
    }

    private void agent(String id, long generation) {
        jdbc.update("INSERT INTO agent(id,ip,hostname,status) VALUES(?,'192.0.2.1',?,1)", id, id);
        jdbc.update("INSERT INTO host_identity(agent_id,generation,active) VALUES(?,?,1)", id, generation);
    }

    private void credential(long id, String session, String agent, long generation) {
        jdbc.update("""
                INSERT INTO agent_bootstrap_session(id,token_hash,agent_id,mode,operation,generation,server_url,status,
                    initiated_by,expires_at,created_at)
                VALUES(?,?,?,'bound','INSTALL',?,'https://example.test','COMPLETED',1,CURRENT_TIMESTAMP(6),CURRENT_TIMESTAMP(6))
                """, session, session, agent, generation);
        jdbc.update("""
                INSERT INTO host_credential(id,ip,ssh_port,ssh_username,auth_type,provision_status,bootstrap_session_id)
                VALUES(?,'192.0.2.1',22,'root','password','SAVED',?)
                """, id, session);
    }

    private void linkedInstall(long credential, String session, String agent, String install, String proof) {
        String attempt = install + "-attempt";
        jdbc.update("""
                INSERT INTO host_provision_attempt(id,credential_id,initiated_by,actor_name,operation,target_revision,
                    status,owner_id,summary,stage_log,created_at,updated_at,deadline_at,bootstrap_session_id)
                VALUES(?,?,1,'operator','INSTALL',1,'VERIFYING','owner','test','',CURRENT_TIMESTAMP(6),
                       CURRENT_TIMESTAMP(6),CURRENT_TIMESTAMP(6),?)
                """, attempt, credential, session);
        jdbc.update("""
                INSERT INTO host_managed_install(id,credential_id,attempt_id,install_nonce,target_revision,agent_id,arch,
                    host_key_sha256,binary_sha256,config_sha256,unit_sha256,unit_path,inventory_json,lifecycle,created_at,updated_at)
                VALUES(?,?,?,?,1,?,'amd64','key','bin','config','unit','path','[]','PREPARED',CURRENT_TIMESTAMP(6),CURRENT_TIMESTAMP(6))
                """, install, credential, attempt, proof, agent);
    }
}

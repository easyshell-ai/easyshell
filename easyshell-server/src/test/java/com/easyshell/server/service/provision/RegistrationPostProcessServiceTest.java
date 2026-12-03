package com.easyshell.server.service.provision;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import com.easyshell.server.support.TemplateH2Database;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

class RegistrationPostProcessServiceTest {
    private JdbcTemplate jdbc;
    private RegistrationDetectionService detection;
    private RegistrationPostProcessService service;

    @BeforeEach void setup() {
        var source = new DriverManagerDataSource(TemplateH2Database.newUrl(";MODE=MySQL;DATABASE_TO_LOWER=TRUE"), "sa", "");
        jdbc = new JdbcTemplate(source);
        detection = mock(RegistrationDetectionService.class);
        service = new RegistrationPostProcessService(jdbc, detection);
    }

    @Test void validProofIsProcessedExactlyOnce() {
        String proof = "a".repeat(64);
        seed(proof, true);
        service.enqueue("ag-post", 1, proof, null);
        service.enqueue("ag-post", 1, proof, null);
        service.processPending();
        verify(detection).registered("ag-post", proof);
        assertThat(jdbc.queryForObject("SELECT state FROM host_registration_post_process WHERE agent_id='ag-post'", String.class))
                .isEqualTo("DONE");
    }

    @Test void processingFailureIsRetainedForRetry() {
        String proof = "b".repeat(64);
        doThrow(new IllegalStateException("probe unavailable")).when(detection).registered(eq("ag-post"), eq(proof));
        seed(proof, true);
        service.enqueue("ag-post", 1, proof, null);
        service.processPending();
        assertThat(jdbc.queryForObject("SELECT state FROM host_registration_post_process WHERE agent_id='ag-post'", String.class))
                .isEqualTo("FAILED");
        assertThat(jdbc.queryForObject("SELECT attempts FROM host_registration_post_process WHERE agent_id='ag-post'", Integer.class))
                .isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT status FROM host_provision_attempt WHERE id='attempt'", String.class))
                .isEqualTo("INSTALLED_VERIFIED");
    }

    @Test void invalidOrEmptyProofIsIgnored() {
        seed("a".repeat(64), true);
        service.enqueue("ag-post", 1, "", null);
        service.enqueue("ag-post", 1, "not-a-proof", null);
        service.enqueue("ag-post", 1, null, null);
        service.enqueue("ag-post", 2, "a".repeat(64), null);
        service.enqueue("ag-other", 1, "a".repeat(64), null);
        verifyNoInteractions(detection);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM host_registration_post_process", Integer.class)).isZero();
    }

    @Test void earlyProofIsDurableBeforeLocalVerificationAndNeverDispatchesEarly() {
        String proof = "b".repeat(64);
        seed(proof, false);
        service.enqueue("ag-post", 1, proof, null);
        service.processPending();
        verifyNoInteractions(detection);
        assertThat(jdbc.queryForObject("SELECT status FROM host_provision_attempt WHERE id='attempt'", String.class))
                .isEqualTo("VERIFYING");
        assertThat(jdbc.queryForObject("SELECT registration_verified_at FROM host_managed_install WHERE id='install'", java.sql.Timestamp.class))
                .isNotNull();
    }

    private void seed(String proof, boolean locallyVerified) {
        jdbc.update("INSERT INTO host_credential(id,ip,ssh_port,ssh_username,auth_type,provision_status,latest_attempt_id) "
                + "VALUES(2,'192.0.2.2',22,'root','password','INSTALLED_UNVERIFIED','attempt')");
        jdbc.update("INSERT INTO host_provision_attempt(id,credential_id,initiated_by,actor_name,operation,target_revision,"
                + "status,owner_id,summary,stage_log,created_at,updated_at,deadline_at,finished_at) "
                + "VALUES('attempt',2,1,'operator','INSTALL',1,?,'owner','test','',CURRENT_TIMESTAMP(6),"
                + "CURRENT_TIMESTAMP(6),CURRENT_TIMESTAMP(6)," + (locallyVerified ? "CURRENT_TIMESTAMP(6)" : "NULL") + ")",
                locallyVerified ? "INSTALLED_UNVERIFIED" : "VERIFYING");
        jdbc.update("INSERT INTO host_managed_install(id,credential_id,attempt_id,install_nonce,target_revision,agent_id,arch,"
                + "host_key_sha256,binary_sha256,config_sha256,unit_sha256,unit_path,inventory_json,lifecycle,created_at,updated_at) "
                + "VALUES('install',2,'attempt',?,1,'ag-post','amd64','key','bin','config','unit','path','[]',?,CURRENT_TIMESTAMP(6),CURRENT_TIMESTAMP(6))",
                proof, locallyVerified ? "INSTALLED" : "PREPARED");
    }
}

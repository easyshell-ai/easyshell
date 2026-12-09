package com.easyshell.server.service.provision;

import com.easyshell.server.ai.service.HostIntelligenceService;
import com.easyshell.server.security.LiteUserAccess;
import com.easyshell.server.service.inventory.HostInventoryService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class RegistrationDetectionServiceTest {
    private JdbcTemplate jdbc;
    private HostIntelligenceService intelligence;
    private RegistrationDetectionService service;

    @BeforeEach void setup() {
        var source = new DriverManagerDataSource("jdbc:h2:mem:registration-" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        jdbc = new JdbcTemplate(source);
        jdbc.execute("CREATE TABLE job (id VARCHAR(64) PRIMARY KEY, task_id VARCHAR(64), status INT)");
        jdbc.execute("CREATE TABLE host_registration_detection (install_id VARCHAR(36) PRIMARY KEY, agent_id VARCHAR(64), actor_id BIGINT, task_id VARCHAR(64), parsed_at TIMESTAMP, created_at TIMESTAMP)");
        jdbc.execute("CREATE TABLE host_inventory_run (task_id VARCHAR(64) PRIMARY KEY, status VARCHAR(32))");
        intelligence = mock(HostIntelligenceService.class);
        service = new RegistrationDetectionService(jdbc, intelligence, mock(HostInventoryService.class), mock(LiteUserAccess.class),
                mock(com.easyshell.server.service.HostLifecycleService.class));
    }

    @Test void ignoresJobsThatAreStillRunning() {
        insert("install", "task", null);
        jdbc.update("INSERT INTO job VALUES ('job','task',1)");
        service.collectCompleted();
        verifyNoInteractions(intelligence);
        assertThat(parsed("install")).isNull();
    }

    @Test void parsesOneSuccessfulJobAndMarksItParsed() {
        insert("install", "task", null);
        jdbc.update("INSERT INTO job VALUES ('job','task',2)");
        service.collectCompleted();
        verify(intelligence).parseAndStoreAuthorized(eq("task"), eq("host"), eq(7L));
        assertThat(parsed("install")).isNotNull();
    }

    @Test void failedJobIsOnlyMarkedParsed() {
        insert("install", "task", null);
        jdbc.update("INSERT INTO job VALUES ('job','task',3)");
        service.collectCompleted();
        verifyNoInteractions(intelligence);
        assertThat(parsed("install")).isNotNull();
    }

    @Test void leavesGenericObservationsToTheirOwnReceiptConsumer() {
        insert("install", "task", null);
        jdbc.update("INSERT INTO job VALUES ('job','task',2)");
        jdbc.update("INSERT INTO host_inventory_run VALUES ('task','PENDING')");
        service.collectCompleted();
        assertThat(parsed("install")).isNull();
        jdbc.update("UPDATE host_inventory_run SET status='COMPLETED'");
        service.collectCompleted();
        verifyNoInteractions(intelligence);
        assertThat(parsed("install")).isNotNull();
    }

    @Test void multipleJobsForTheTaskAreNotParsed() {
        insert("install", "task", null);
        jdbc.update("INSERT INTO job VALUES ('job1','task',2),('job2','task',2)");
        service.collectCompleted();
        verifyNoInteractions(intelligence);
        assertThat(parsed("install")).isNull();
    }

    private void insert(String installId, String taskId, java.sql.Timestamp parsed) {
        jdbc.update("INSERT INTO host_registration_detection VALUES (?,?,?,?,?,CURRENT_TIMESTAMP)", installId, "host", 7L, taskId, parsed);
    }
    private java.sql.Timestamp parsed(String id) {
        return jdbc.queryForObject("SELECT parsed_at FROM host_registration_detection WHERE install_id=?", java.sql.Timestamp.class, id);
    }}

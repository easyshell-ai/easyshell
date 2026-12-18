package com.easyshell.server.ai.service;

import com.easyshell.server.ai.controller.HostIntelligenceController;
import com.easyshell.server.ai.repository.HostSoftwareInventoryRepository;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.dto.TaskTargetSnapshot;
import com.easyshell.server.model.entity.Task;
import com.easyshell.server.repository.TaskAccessQueryRepository;
import com.easyshell.server.repository.TaskRepository;
import com.easyshell.server.repository.TaskTargetSnapshotRepository;
import com.easyshell.server.repository.WorkflowNodeRunRepository;
import com.easyshell.server.service.HostAclService;
import com.easyshell.server.support.TemplateH2Database;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

class DetectionResultAccessTest {
    private final Task task = new Task();
    private final HostAclService acl = mock(HostAclService.class);
    private final HostSoftwareInventoryRepository history = mock(HostSoftwareInventoryRepository.class);
    private JdbcTemplate jdbc;
    private DetectionResultAccess access;

    @BeforeEach
    void setUp() {
        jdbc = new JdbcTemplate(new DriverManagerDataSource(
                TemplateH2Database.newUrl(";MODE=MySQL;DATABASE_TO_LOWER=TRUE"), "sa", ""));
        var tasks = mock(TaskRepository.class);
        var snapshots = new TaskTargetSnapshotRepository(jdbc);
        access = new DetectionResultAccess(tasks, snapshots, jdbc, mock(WorkflowNodeRunRepository.class),
                mock(TaskAccessQueryRepository.class), acl);
        task.setId("task");
        task.setCreatedBy(1L);
        task.setTotalCount(1);
        task.setScriptContent(LegacyDetectionFixture.DETECTION_SCRIPT);
        when(tasks.findById("task")).thenReturn(Optional.of(task));
        when(acl.isActiveGeneration(1L, "host", 2L)).thenReturn(true);
        jdbc.update("INSERT INTO task(id,name,status,timeout_seconds) VALUES('task','fixture',2,30)");
        snapshots.create(new TaskTargetSnapshot("task", List.of(new TaskTargetSnapshot.Target("host", 2))));
        jdbc.update("INSERT INTO job(id,task_id,agent_id,target_generation,status) VALUES('job','task','host',2,2)");
    }

    @Test
    void exactBuiltinOwnerAndGenerationAreRequired() {
        assertThat(access.requireJobStatus(1L, "task", "host")).isEqualTo(2);
        task.setCreatedBy(2L);
        denied();
        task.setCreatedBy(1L);
        task.setScriptContent("===DETECTION_START===");
        denied();
        task.setScriptContent(LegacyDetectionFixture.DETECTION_SCRIPT);
        task.setSource("workflow");
        denied();
        task.setSource("ai_detect");
        when(acl.isActiveGeneration(1L, "host", 2L)).thenReturn(false);
        denied();
    }

    @Test
    void evenSuccessfulLegacyJobsCannotReplaceHistoryOrInferTags() {
        var controller = new HostIntelligenceController(new HostIntelligenceService(history, access), acl);
        var auth = UsernamePasswordAuthenticationToken.authenticated(1L, null, List.of());
        when(acl.canAccess(1L, "host")).thenReturn(true);
        String header = "===DETECTION_START===\n--- SOFTWARE ---\n";
        String item = "SW|not-redis-server|1|service|7|80\n";
        String footer = "--- DOCKER_CONTAINERS ---\nNO_DOCKER\n===DETECTION_END===";
        for (String frame : List.of(header + item, header + item + "SW|bad\n" + footer,
                header + item + "--- SOFTWARE ---\n" + footer, header + footer, header + item + footer)) {
            jdbc.update("UPDATE job SET output=? WHERE id='job'", frame);
            assertThatThrownBy(() -> controller.parseDetection("host", "task", auth))
                    .isInstanceOfSatisfying(BusinessException.class, failure -> {
                        assertThat(failure.getCode()).isEqualTo(409);
                        assertThat(failure.getErrorCode()).isEqualTo("INVENTORY_SNAPSHOT_UNVERIFIED");
                    });
        }
        verifyNoInteractions(history);
        assertThat(jdbc.queryForList("SELECT tag_id FROM agent_tag WHERE agent_id='host'")).isEmpty();
    }

    private void denied() {
        assertThatThrownBy(() -> access.requireJobStatus(1L, "task", "host"))
                .isInstanceOfSatisfying(BusinessException.class, failure -> assertThat(failure.getCode()).isEqualTo(403));
    }
}

package com.easyshell.server.ai.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

class MultiRunServiceTest {
    private JdbcTemplate jdbc;
    private AiChatRuns runs;
    private AiChatSubmissionService submissions;
    private MultiRunService service;

    @BeforeEach void setup() {
        var source = new DriverManagerDataSource("jdbc:h2:mem:multirun-" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        jdbc = new JdbcTemplate(source);
        db.support.WorkspaceAutomationSchema.DDL.forEach(jdbc::execute);
        runs = mock(AiChatRuns.class);
        submissions = mock(AiChatSubmissionService.class);
        service = new MultiRunService(jdbc, runs, submissions, mock(AiChatService.class));
    }

    @Test void lanesRunIndependentlyAndFuseIntoOneJudgedRun() {
        when(submissions.submit(any(), anyLong(), anyString(), anyString()))
                .thenReturn(new AiChatSubmissionService.Result("ASSOCIATED", false, "run-1", "s1", null))
                .thenReturn(new AiChatSubmissionService.Result("ASSOCIATED", false, "run-2", "s2", null));
        var group = service.start(new MultiRunService.StartRequest("compare", null, List.of(
                new MultiRunService.LaneSpec("p", "m1", null),
                new MultiRunService.LaneSpec("p", "m2", null))), 1L, "test");
        assertThat(group.lanes()).hasSize(2);
        assertThat(group.state()).isEqualTo("RUNNING");
        when(runs.latest("s1")).thenReturn(snapshot("r1", "s1", "COMPLETED", "answer one"));
        when(runs.latest("s2")).thenReturn(snapshot("r2", "s2", "COMPLETED", "answer two"));
        when(submissions.submit(any(), anyLong(), startsWith("multirun-fusion:"), anyString()))
                .thenReturn(new AiChatSubmissionService.Result("ASSOCIATED", false, "run-f", "s-f", null));
        var fused = service.fuse(group.id(), 1L, "test");
        assertThat(fused.state()).isEqualTo("FUSED");
        assertThat(fused.fusionRunId()).isEqualTo("run-f");
        assertThat(fused.lanes()).allMatch(AiRun -> "COMPLETED".equals(AiRun.state()));
    }

    private static AiChatRuns.Snapshot snapshot(String runId, String sessionId, String status, String content) {
        return new AiChatRuns.Snapshot(runId, sessionId, status, 1, 1, content, false,
                List.of(), "PERSISTENT");
    }
}

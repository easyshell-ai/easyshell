package com.easyshell.server.ai.service;

import com.easyshell.server.ai.security.AiSessionAccess;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

class SessionGoalServiceTest {
    private JdbcTemplate jdbc;
    private AiChatRuns runs;
    private AiChatSubmissionService submissions;
    private SessionGoalService goals;

    @BeforeEach void setup() {
        var source = new DriverManagerDataSource("jdbc:h2:mem:goal-" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        jdbc = new JdbcTemplate(source);
        db.support.WorkspaceAutomationSchema.DDL.forEach(jdbc::execute);
        runs = mock(AiChatRuns.class);
        submissions = mock(AiChatSubmissionService.class);
        goals = new SessionGoalService(jdbc, mock(AiSessionAccess.class), runs, submissions,
                new DataSourceTransactionManager(source));
    }

    @Test void goalLifecycleIsVersionedAndContinuationRequiresExplicitAction() {
        var goal = goals.create("s1", new SessionGoalService.CreateRequest("finish analysis", true), 1L);
        assertThat(goal.state()).isEqualTo("ACTIVE");
        assertThat(goal.autoContinue()).isTrue();
        var paused = goals.action("s1", new SessionGoalService.ActionRequest("PAUSE", "user", null,
                goal.version()), 1L);
        assertThat(paused.state()).isEqualTo("PAUSED");
        when(submissions.submit(any(), anyLong(), anyString(), anyString()))
                .thenReturn(new AiChatSubmissionService.Result("ASSOCIATED", false, "run", "s1", null));
        var continued = goals.action("s1", new SessionGoalService.ActionRequest("CONTINUE", null, null,
                paused.version()), 1L);
        assertThat(continued.state()).isEqualTo("ACTIVE");
        verify(submissions).submit(any(), eq(1L), startsWith("goal:"), anyString());
    }

    @Test void auditorCompletesWhenModelMarksGoalDone() {
        goals.create("s1", new SessionGoalService.CreateRequest("finish analysis", true), 1L);
        when(runs.latest("s1")).thenReturn(new AiChatRuns.Snapshot("r1", "s1", "COMPLETED", 1, 1,
                "done\nGOAL_STATUS: COMPLETE", false, List.of(), "PERSISTENT"));
        goals.auditActiveGoals();
        assertThat(goals.get("s1", 1L).state()).isEqualTo("COMPLETED");
    }
}

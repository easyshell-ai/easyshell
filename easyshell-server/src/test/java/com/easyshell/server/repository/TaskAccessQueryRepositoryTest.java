package com.easyshell.server.repository;

import com.easyshell.server.common.query.ListQuery;

import com.easyshell.server.EasyShellServerApplication;
import com.easyshell.server.ai.tool.TaskManageTool;
import com.easyshell.server.common.time.StorageTime.Day;
import com.easyshell.server.model.entity.Job;
import com.easyshell.server.model.entity.Task;
import com.easyshell.server.security.LiteUserAccess;
import com.easyshell.server.support.MigratedH2TestSupport;
import jakarta.persistence.EntityManagerFactory;
import org.hibernate.SessionFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.ContextConfiguration;

import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

@DataJpaTest(showSql = false, properties = "spring.jpa.properties.hibernate.generate_statistics=true")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@ActiveProfiles("test")
@ContextConfiguration(classes = EasyShellServerApplication.class)
@Import(TaskAccessQueryRepository.class)
class TaskAccessQueryRepositoryTest extends MigratedH2TestSupport {
    private static final LocalDateTime START = LocalDateTime.of(2026, 3, 12, 0, 0);
    private static final Day DAY = new Day(START, START.plusDays(1));

    @Autowired JdbcTemplate db;
    @Autowired TaskAccessQueryRepository reads;
    @Autowired EntityManagerFactory factory;
    @Autowired UserRepository users;
    @Autowired SystemConfigRepository settings;

    @BeforeEach
    void seed() {
        db.update("""
                INSERT INTO sys_user(id,username,password,role,status) VALUES
                (41,'alice','unused','USER',1),(42,'bob','unused','USER',1)
                """);
        task("old", null, 2, -1);
        task("actual", 41L, 2, 0);
        task("failed", 42L, 4, 1);
        task("bob-pending", 42L, 6, 2);
        task("alice-approved", 41L, 0, 3);
        task("alice-rejected", 41L, 5, 4);
        task("alice-pending", 41L, 6, 5);
        task("alice-legacy", 41L, 6, 6);
        confirmation("alice-approved", "approved", "actual");
        confirmation("alice-rejected", "rejected", null);
        confirmation("alice-pending", "pending", null);
        for (String id : List.of("actual", "alice-rejected")) {
            db.update("INSERT INTO task_target_snapshot VALUES(?,1,0)", id);
            db.update("INSERT INTO task_target_snapshot_item VALUES(?,'retired',7)", id);
            db.update("UPDATE task_target_snapshot SET completed=1 WHERE task_id=?", id);
        }
        db.update("INSERT INTO host_identity(agent_id,generation,active) VALUES('retired',8,1)");
        db.update("""
                INSERT INTO job(id,task_id,agent_id,status,target_generation,output) VALUES
                ('real-job','actual','retired',0,7,'shared-output'),
                ('private-job','alice-rejected','retired',0,7,'private-output')
                """);
    }

    @Test
    void progressChecksUseOneVisibleRowAndRespectTheCompletionMarker() {
        var stats = factory.unwrap(SessionFactory.class).getStatistics();
        stats.clear();
        assertThat(reads.running(42, "actual")).isFalse();
        assertThat(stats.getPrepareStatementCount()).isOne();
        db.update("UPDATE task SET status=1,finished_at=NULL WHERE id='actual'");
        assertThat(reads.running(42, "actual")).isTrue();
        db.update("UPDATE task SET status=0,finished_at=NOW() WHERE id='actual'");
        assertThat(reads.running(42, "actual")).isFalse();
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> reads.running(42, "alice-pending"))
                .isInstanceOf(java.util.NoSuchElementException.class);
    }

    @Test
    void columnFiltersRespectVisibilityAndApplyBeforeSortingAndPaging() {
        var terms = java.util.Map.of("grid.name", "A", "grid.sort", "name", "grid.createdAt.from",
                com.easyshell.server.common.time.StorageTime.iso(START));
        var grid = ListQuery.of(terms, java.util.Map.of("name", "t.name"), java.util.Map.of("createdAt", "t.created_at"));
        var result = reads.page(42, null, null, null, null, null, null, 1, 1, grid);
        assertThat(result.getTotalElements()).isEqualTo(2);
        assertThat(result.getContent()).extracting(Task::getId).containsExactly("failed");
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> ListQuery.of(java.util.Map.of("grid.sort", "unknown"),
                java.util.Map.of("name", "t.name"), java.util.Map.of())).isInstanceOf(com.easyshell.server.common.exception.BusinessException.class);
    }

    @Test
    void eligibilityPrecedesFiltersPaginationAndJobs() {
        var page = reads.page(42, null, 0, 2);
        assertThat(page.getTotalElements()).isEqualTo(4);
        assertThat(page.getContent()).extracting(Task::getId).containsExactly("bob-pending", "failed");
        assertThat(reads.page(42, null, 1, 2).getContent()).extracting(Task::getId).containsExactly("actual", "old");
        assertThat(reads.page(42, 6, 0, 10).getContent()).extracting(Task::getId).containsExactly("bob-pending");
        assertThat(reads.page(42, null, "alice", "manual", null, DAY.start(), DAY.end(), 0, 10)
                .getTotalElements()).isZero();
        assertThat(reads.agentJobs(42, "retired")).extracting(Job::getId).containsExactly("real-job");
        assertThat(reads.agentJobs(41, "retired")).extracting(Job::getId).containsExactlyInAnyOrder("real-job", "private-job");
    }

    @Test
    void onlyTheCreatorReadsPendingAndDecidedRowsButBothSeeTheDispatchedTask() {
        for (String id : List.of("alice-legacy", "alice-pending", "alice-approved", "alice-rejected")) {
            assertThat(reads.detail(41, id).orElseThrow().getTask().getScriptContent()).isEqualTo("script-" + id);
            assertThat(reads.detail(42, id)).isEmpty();
        }
        assertThat(reads.detail(41, "bob-pending")).isEmpty();
        var stats = factory.unwrap(SessionFactory.class).getStatistics();
        stats.clear();
        assertThat(reads.detail(42, "alice-rejected")).isEmpty();
        assertThat(stats.getPrepareStatementCount()).isOne();
        var detail = reads.detail(42, "actual").orElseThrow();
        assertThat(detail.getTask().getCreatedBy()).isEqualTo(41L);
        assertThat(detail.getJobs()).extracting(Job::getOutput).containsExactly("shared-output");
        assertThat(stats.getPrepareStatementCount()).isEqualTo(3);
    }

    @Test
    void aggregatesAndRecentRowsUseTheSameVisiblePopulation() {
        assertThat(reads.stats(42, DAY)).isEqualTo(new TaskAccessQueryRepository.TaskStats(
                4, 0, 0, 2, 0, 1, 0, 1, 0, 3));
        assertThat(reads.stats(41, DAY)).isEqualTo(new TaskAccessQueryRepository.TaskStats(
                5, 0, 0, 2, 0, 1, 0, 2, 0, 4));
        var dashboard = reads.dashboard(42, DAY);
        assertThat(dashboard.stats()).isEqualTo(reads.stats(42, DAY));
        assertThat(dashboard.today().success()).isOne();
        assertThat(dashboard.today().failed()).isOne();
        assertThat(dashboard.today().successRate()).isEqualTo(50);
        assertThat(dashboard.stats().successRate()).isEqualTo(200.0 / 3);
        assertThat(dashboard.recent()).extracting(Task::getId).containsExactly("bob-pending", "failed", "actual", "old");
        assertThat(dashboard.recent()).allMatch(task -> task.getScriptContent() == null);
        assertThat(reads.dashboard(41, DAY).stats().total()).isEqualTo(5);
        assertThat(reads.page(41, null, 0, 10).getTotalElements()).isEqualTo(7);
    }

    @Test
    void terminalRateIncludesPartialAndCancelledExecutionsButNotOpenWorkOrApprovalRows() {
        task("partial", 41L, 3, 7);
        task("cancelled", 41L, 5, 8);
        task("running", 41L, 1, 9);
        var stats = reads.dashboard(41, DAY).stats();
        assertThat(stats.terminal()).isEqualTo(5);
        assertThat(stats.successRate()).isEqualTo(40);
        assertThat(stats).isEqualTo(reads.stats(41, DAY));
    }

    @Test
    void toolOnlyExposesTheBoundActorsViewAndDoesNotDistinguishMissingTasks() {
        var tool = new TaskManageTool(null, null, settings, reads, new LiteUserAccess(users));
        var bob = tool.forUser(42L, "local");
        assertThat(bob.listRecentTasks()).contains("bob-pending", "actual", "old").doesNotContain("alice-");
        assertThat(bob.getTaskDetail("alice-rejected")).isEqualTo(bob.getTaskDetail("missing"));
        assertThat(bob.getTaskDetail("actual")).contains("shared-output");
        assertThat(tool.forUser(41L, "local").listRecentTasks()).contains("alice-pending", "alice-approved",
                "alice-rejected", "actual").doesNotContain("bob-pending");
    }

    @Test
    void disabledAndMissingAccountsCannotReadEvenTheirOwnPlaceholders() {
        db.update("UPDATE sys_user SET status=0 WHERE id=41");
        for (long actor : List.of(41L, 43L)) {
            assertThat(reads.page(actor, null, 0, 10).getTotalElements()).isZero();
            assertThat(reads.detail(actor, "alice-approved")).isEmpty();
            assertThat(reads.detail(actor, "actual")).isEmpty();
            assertThat(reads.agentJobs(actor, "retired")).isEmpty();
            assertThat(reads.stats(actor, DAY).total()).isZero();
            assertThat(reads.dashboard(actor, DAY).recent()).isEmpty();
        }
    }

    private void task(String id, Long creator, int status, int minutes) {
        db.update("""
                INSERT INTO task(id,name,created_by,status,created_at,source,timeout_seconds,script_content)
                VALUES(?,?,?,?,?,'manual',60,?)
                """, id, id, creator, status, START.plusMinutes(minutes), "script-" + id);
    }

    private void confirmation(String id, String status, String dispatched) {
        db.update("""
                INSERT INTO dispatch_confirmation(id,pending_task_id,submitted_by,submitted_username,source,script_type,
                    final_script,targets_json,script_preview,timeout_seconds,intent_hmac,risk_level,status,created_at,
                    expires_at,dispatched_task_id)
                VALUES(?,?,41,'alice','manual','shell','private','[]','private',60,'unused','HIGH',?,?,?,?)
                """, "grant-" + id, id, status, START, START.plusMinutes(15), dispatched);
    }
}

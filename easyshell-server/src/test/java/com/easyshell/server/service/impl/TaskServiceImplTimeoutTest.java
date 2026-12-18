package com.easyshell.server.service.impl;

import com.easyshell.server.support.MigratedH2TestSupport;
import com.easyshell.server.model.entity.Job;
import com.easyshell.server.model.entity.Task;
import com.easyshell.server.repository.JobRepository;
import com.easyshell.server.repository.TaskRepository;
import com.easyshell.server.service.JobSendLedger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import javax.sql.DataSource;
import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@ActiveProfiles("test")
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class TaskServiceImplTimeoutTest extends MigratedH2TestSupport {

    @Autowired TaskRepository taskRepository;
    @Autowired JobRepository jobRepository;
    @Autowired JdbcTemplate jdbc;
    @Autowired DataSource dataSource;

    private TaskServiceImpl service;

    @BeforeEach
    void setUp() {
        jdbc.execute("CREATE TABLE IF NOT EXISTS job_send_attempt (job_id VARCHAR(64) PRIMARY KEY, state VARCHAR(24) NOT NULL)");
        JobSendLedger ledger = new JobSendLedger(jdbc, mock(TaskCounterService.class),
                new DataSourceTransactionManager(dataSource));
        service = new TaskServiceImpl(taskRepository, jobRepository,
                null, null, null, null, null, null, null, null, null,
                List.of(), null, null,
                mock(com.easyshell.server.repository.TaskTargetSnapshotRepository.class));
        service.setSendLedger(ledger);
    }

    @Test
    void marksOnlyTimedOutRunningJobsUnknown() {
        LocalDateTime now = LocalDateTime.now();
        taskRepository.saveAndFlush(task("expired", 60, 1));
        taskRepository.saveAndFlush(task("fresh", 3600, 1));

        jobRepository.saveAndFlush(job("expired-job", "expired", now.minusMinutes(2)));
        jobRepository.saveAndFlush(job("fresh-job", "fresh", now.minusSeconds(5)));
        jobRepository.saveAndFlush(job("null-started", "fresh", null));
        jobRepository.saveAndFlush(job("missing-task", "missing", now.minusDays(1)));

        assertThat(jobRepository.findTimedOutJobIds()).containsExactly("expired-job");

        service.timeoutStaleJobs();

        assertThat(jobRepository.findById("expired-job").orElseThrow().getStatus()).isEqualTo(6);
        assertThat(taskRepository.findById("expired").orElseThrow().getStatus()).isEqualTo(7);
        assertThat(jobRepository.findById("fresh-job").orElseThrow().getStatus()).isEqualTo(1);
        assertThat(jobRepository.findById("null-started").orElseThrow().getStatus()).isEqualTo(1);
        assertThat(jobRepository.findById("missing-task").orElseThrow().getStatus()).isEqualTo(1);
    }

    private static Task task(String id, int timeoutSeconds, int status) {
        Task task = new Task();
        task.setId(id);
        task.setName(id);
        task.setStatus(status);
        task.setTimeoutSeconds(timeoutSeconds);
        return task;
    }

    private static Job job(String id, String taskId, LocalDateTime startedAt) {
        Job job = new Job();
        job.setId(id);
        job.setTaskId(taskId);
        job.setAgentId("host");
        job.setStatus(1);
        job.setStartedAt(startedAt);
        return job;
    }
}

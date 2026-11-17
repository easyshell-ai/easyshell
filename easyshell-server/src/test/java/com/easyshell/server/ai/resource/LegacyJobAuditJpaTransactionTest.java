package com.easyshell.server.ai.resource;

import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.model.dto.JobResultRequest;
import com.easyshell.server.repository.AuditLogRepository;
import com.easyshell.server.repository.JobRepository;
import com.easyshell.server.security.AgentCredentialGenerationValidator;
import com.easyshell.server.security.JwtUtils;
import com.easyshell.server.service.AgentConnectionFence;
import com.easyshell.server.service.AuditLogService;
import com.easyshell.server.service.JobSendLedger;
import com.easyshell.server.service.impl.AuditLogServiceImpl;
import com.easyshell.server.service.impl.TaskCounterService;
import jakarta.persistence.EntityManagerFactory;
import org.flywaydb.core.api.migration.Context;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.context.annotation.*;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.orm.jpa.JpaTransactionManager;
import org.springframework.orm.jpa.LocalContainerEntityManagerFactoryBean;
import org.springframework.orm.jpa.vendor.HibernateJpaVendorAdapter;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.time.LocalDateTime;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Real Spring JPA audit and JDBC ledger against one transaction manager and data source. */
class LegacyJobAuditJpaTransactionTest {
    @Configuration
    @EnableTransactionManagement
    @EnableJpaRepositories(basePackageClasses = AuditLogRepository.class,
            includeFilters = @ComponentScan.Filter(type = FilterType.ASSIGNABLE_TYPE,
                    classes = {AuditLogRepository.class, JobRepository.class}),
            // EnableJpaRepositories has no useDefaultFilters attribute. Explicitly exclude
            // every other repository, independent of the scanner's default filters.
            excludeFilters = @ComponentScan.Filter(type = FilterType.REGEX,
                    pattern = "^(?!com[.]easyshell[.]server[.]repository[.](AuditLogRepository|JobRepository)$).*$"))
    static class Config {
        @Bean LocalContainerEntityManagerFactoryBean entityManagerFactory(DataSource source) {
            var factory = new LocalContainerEntityManagerFactoryBean();
            factory.setDataSource(source);
            factory.setPackagesToScan("com.easyshell.server.model.entity");
            factory.setJpaVendorAdapter(new HibernateJpaVendorAdapter());
            factory.setJpaPropertyMap(Map.of("hibernate.hbm2ddl.auto", "none",
                    "hibernate.physical_naming_strategy", "org.hibernate.boot.model.naming.CamelCaseToUnderscoresNamingStrategy"));
            return factory;
        }
        @Bean PlatformTransactionManager transactionManager(EntityManagerFactory factory) {
            return new JpaTransactionManager(factory);
        }
        @Bean JdbcTemplate jdbc(DataSource source) { return new JdbcTemplate(source); }
        @Bean AuditLogService audit(AuditLogRepository repository) { return new AuditLogServiceImpl(repository); }
        @Bean TaskCounterService counters() { return mock(TaskCounterService.class); }
        @Bean SensitiveDataFilter filter() { return new SensitiveDataFilter(); }
        @Bean AgentConnectionFence fence() { return mock(AgentConnectionFence.class); }
        @Bean JwtUtils jwt() { return mock(JwtUtils.class); }
        @Bean AgentCredentialGenerationValidator credentials() { return mock(AgentCredentialGenerationValidator.class); }
        @Bean JobSendLedger ledger(JdbcTemplate jdbc, JobRepository jobs, TaskCounterService counters,
                                   PlatformTransactionManager manager) {
            return new JobSendLedger(jdbc, jobs, counters, manager);
        }
    }

    @Test void h2RealJpaAndJdbcCommitAndRollbackTogether() throws Exception {
        prove(new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID()
                + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1", "sa", ""));
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "EASYSHELL_RESOURCE_MYSQL_URL", matches = "(?s).+")
    void mysqlRealJpaAndJdbcCommitAndRollbackTogether() throws Exception {
        var source = new GuardedResourceMySqlDataSource();
        try (var connection = source.getConnection()) { source.requireGuardOnly(connection); }
        prove(source);
    }

    private void prove(DataSource source) throws Exception {
        assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
        new ResourceDatabasePopulator(new ClassPathResource("db/released-1.1.2.sql"),
                new ClassPathResource("historical/migration/V1_2_11__task_target_snapshot.sql")).execute(source);
        var jdbc = new JdbcTemplate(source);
        for (String id : new String[]{"ok", "audit-fail", "job-fail"}) {
            jdbc.update("INSERT INTO task(id,name,status,total_count,success_count,failed_count,timeout_seconds) VALUES(?,?,1,1,0,0,30)", "t-" + id, id);
            jdbc.update("INSERT INTO job(id,task_id,agent_id,status,output,exit_code,created_at,started_at) VALUES(?,?,?,1,?,17,?,?)",
                    id, "t-" + id, "password=AGENT-SECRET", "historical-output", LocalDateTime.now(), LocalDateTime.now());
        }
        new ResourceDatabasePopulator(new ClassPathResource("db/migration/V1_2_16__job_send_ledger.sql")).execute(source);
        try (var connection = source.getConnection()) {
            var migration = mock(Context.class);
            when(migration.getConnection()).thenReturn(connection);
            new db.migration.V1_2_16_1__job_send_guards().migrate(migration);
        }
        // Additional deterministic database guards: never remove them or repair the proof schema.
        jdbc.execute("ALTER TABLE audit_log ADD CONSTRAINT proof_audit_guard CHECK (resource_id <> 'audit-fail')");
        jdbc.execute("ALTER TABLE job ADD CONSTRAINT proof_job_guard CHECK (id <> 'job-fail' OR status <> 6)");
        try (var context = new AnnotationConfigApplicationContext()) {
            context.getEnvironment().getPropertySources().addFirst(new org.springframework.core.env.MapPropertySource(
                    "synthetic-auth", Map.of("easyshell.auth.jwt-expire", "60000",
                    "easyshell.auth.refresh-expire", "60000")));
            context.registerBean(DataSource.class, () -> source);
            context.register(Config.class);
            context.refresh();
            clearInvocations(context.getBean(TaskCounterService.class));
            assertThat(context.getBeansOfType(org.springframework.data.repository.Repository.class))
                    .containsOnlyKeys("auditLogRepository", "jobRepository");
            var manager = context.getBean(PlatformTransactionManager.class);
            assertThat(manager).isInstanceOf(JpaTransactionManager.class);
            assertThat(((JpaTransactionManager) manager).getDataSource()).isSameAs(source);
            assertThat(context.getBean(JdbcTemplate.class).getDataSource()).isSameAs(source);
            assertThat(context.getBean(AuditLogService.class)).isInstanceOf(AuditLogServiceImpl.class);
            var ledger = context.getBean(JobSendLedger.class);
            assertThat(ledger.result(report("ok"), "password=AGENT-SECRET", 99, "trusted-connection")).isFalse();
            new TransactionTemplate(manager).executeWithoutResult(tx -> {
                assertState(jdbc, "ok", 6, 7, 1);
                String detail = jdbc.queryForObject("SELECT detail FROM audit_log WHERE resource_id='ok'", String.class);
                assertThat(detail).contains("MISSING_SEND_IDENTITY", "authoritative=false", "reportingGeneration=99")
                        .doesNotContain("AGENT-SECRET", "OUTPUT-SECRET");
                assertThat(jdbc.queryForObject("SELECT action FROM audit_log WHERE resource_id='ok'", String.class))
                        .isEqualTo("JOB_RESULT_UNVERIFIED");
            });
            assertThatThrownBy(() -> ledger.result(report("audit-fail"), "password=AGENT-SECRET", 99, "trusted-connection"))
                    .isInstanceOf(RuntimeException.class);
            new TransactionTemplate(manager).executeWithoutResult(tx -> assertState(jdbc, "audit-fail", 1, 1, 0));
            assertThatThrownBy(() -> ledger.result(report("job-fail"), "password=AGENT-SECRET", 99, "trusted-connection"))
                    .isInstanceOf(RuntimeException.class);
            new TransactionTemplate(manager).executeWithoutResult(tx -> assertState(jdbc, "job-fail", 1, 1, 0));
            verifyNoInteractions(context.getBean(TaskCounterService.class));
        }
    }

    private JobResultRequest report(String id) {
        return JobResultRequest.builder().jobId(id).status(2).exitCode(0).output("password=OUTPUT-SECRET").build();
    }

    private void assertState(JdbcTemplate jdbc, String id, int jobStatus, int taskStatus, int audits) {
        assertThat(jdbc.queryForObject("SELECT status FROM job WHERE id=?", Integer.class, id)).isEqualTo(jobStatus);
        assertThat(jdbc.queryForObject("SELECT status FROM task WHERE id=?", Integer.class, "t-" + id)).isEqualTo(taskStatus);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM audit_log WHERE resource_id=?", Integer.class, id)).isEqualTo(audits);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM job_send_attempt WHERE job_id=?", Integer.class, id)).isZero();
        assertThat(jdbc.queryForObject("SELECT output FROM job WHERE id=?", String.class, id)).isEqualTo("historical-output");
        assertThat(jdbc.queryForObject("SELECT exit_code FROM job WHERE id=?", Integer.class, id)).isEqualTo(17);
    }
}

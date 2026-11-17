package com.easyshell.server.ai.usage;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.*;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.*;
import static org.junit.jupiter.api.Assertions.*;
import static com.easyshell.server.ai.usage.ActualUsageRecorder.*;

class JdbcActualUsageRecorderTest {
    private JdbcTemplate jdbc;
    private ActualUsageRecorder recorder;
    private DataSource dataSource;
    private final Instant start = Instant.parse("2026-11-01T00:00:00Z");

    @Configuration @EnableTransactionManagement(proxyTargetClass = true)
    static class Config {
        @Bean DataSourceTransactionManager transactionManager(DataSource ds) { return new DataSourceTransactionManager(ds); }
        @Bean JdbcActualUsageRecorder recorder(DataSource ds) { return new JdbcActualUsageRecorder(new JdbcTemplate(ds)); }
    }

    @BeforeEach void setup() {
        dataSource = new DriverManagerDataSource("jdbc:h2:mem:store-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        jdbc = new JdbcTemplate(dataSource);
        new ResourceDatabasePopulator(new ClassPathResource("db/migration/V1_2_24__chat_actual_usage.sql")).execute(dataSource);
        var context = new AnnotationConfigApplicationContext();
        context.registerBean(DataSource.class, () -> dataSource);
        context.register(Config.class);
        context.refresh();
        recorder = context.getBean(ActualUsageRecorder.class);
    }
    private Observation observation(Outcome outcome, Long input, Long output) {
        return new Observation("chat:stable", "session", "agent", "provider", "model", start, outcome, input, output);
    }
    private String outcome() { return jdbc.queryForObject("SELECT outcome FROM ai_chat_actual_usage", String.class); }

    @Test void lifecycleIsDurableIdempotentAndRejectsConflicts() {
        recorder.record(observation(Outcome.RUNNING, null, null));
        recorder.record(observation(Outcome.UNKNOWN, null, null));
        assertEquals("UNKNOWN", outcome());
        recorder.record(observation(Outcome.REPORTED, 7L, 5L));
        recorder.record(observation(Outcome.REPORTED, 7L, 5L));
        recorder.record(observation(Outcome.RUNNING, null, null));
        assertEquals("REPORTED", outcome());
        assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM ai_chat_actual_usage", Integer.class));
        assertThrows(IllegalStateException.class, () -> recorder.record(observation(Outcome.REPORTED, 8L, 5L)));
        assertThrows(IllegalStateException.class, () -> recorder.record(observation(Outcome.NOT_SENT, null, null)));
        assertThrows(IllegalStateException.class, () -> recorder.record(new Observation("chat:stable", "other", "agent",
                "provider", "model", start, Outcome.REPORTED, 7L, 5L)));
    }

    @Test void observationSurvivesCallerRollback() {
        new TransactionTemplate(new DataSourceTransactionManager(dataSource)).executeWithoutResult(status -> {
            recorder.record(observation(Outcome.UNKNOWN, null, null));
            status.setRollbackOnly();
        });
        assertEquals("UNKNOWN", outcome());
    }

    @Test void concurrentDuplicatesAreOneRow() throws Exception {
        var pool = Executors.newFixedThreadPool(4);
        try {
            var futures = new java.util.ArrayList<Future<?>>();
            for (int i = 0; i < 12; i++) futures.add(pool.submit(() -> recorder.record(observation(Outcome.REPORTED, 7L, 5L))));
            for (var future : futures) future.get(10, TimeUnit.SECONDS);
            assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM ai_chat_actual_usage", Integer.class));
        } finally { pool.shutdownNow(); }
    }

    @Test void schemaRejectsInvalidUsageEvenWithoutRecorder() {
        for (String values : new String[]{"'REPORTED',NULL,0", "'UNKNOWN',0,0", "'RUNNING',1,NULL",
                "'INVALID',NULL,NULL", "'REPORTED',-1,0", "'REPORTED',9223372036854775807,1"}) {
            assertThrows(DataIntegrityViolationException.class, () -> jdbc.update("INSERT INTO ai_chat_actual_usage"
                    + "(invocation_id,session_id,started_at,outcome,input_tokens,output_tokens) "
                    + "VALUES('invalid','s',CURRENT_TIMESTAMP," + values + ")"));
        }
        assertThrows(IllegalArgumentException.class, () -> new Observation("team:call", "s", null, null, null,
                start, Outcome.UNKNOWN, null, null));
        recorder.record(observation(Outcome.NOT_SENT, null, null));
        assertThrows(IllegalStateException.class, () -> recorder.record(observation(Outcome.REPORTED, 1L, 1L)));
    }
}

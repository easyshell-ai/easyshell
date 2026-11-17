package com.easyshell.server.ai.tool.scope;

import com.easyshell.server.common.exception.BusinessException;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.junit.jupiter.api.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;

import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class ScopedOperationCallStoreTest {
    private JdbcTemplate jdbc;
    private ScopedOperationCallStore calls;
    private DriverManagerDataSource source;

    @BeforeEach void setup() {
        source = new DriverManagerDataSource();
        source.setUrl("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        jdbc = new JdbcTemplate(source);
        jdbc.execute("CREATE TABLE ai_resource_tool_call(invocation_id VARCHAR(128) PRIMARY KEY,intent_digest VARCHAR(64),state VARCHAR(16),result_text CLOB)");
        jdbc.execute("CREATE TABLE effect(id INT PRIMARY KEY)");
        calls = new ScopedOperationCallStore(jdbc, new DataSourceTransactionManager(source));
    }

    @Test void sameInvocationReplaysAcrossStoreRecreationAndChangedIntentIsRejected() {
        var attempts = new AtomicInteger();
        assertEquals("done", calls.execute("id", "intent", () -> { attempts.incrementAndGet(); return "done"; }, denied -> fail()));
        calls = new ScopedOperationCallStore(new JdbcTemplate(source), new DataSourceTransactionManager(source));
        assertEquals("done", calls.execute("id", "intent", () -> fail("must not redispatch"), denied -> fail()));
        assertEquals(1, attempts.get());
        assertThrows(BusinessException.class, () -> calls.execute("id", "other", () -> fail(), denied -> fail()));
    }

    @Test void uncertainFailurePersistsReservationAndRollsBackEffectsWithoutRedispatch() {
        assertThrows(IllegalStateException.class, () -> calls.execute("id", "intent", () -> {
            jdbc.update("INSERT INTO effect VALUES(1)");
            throw new IllegalStateException("uncertain");
        }, denied -> fail()));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM effect", Integer.class));
        assertEquals("STARTED", jdbc.queryForObject("SELECT state FROM ai_resource_tool_call", String.class));
        assertTrue(calls.execute("id", "intent", () -> fail("must not redispatch"), denied -> fail()).contains("UNKNOWN"));
    }

    @Test void confirmationRunsAfterDispatchRollbackAndIsRecordedAtomically() {
        String result = calls.execute("id", "intent", () -> {
            jdbc.update("INSERT INTO effect VALUES(1)");
            throw new BusinessException(449, "confirm");
        }, denied -> {
            assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM effect", Integer.class));
            jdbc.update("INSERT INTO effect VALUES(2)");
            return "WAITING_CONFIRMATION";
        });
        assertEquals("WAITING_CONFIRMATION", result);
        assertEquals(2, jdbc.queryForObject("SELECT id FROM effect", Integer.class));
        assertEquals(result, calls.execute("id", "intent", () -> fail(), denied -> fail()));
    }

    @Test void failedConfirmationCannotBeResubmitted() {
        assertThrows(IllegalStateException.class, () -> calls.execute("id", "intent", () -> {
            throw new BusinessException(449, "confirm");
        }, denied -> { jdbc.update("INSERT INTO effect VALUES(2)"); throw new IllegalStateException(); }));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM effect", Integer.class));
        assertTrue(calls.execute("id", "intent", () -> fail(), denied -> fail()).contains("UNKNOWN"));
    }
}

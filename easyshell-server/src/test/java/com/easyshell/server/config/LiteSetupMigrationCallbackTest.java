package com.easyshell.server.config;

import org.flywaydb.core.api.callback.Context;
import org.flywaydb.core.api.callback.Event;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class LiteSetupMigrationCallbackTest {
    @Test void missingLegacyTablesAreSkippedAndExistingGenerationsAreNeverReset() throws Exception {
        var ds = new DriverManagerDataSource("jdbc:h2:mem:callback_" + UUID.randomUUID()
                + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "");
        var jdbc = new JdbcTemplate(ds);
        var callback = new LiteSetupMigrationCallback();
        var context = mock(Context.class);
        try (var connection = ds.getConnection()) {
            when(context.getConnection()).thenReturn(connection);
            assertTrue(callback.supports(Event.AFTER_MIGRATE, context));
            assertFalse(callback.supports(Event.BEFORE_MIGRATE, context));
            callback.handle(Event.AFTER_MIGRATE, context);
            jdbc.execute("CREATE TABLE lite_setup_state (id INT PRIMARY KEY, initialized INT)");
            jdbc.execute("CREATE TABLE user_refresh_generation (user_id BIGINT PRIMARY KEY, generation BIGINT NOT NULL)");
            callback.handle(Event.AFTER_MIGRATE, context);
            jdbc.execute("CREATE TABLE sys_user (id BIGINT PRIMARY KEY)");
            jdbc.update("INSERT INTO sys_user VALUES (1), (2)");
            jdbc.update("INSERT INTO user_refresh_generation VALUES (1, 8)");
            callback.handle(Event.AFTER_MIGRATE, context);
            callback.handle(Event.AFTER_MIGRATE, context);
            assertEquals(2, jdbc.queryForObject("SELECT COUNT(*) FROM user_refresh_generation", Integer.class));
            assertEquals(8L, jdbc.queryForObject("SELECT generation FROM user_refresh_generation WHERE user_id = 1", Long.class));
            assertEquals(0L, jdbc.queryForObject("SELECT generation FROM user_refresh_generation WHERE user_id = 2", Long.class));
        }
    }
}

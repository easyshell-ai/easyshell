package com.easyshell.server.config;

import org.flywaydb.core.api.callback.Callback;
import org.flywaydb.core.api.callback.Context;
import org.flywaydb.core.api.callback.Event;
import org.springframework.stereotype.Component;

import java.sql.SQLException;

/** V21 companion: legacy tables may not exist until Hibernate runs after Flyway. */
// Historical experiment fixture only; final SQL migration performs the backfill directly.
public class LiteSetupMigrationCallback implements Callback {
    @Override public boolean supports(Event event, Context context) { return event == Event.AFTER_MIGRATE; }
    @Override public boolean canHandleInTransaction(Event event, Context context) { return true; }
    @Override public String getCallbackName() { return "lite-setup-generation-backfill"; }

    @Override
    public void handle(Event event, Context context) {
        var connection = context.getConnection();
        try (var check = connection.prepareStatement("SELECT COUNT(*) FROM information_schema.tables "
                + "WHERE LOWER(table_schema) = LOWER(SCHEMA()) "
                + "AND LOWER(table_name) IN ('sys_user', 'user_refresh_generation', 'lite_setup_state')");
             var tables = check.executeQuery()) {
            tables.next();
            if (tables.getInt(1) != 3) return;
            try (var statement = connection.createStatement()) {
                statement.executeUpdate("INSERT INTO user_refresh_generation (user_id, generation) "
                        + "SELECT u.id, 0 FROM sys_user u WHERE NOT EXISTS "
                        + "(SELECT 1 FROM user_refresh_generation g WHERE g.user_id = u.id)");
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Unable to initialize legacy user session generations", e);
        }
    }
}

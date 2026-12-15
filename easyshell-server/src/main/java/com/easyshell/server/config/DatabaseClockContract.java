package com.easyshell.server.config;

import com.easyshell.server.common.time.StorageTime;
import com.zaxxer.hikari.HikariDataSource;
import org.flywaydb.core.api.callback.Callback;
import org.flywaydb.core.api.callback.Context;
import org.flywaydb.core.api.callback.Event;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.stereotype.Component;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.ZoneId;

/** Bind every physical connection, including replacements, before Flyway or application work. */
@Component
public final class DatabaseClockContract implements BeanPostProcessor, Callback {
    @Override
    public Object postProcessBeforeInitialization(Object bean, String name) {
        if (bean instanceof HikariDataSource pool && pool.getJdbcUrl() != null
                && pool.getJdbcUrl().startsWith("jdbc:mysql:")) {
            String sql = "SET SESSION time_zone = '" + StorageTime.sqlOffset() + "'";
            String configured = pool.getConnectionInitSql();
            if (configured != null && !configured.isBlank() && !configured.trim().equalsIgnoreCase(sql)) {
                throw new IllegalStateException("Incompatible Hikari connection initialization; use " + StorageTime.SETTING);
            }
            // Connector/J may otherwise derive a different zone from an externally supplied URL.
            pool.addDataSourceProperty("connectionTimeZone", "LOCAL");
            pool.setConnectionInitSql(sql);
        }
        return bean;
    }

    @Override public String getCallbackName() { return "database-clock-contract"; }
    @Override public boolean canHandleInTransaction(Event event, Context context) { return true; }
    @Override public boolean supports(Event event, Context context) {
        return event == Event.BEFORE_MIGRATE || event == Event.AFTER_MIGRATE;
    }

    @Override public void handle(Event event, Context context) {
        try {
            Connection connection = context.getConnection();
            if (!"MySQL".equals(connection.getMetaData().getDatabaseProductName())) return;
            verifyConnection(connection);
            if (hasTable(connection, "storage_clock") && bound(connection)) return;
            if (event == Event.BEFORE_MIGRATE) verifyLegacyData(connection);
            else bindClock(connection);
        } catch (SQLException failure) {
            throw new IllegalStateException("Cannot verify database clock contract", failure);
        }
    }

    private static void verifyConnection(Connection connection) throws SQLException {
        try (var statement = connection.createStatement();
             var row = statement.executeQuery("SELECT @@session.time_zone, CURRENT_TIMESTAMP(6), UNIX_TIMESTAMP()")) {
            if (!row.next() || !StorageTime.sqlOffset().equals(row.getString(1))
                    || !StorageTime.OFFSET.equals(ZoneId.systemDefault().normalized())
                    || row.getTimestamp(2).toInstant().getEpochSecond() != row.getLong(3)
                    || row.getObject(2, java.time.LocalDateTime.class).toEpochSecond(StorageTime.OFFSET) != row.getLong(3)) {
                throw new IllegalStateException("JVM, JDBC driver and MySQL session must agree on " + StorageTime.SETTING);
            }
        }
    }

    private static void bindClock(Connection connection) throws SQLException {
        // A concurrent initializer may win. Verify its choice without overwriting it.
        try (var insert = connection.prepareStatement("""
                INSERT INTO storage_clock(id,storage_offset) VALUES(1,?)
                ON DUPLICATE KEY UPDATE id=1
                """)) {
            insert.setString(1, StorageTime.sqlOffset());
            insert.executeUpdate();
        }
        requireBound(connection);
    }

    private static void verifyLegacyData(Connection connection) throws SQLException {
        // Compare independent clocks only on adoption. Never mutate a cursor or infer a shift from it.
        try (var query = connection.createStatement();
             var columns = query.executeQuery("""
                     SELECT COUNT(*) FROM information_schema.columns
                     WHERE table_schema=DATABASE() AND table_name='monitor_probe_run'
                     AND column_name IN ('id','created_at','started_at')
                     """)) {
            if (columns.next() && columns.getInt(1) == 3) verifyProbeClock(connection);
        }
        // A populated pre-contract database cannot be classified from its current server time zone.
        if (StorageTime.explicitlyConfigured()) return;
        for (String table : new String[]{"agent", "task", "dispatch_confirmation", "monitor_probe",
                "ai_chat_message", "ai_scheduled_task", "audit_log", "workflow_run", "sys_user",
                "cluster", "script", "host_credential", "host_security_scan", "ai_ops_plan"}) {
            if (!hasTable(connection, table)) continue;
            try (var statement = connection.createStatement();
                 var rows = statement.executeQuery("SELECT 1 FROM " + table + " LIMIT 1")) {
                if (rows.next()) throw new IllegalStateException("Review legacy DATETIME and TIMESTAMP origins, then set "
                        + StorageTime.SETTING + " explicitly before upgrading this database");
            }
        }
    }

    private static void requireBound(Connection connection) throws SQLException {
        if (!bound(connection)) throw new IllegalStateException("Storage clock has not been initialized");
    }

    private static boolean bound(Connection connection) throws SQLException {
        try (var statement = connection.createStatement();
             var row = statement.executeQuery("SELECT storage_offset FROM storage_clock WHERE id=1")) {
            if (!row.next()) return false;
            if (!StorageTime.sqlOffset().equals(row.getString(1))) {
                throw new IllegalStateException("Stored time encoding differs from " + StorageTime.SETTING);
            }
            return true;
        }
    }

    /** Check the application pool before scheduling, even if Flyway was disabled or used a separate pool. */
    @Component
    static final class ApplicationClockCheck implements SmartInitializingSingleton {
        private final DataSource source;

        ApplicationClockCheck(DataSource source) { this.source = source; }

        @Override public void afterSingletonsInstantiated() {
            try (var connection = source.getConnection()) {
                if (!"MySQL".equals(connection.getMetaData().getDatabaseProductName())) return;
                verifyConnection(connection);
                requireBound(connection);
            } catch (SQLException failure) {
                throw new IllegalStateException("Cannot verify application database clock", failure);
            }
        }
    }

    private static void verifyProbeClock(Connection connection) throws SQLException {
        try (var query = connection.createStatement();
             var rows = query.executeQuery("""
                     SELECT TIMESTAMPDIFF(SECOND,created_at,started_at)
                     FROM monitor_probe_run ORDER BY id DESC LIMIT 32
                     """)) {
            int displaced = 0;
            while (rows.next()) {
                long difference = rows.getLong(1);
                if (Math.abs(difference) >= 840 && Math.abs(difference - Math.round(difference / 900.0) * 900) <= 30) {
                    displaced++;
                }
            }
            if (displaced >= 3) {
                throw new IllegalStateException("Monitor application and database timestamps disagree; "
                        + "verify historical monitor_probe_run and monitor_probe cursors before adoption");
            }
        }
    }

    private static boolean hasTable(Connection connection, String name) throws SQLException {
        try (var query = connection.prepareStatement("""
                SELECT 1 FROM information_schema.tables WHERE table_schema=DATABASE() AND table_name=?
                """)) {
            query.setString(1, name);
            try (var rows = query.executeQuery()) { return rows.next(); }
        }
    }
}

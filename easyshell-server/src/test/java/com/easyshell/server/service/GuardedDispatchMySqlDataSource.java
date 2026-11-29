package com.easyshell.server.service;

import org.springframework.jdbc.datasource.AbstractDataSource;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.*;
import java.util.*;

/** Test-only guard. Never points at the identity proof schema or prints private parameters. */
final class GuardedDispatchMySqlDataSource extends AbstractDataSource {
    private static final String PREFIX = "EASYSHELL_LITE_DISPATCH_MYSQL_";
    private final String url = System.getenv(PREFIX + "URL");
    private final String database = databaseName(url);
    private final String password = secret("PASSWORD");
    private final String nonce = secret("NONCE");
    private String serverUuid;

    @Override public synchronized Connection getConnection() throws SQLException {
        require(database != null, "Use an isolated loopback dispatch proof URL and random proof schema");
        require(password != null && nonce != null && nonce.matches("[0-9a-fA-F]{64}"), "Private proof parameters required");
        require(DriverManager.getLogWriter() == null, "Disable DriverManager logging");
        Connection connection;
        try { connection = DriverManager.getConnection(url, "proof", password); }
        catch (Exception e) { throw new SQLException("Cannot open isolated dispatch proof connection"); }
        try {
            try (var s = connection.createStatement(); var r = s.executeQuery(
                    "SELECT DATABASE(),VERSION(),CURRENT_USER(),@@server_uuid,@@transaction_isolation")) {
                require(r.next() && database.equals(r.getString(1)) && r.getString(2).startsWith("8.")
                        && r.getString(3).startsWith("proof@"), "Unexpected dispatch proof database identity");
                require("REPEATABLE-READ".equals(r.getString(5)), "MySQL REPEATABLE READ required");
                if (serverUuid == null) serverUuid = r.getString(4);
                require(Objects.equals(serverUuid, r.getString(4)), "Dispatch proof server changed");
            }
            try (var s = connection.createStatement(); var r = s.executeQuery("SELECT nonce FROM easyshell_proof_guard LIMIT 2")) {
                require(r.next() && nonce.equals(r.getString(1)) && !r.next(), "Dispatch proof guard mismatch");
            }
            return connection;
        } catch (SQLException | RuntimeException e) {
            connection.close(); throw new SQLException("Dispatch proof guard validation failed");
        }
    }
    @Override public Connection getConnection(String user, String password) throws SQLException {
        throw new SQLException("Use guarded dispatch proof connection");
    }
    void requireGuardOnly(Connection connection) throws SQLException {
        boolean visible = false;
        try (var s = connection.createStatement(); var r = s.executeQuery(
                "SELECT TABLE_SCHEMA,GRANTEE,CURRENT_USER() FROM information_schema.SCHEMA_PRIVILEGES WHERE PRIVILEGE_TYPE='SELECT'")) {
            while (r.next()) {
                String account = r.getString(3); int at = account.lastIndexOf('@');
                String grantee = "'" + account.substring(0, at) + "'@'" + account.substring(at + 1) + "'";
                if (grantee.equals(r.getString(2)) && Set.of(database, database.replace("_", "\\_")).contains(r.getString(1))) visible = true;
            }
        }
        require(visible, "Proof account requires direct schema SELECT");
        try (var s = connection.createStatement(); var r = s.executeQuery(
                "SELECT TABLE_NAME FROM information_schema.TABLES WHERE TABLE_SCHEMA=DATABASE()")) {
            require(r.next() && "easyshell_proof_guard".equals(r.getString(1)) && !r.next(), "Dispatch proof database must be guard-only");
        }
    }
    private static String secret(String suffix) {
        String file = System.getenv(PREFIX + suffix + "_FILE");
        if (file == null || file.isBlank()) return System.getenv(PREFIX + suffix);
        try { return Files.readString(Path.of(file)).stripTrailing(); }
        catch (Exception e) { throw new IllegalStateException("Cannot read private dispatch proof parameter file"); }
    }
    private static String databaseName(String value) {
        if (value == null) return null;
        var m = java.util.regex.Pattern.compile("jdbc:mysql://127\\.0\\.0\\.1:([0-9]{2,5})/"
                + "(easyshell_lite_proof_[0-9a-f]{8,32})\\?useSSL=false&allowPublicKeyRetrieval=true&serverTimezone=UTC").matcher(value);
        if (!m.matches()) return null;
        int port = Integer.parseInt(m.group(1));
        return port > 0 && port <= 65535 && port != 3306 ? m.group(2) : null;
    }
    private static void require(boolean condition, String message) throws SQLException {
        if (!condition) throw new SQLException(message);
    }
}

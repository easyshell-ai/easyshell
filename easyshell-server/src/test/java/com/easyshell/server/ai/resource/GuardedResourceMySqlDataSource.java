package com.easyshell.server.ai.resource;

import org.springframework.jdbc.datasource.AbstractDataSource;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.*;
import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;

/** Test-only opt-in connection guard; never logs credentials or creates an environment. */
final class GuardedResourceMySqlDataSource extends AbstractDataSource {
    private static final String PREFIX = "EASYSHELL_RESOURCE_MYSQL_";
    private final String url = System.getenv(PREFIX + "URL");
    private final String database = databaseName(url);
    private final String username = System.getenv(PREFIX + "USER");
    private final String password = secret("PASSWORD");
    private final String nonce = secret("NONCE");
    private String serverUuid;
    volatile Consumer<Connection> beforeLedgerLock = connection -> {};

    @Override public Connection getConnection() throws SQLException {
        require(database != null, "Use a random resource proof schema on loopback, non-3306 port");
        require(username != null && username.matches("easyshell_experience_proof_[a-z0-9]+"),
                "Use a dedicated scoped synthetic proof account");
        require(password != null && !password.isBlank() && nonce != null && nonce.matches("[0-9a-fA-F]{64}"),
                "Private password and 64-hex nonce required");
        require(DriverManager.getLogWriter() == null, "Disable DriverManager logging");
        Connection connection;
        try { connection = DriverManager.getConnection(url, username, password); }
        catch (SQLException failure) { throw new SQLException("Cannot connect to isolated resource proof database"); }
        try {
            try (var s = connection.createStatement(); var r = s.executeQuery(
                    "SELECT DATABASE(),VERSION(),CURRENT_USER(),@@server_uuid,@@transaction_isolation")) {
                require(r.next() && database.equals(r.getString(1)) && r.getString(2).startsWith("8.")
                        && Set.of(username + "@localhost", username + "@127.0.0.1").contains(r.getString(3)),
                        "Unexpected resource proof database identity");
                require("REPEATABLE-READ".equals(r.getString(5)), "Default isolation must be MySQL REPEATABLE READ");
                synchronized (this) {
                    if (serverUuid == null) serverUuid = r.getString(4);
                    require(serverUuid != null && !serverUuid.isBlank() && Objects.equals(serverUuid, r.getString(4)),
                            "Resource proof server identity changed");
                }
            }
            try (var s = connection.createStatement(); var r = s.executeQuery("SELECT nonce FROM easyshell_proof_guard LIMIT 2")) {
                require(r.next() && nonce.equals(r.getString(1)) && !r.next(), "Resource proof nonce mismatch");
            }
            return observe(connection);
        } catch (SQLException | RuntimeException failure) {
            connection.close();
            throw new SQLException("Resource proof guard validation failed");
        }
    }

    @Override public Connection getConnection(String username, String password) throws SQLException {
        throw new SQLException("Use guarded resource proof connection");
    }

    void requireGuardOnly(Connection connection) throws SQLException {
        try (var s = connection.createStatement(); var r = s.executeQuery("SHOW GRANTS")) {
            while (r.next()) {
                String grant = r.getString(1);
                String literal = " ON `" + database + "`.* TO ";
                String escaped = " ON `" + database.replace("_", "\\_") + "`.* TO ";
                require(grant.startsWith("GRANT USAGE ON *.* TO ")
                                || (grant.startsWith("GRANT ") && (grant.contains(literal) || grant.contains(escaped))
                                && !grant.contains("WITH GRANT OPTION")),
                        "Proof account must have privileges only on its exact isolated schema, without roles");
            }
        }
        boolean visible = false;
        try (var s = connection.createStatement(); var r = s.executeQuery(
                "SELECT TABLE_SCHEMA,GRANTEE,CURRENT_USER() FROM information_schema.SCHEMA_PRIVILEGES WHERE PRIVILEGE_TYPE='SELECT'")) {
            while (r.next()) {
                String account = r.getString(3);
                int at = account.lastIndexOf('@');
                String grantee = "'" + account.substring(0, at) + "'@'" + account.substring(at + 1) + "'";
                if (grantee.equals(r.getString(2)) && Set.of(database, database.replace("_", "\\_")).contains(r.getString(1))) visible = true;
            }
        }
        require(visible, "Direct SELECT grant on the proof schema required");
        try (var s = connection.createStatement(); var r = s.executeQuery(
                "SELECT TABLE_NAME FROM information_schema.TABLES WHERE TABLE_SCHEMA=DATABASE()")) {
            require(r.next() && "easyshell_proof_guard".equals(r.getString(1)) && !r.next(),
                    "A fresh guard-only proof schema is required for every run");
        }
    }

    private Connection observe(Connection connection) {
        return (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(), new Class<?>[]{Connection.class},
                (proxy, method, arguments) -> {
                    try {
                        Object result = method.invoke(connection, arguments);
                        if (method.getName().equals("prepareStatement") && arguments[0] instanceof String sql
                                && sql.equals("SELECT agent_id, generation, active FROM host_identity WHERE agent_id = ? FOR UPDATE")) {
                            var statement = (PreparedStatement) result;
                            return Proxy.newProxyInstance(PreparedStatement.class.getClassLoader(), new Class<?>[]{PreparedStatement.class},
                                    (p, m, args) -> {
                                        if (m.getName().startsWith("execute")) beforeLedgerLock.accept(connection);
                                        try { return m.invoke(statement, args); }
                                        catch (InvocationTargetException e) { throw e.getCause(); }
                                    });
                        }
                        return result;
                    } catch (InvocationTargetException e) { throw e.getCause(); }
                });
    }

    private static String secret(String suffix) {
        String file = System.getenv(PREFIX + suffix + "_FILE");
        if (file == null || file.isBlank()) return System.getenv(PREFIX + suffix);
        try { return Files.readString(Path.of(file)).stripTrailing(); }
        catch (Exception failure) { throw new IllegalStateException("Cannot read private resource proof parameter file"); }
    }

    private static String databaseName(String value) {
        if (value == null) return null;
        var match = java.util.regex.Pattern.compile("jdbc:mysql://127\\.0\\.0\\.1:([0-9]{2,5})/"
                + "(easyshell_lite_proof_[0-9a-f]{8,32})\\?useSSL=false&allowPublicKeyRetrieval=true&serverTimezone=UTC").matcher(value);
        if (!match.matches()) return null;
        int port = Integer.parseInt(match.group(1));
        return port > 0 && port <= 65535 && port != 3306 ? match.group(2) : null;
    }

    private static void require(boolean condition, String message) throws SQLException {
        if (!condition) throw new SQLException(message);
    }
}

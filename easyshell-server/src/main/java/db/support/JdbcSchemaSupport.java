package db.support;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.SQLException;

/** Dialect-neutral guards for final-chain migrations whose tables may already exist in the frozen schema. */
public final class JdbcSchemaSupport {
    private JdbcSchemaSupport() { }

    public static boolean tableExists(Connection connection, String table) throws SQLException {
        DatabaseMetaData meta = connection.getMetaData();
        for (String name : new String[]{table, table.toLowerCase(java.util.Locale.ROOT), table.toUpperCase(java.util.Locale.ROOT)}) {
            try (ResultSet rows = meta.getTables(connection.getCatalog(), schema(connection), name,
                    new String[]{"TABLE"})) {
                if (rows.next()) return true;
            }
        }
        return false;
    }

    public static boolean columnExists(Connection connection, String table, String column) throws SQLException {
        DatabaseMetaData meta = connection.getMetaData();
        for (String name : new String[]{table, table.toLowerCase(java.util.Locale.ROOT), table.toUpperCase(java.util.Locale.ROOT)}) {
            try (ResultSet rows = meta.getColumns(connection.getCatalog(), schema(connection), name, column)) {
                if (rows.next()) return true;
            }
        }
        return false;
    }

    public static boolean indexExists(Connection connection, String table, String index) throws SQLException {
        DatabaseMetaData meta = connection.getMetaData();
        for (String name : new String[]{table, table.toLowerCase(java.util.Locale.ROOT), table.toUpperCase(java.util.Locale.ROOT)}) {
            try (ResultSet rows = meta.getIndexInfo(connection.getCatalog(), schema(connection), name, false, true)) {
                while (rows.next()) {
                    String found = rows.getString("INDEX_NAME");
                    if (found != null && found.equalsIgnoreCase(index)) return true;
                }
            }
        }
        return false;
    }

    private static String schema(Connection connection) throws SQLException {
        try { return connection.getSchema(); }
        catch (AbstractMethodError | SQLException unsupported) { return null; }
    }
}

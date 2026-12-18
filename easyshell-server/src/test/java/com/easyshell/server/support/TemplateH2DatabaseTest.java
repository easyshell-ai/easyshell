package com.easyshell.server.support;

import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

import static org.assertj.core.api.Assertions.assertThat;

class TemplateH2DatabaseTest {
    @Test
    void clonesContainTheMigratedSchemaAndDoNotShareRows() throws Exception {
        String first = TemplateH2Database.newUrl();
        String second = TemplateH2Database.newUrl();
        try (Connection a = DriverManager.getConnection(first, "sa", "");
             Connection b = DriverManager.getConnection(second, "sa", "")) {
            try (Statement statement = a.createStatement()) {
                statement.executeUpdate("INSERT INTO host_credential(ip,ssh_port,ssh_username,auth_type,provision_status) "
                        + "VALUES('template-a.test',22,'root','password','SAVED')");
            }
            assertThat(count(a, "select count(*) from host_credential")).isEqualTo(1);
            assertThat(count(b, "select count(*) from host_credential")).isZero();
            String current = """
                    SELECT COUNT(*) FROM "flyway_schema_history" WHERE "version"='1.2.129' AND "success"=TRUE
                    """;
            assertThat(count(a, current)).isOne();
            assertThat(count(b, current)).isOne();
        }
    }

    private static int count(Connection connection, String sql) throws Exception {
        try (Statement statement = connection.createStatement(); ResultSet result = statement.executeQuery(sql)) {
            result.next();
            return result.getInt(1);
        }
    }
}

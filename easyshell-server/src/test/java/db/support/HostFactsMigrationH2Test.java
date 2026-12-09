package db.support;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.sql.DriverManager;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class HostFactsMigrationH2Test {
    @ParameterizedTest
    @CsvSource({"migration, 1.2.85, 1.2.86", "finalmigration, 1.2.56, 1.2.57"})
    void historicalHostFactsSchemasValidateIndependently(String location, String previous, String latest)
            throws Exception {
        String url = "jdbc:h2:mem:host_facts_" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE";
        try (var connection = DriverManager.getConnection(url, "sa", "")) {
            Flyway.configure().dataSource(url, "sa", "").locations("classpath:db/" + location)
                    .target(previous).load().migrate();
            assertThat(JdbcSchemaSupport.tableExists(connection, "host_facts_run")).isFalse();
            assertThat(JdbcSchemaSupport.tableExists(connection, "host_facts_section")).isFalse();
            if ("finalmigration".equals(location)) assertThat(FinalSchemaContract.verify(connection)).isEmpty();

            var flyway = Flyway.configure().dataSource(url, "sa", "").locations("classpath:db/" + location)
                    .target(latest).load();
            assertThat(flyway.migrate().migrationsExecuted).isEqualTo(1);
            assertThat(flyway.info().current().getVersion().getVersion()).isEqualTo(latest);
            assertThat(flyway.info().current().getChecksum()).isEqualTo(HostFactsSchema.checksum());
            flyway.validate();
            assertThat(flyway.migrate().migrationsExecuted).isZero();
            assertThat(JdbcSchemaSupport.indexExists(connection, "host_facts_run", "idx_host_facts_run_sweep")).isTrue();
            assertThat(JdbcSchemaSupport.columnExists(connection, "host_facts_run", "deadline_at")).isTrue();
            assertThat(JdbcSchemaSupport.columnExists(connection, "host_facts_section", "complete_facts")).isTrue();
            if ("finalmigration".equals(location)) assertThat(FinalSchemaContract.verifyHostFacts(connection)).isEmpty();
        }
    }

    @ParameterizedTest
    @CsvSource({"migration, 1.2.93, 1.2.94", "finalmigration, 1.2.64, 1.2.65"})
    void capacityExtendsTheExistingSectionConstraint(String location, String previous, String latest) throws Exception {
        String url = "jdbc:h2:mem:capacity_facts_" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE";
        try (var connection = DriverManager.getConnection(url, "sa", "")) {
            Flyway.configure().dataSource(url, "sa", "").locations("classpath:db/" + location)
                    .target(previous).load().migrate();
            var flyway = Flyway.configure().dataSource(url, "sa", "").locations("classpath:db/" + location)
                    .target(latest).load();
            assertThat(flyway.migrate().migrationsExecuted).isEqualTo(1);
            flyway.validate();
            try (var statement = connection.createStatement();
                 var constraint = statement.executeQuery("""
                         SELECT check_clause FROM information_schema.check_constraints
                         WHERE constraint_name='ck_host_facts_section_capacity_code'
                         """)) {
                assertThat(constraint.next()).isTrue();
                assertThat(constraint.getString(1)).contains("'OS'", "'PACKAGES'", "'SERVICES'", "'CONTAINERS'", "'CAPACITY'");
            }
        }
    }
}

package com.easyshell.server.config;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import java.util.UUID;
import static org.assertj.core.api.Assertions.*;

class HostProvisionMigrationTest {
    @Test void freshReleasedAndExistingLiteReachSameAttemptSchemaWithoutInventingHistory() {
        for (String path : new String[]{"fresh", "released112", "existinglite"}) {
            var source = new DriverManagerDataSource("jdbc:h2:mem:host_upgrade_" + UUID.randomUUID()
                    + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1", "sa", "");
            var jdbc = new JdbcTemplate(source);
            if (path.equals("released112")) new ResourceDatabasePopulator(new ClassPathResource("db/released-1.1.2.sql")).execute(source);
            if (path.equals("existinglite")) Flyway.configure().dataSource(source).target("1.2.0").load().migrate();
            if (!path.equals("fresh")) {
                jdbc.update("INSERT INTO host_credential(ip,ssh_port,ssh_username,auth_type,provision_status,provision_log) VALUES('legacy.example',22,'root','password','STARTING','legacy diagnostic preserved')");
            }
            var flyway = Flyway.configure().dataSource(source).baselineOnMigrate(true).baselineVersion("1.1.2")
                    .callbacks(new ReleasedSchemaBaselineGuard()).load();
            flyway.migrate();
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM host_provision_attempt", Integer.class)).isZero();
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM host_provision_owner", Integer.class)).isZero();
            jdbc.update("INSERT INTO host_credential(ip,ssh_port,ssh_username,auth_type,provision_status) VALUES('status-proof',22,'root','password','SAVED')");
            for(String outcome:java.util.List.of("BLOCKED_EXISTING_INSTALLATION","RECONCILIATION_INCONCLUSIVE","FRESH_INSTALL_ELIGIBLE","INSTALLED_UNVERIFIED","INTERRUPTED_UNKNOWN")){
                jdbc.update("UPDATE host_credential SET provision_status=? WHERE ip='status-proof'",outcome);
                assertThat(jdbc.queryForObject("SELECT provision_status FROM host_credential WHERE ip='status-proof'",String.class)).isEqualTo(outcome);
            }
            if (!path.equals("fresh")) {
                assertThat(jdbc.queryForObject("SELECT provision_log FROM host_credential WHERE ip='legacy.example'", String.class)).isEqualTo("legacy diagnostic preserved");
                assertThat(jdbc.queryForObject("SELECT latest_attempt_id FROM host_credential WHERE ip='legacy.example'", String.class)).isNull();
            }
            assertThat(flyway.migrate().migrationsExecuted).isZero();
        }
    }
}

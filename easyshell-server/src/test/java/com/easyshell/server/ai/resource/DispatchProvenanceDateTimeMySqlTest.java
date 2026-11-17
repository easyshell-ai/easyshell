package com.easyshell.server.ai.resource;

import com.easyshell.server.service.DispatchProvenanceService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import java.sql.ResultSet;
import java.time.LocalDateTime;
import java.util.TimeZone;
import static org.assertj.core.api.Assertions.assertThat;

/** Real Connector/J DATETIME decoding across different JVM/connection zones. */
@EnabledIfEnvironmentVariable(named="EASYSHELL_RESOURCE_MYSQL_URL",matches="(?s).+")
class DispatchProvenanceDateTimeMySqlTest {
    @Test void scopeTimestampKeepsUtcWallClockWhenJvmAndConnectorZonesDiffer() throws Exception {
        var previous = TimeZone.getDefault();
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("Asia/Tokyo"));
            var source = new GuardedResourceMySqlDataSource();
            try (var connection = source.getConnection()) {
                source.requireGuardOnly(connection);
                var reader = DispatchProvenanceService.class.getDeclaredMethod("time", ResultSet.class, int.class);
                reader.setAccessible(true);
                try (var statement = connection.createStatement(); var rows = statement.executeQuery(
                        "SELECT CAST('2026-11-16 06:53:11.850392' AS DATETIME(6)),CAST(NULL AS DATETIME(6))")) {
                    assertThat(rows.next()).isTrue();
                    var expected = LocalDateTime.parse("2026-11-16T06:53:11.850392");
                    assertThat(reader.invoke(null, rows, 1)).isEqualTo(expected);
                    assertThat(reader.invoke(null, rows, 2)).isNull();
                    // Fixture must actually expose the prior zone conversion bug.
                    assertThat(rows.getTimestamp(1).toLocalDateTime()).isNotEqualTo(expected);
                }
            }
        } finally {
            TimeZone.setDefault(previous);
        }
    }
}

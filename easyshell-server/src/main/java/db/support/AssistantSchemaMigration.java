package db.support;

import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.util.List;
import java.util.zip.CRC32;

/** The two schema histories execute exactly the same DDL and checksum at their respective versions. */
public abstract class AssistantSchemaMigration extends BaseJavaMigration {
    private final List<String> ddl;

    protected AssistantSchemaMigration(List<String> ddl) {
        this.ddl = List.copyOf(ddl);
    }

    @Override
    public final Integer getChecksum() {
        var crc = new CRC32();
        crc.update(String.join("\n", ddl).getBytes(StandardCharsets.UTF_8));
        return (int) crc.getValue();
    }

    @Override
    public final void migrate(Context context) throws SQLException {
        try (var statement = context.getConnection().createStatement()) {
            for (String sql : ddl) statement.execute(sql);
        }
    }
}

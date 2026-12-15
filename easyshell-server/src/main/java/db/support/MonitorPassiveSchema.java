package db.support;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.zip.CRC32;

public final class MonitorPassiveSchema {
    private static final String RESOURCE = "/db/schema/monitor-passive-v1.sql";
    // Keep both sort keys for MySQL's reverse index seek. Observations remain a version-bound read fallback.
    private static final String LEGACY_SAMPLES = """
            SELECT p.id,r.finished_at,r.trusted,r.collection_revision
            FROM monitor_probe p LEFT JOIN monitor_probe_run r ON r.id=(
                SELECT v.id FROM monitor_probe_run v /*! FORCE INDEX (idx_monitor_run_probe_id) */
                WHERE v.probe_id=p.id AND v.collection_revision=p.collection_revision AND v.finished_at IS NOT NULL
                    AND (v.reading_valid=TRUE OR v.trusted=TRUE AND v.probe_version=p.version
                        OR (v.evaluation_state IS NULL AND v.probe_version=p.version AND
                            (v.status='HEALTHY' OR (v.status='UNHEALTHY' AND
                                p.kind IN ('HTTP','TCP','PING','BANDWIDTH')))))
                ORDER BY v.probe_id DESC,v.id DESC LIMIT 1)
            WHERE p.id>? ORDER BY p.id LIMIT 256
            """;
    private static final String SEED_SAMPLE = """
            UPDATE monitor_probe SET sample_at=?,sample_trusted=?,sample_revision=collection_revision
            WHERE id=? AND collection_revision=?
            """;

    private MonitorPassiveSchema() {}

    public static void install(Connection connection) throws IOException, SQLException {
        boolean h2 = "H2".equals(connection.getMetaData().getDatabaseProductName());
        try (var statement = connection.createStatement()) {
            statement.execute("ALTER TABLE monitor_probe DROP "
                    + (h2 ? "CONSTRAINT " : "CHECK ") + "ck_monitor_probe_kind");
        }
        FinalSchemaInstaller.executeResource(connection, RESOURCE);
        seedLegacySamples(connection);
    }

    private static void seedLegacySamples(Connection connection) throws SQLException {
        try (var page = connection.prepareStatement(LEGACY_SAMPLES);
             var seed = connection.prepareStatement(SEED_SAMPLE)) {
            long after = 0;
            while (true) {
                page.setLong(1, after);
                try (var rows = page.executeQuery()) {
                    if (!rows.next()) return;
                    do {
                        after = rows.getLong("id");
                        var finished = rows.getTimestamp("finished_at");
                        if (finished == null) continue;
                        seed.setTimestamp(1, finished);
                        seed.setBoolean(2, rows.getBoolean("trusted"));
                        seed.setLong(3, after);
                        seed.setLong(4, rows.getLong("collection_revision"));
                        seed.addBatch();
                    } while (rows.next());
                }
                seed.executeBatch();
            }
        }
    }

    public static int checksum() {
        var crc = new CRC32();
        try (var input = MonitorPassiveSchema.class.getResourceAsStream(RESOURCE)) {
            if (input == null) throw new IOException("Missing monitor passive schema");
            crc.update(input.readAllBytes());
            crc.update(LEGACY_SAMPLES.getBytes(StandardCharsets.UTF_8));
            crc.update(SEED_SAMPLE.getBytes(StandardCharsets.UTF_8));
            return (int) crc.getValue();
        } catch (IOException failure) {
            throw new IllegalStateException("Cannot checksum monitor passive schema", failure);
        }
    }
}

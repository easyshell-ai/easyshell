package com.easyshell.server.support;

import org.flywaydb.core.Flyway;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Isolated H2 databases cloned from one Flyway-migrated template.
 *
 * <p>Use this for service/integration tests that need the real final schema and triggers
 * but are not testing the migration path itself. The full {@code db/migration} chain is
 * still executed once per template, and every test gets its own copy of the resulting
 * database, so test isolation and immutable-evidence guards are preserved.
 *
 * <p>Do <strong>not</strong> use this for migration tests. Tests that assert upgrade,
 * trigger, backfill or schema-history behavior must run Flyway themselves.
 *
 * <p>The template and clones use file-backed H2 databases. This is intentional: an
 * in-memory H2 database cannot be cloned without replaying every migration.
 */
public final class TemplateH2Database {
    private static final Path ROOT = createRoot();
    private static final AtomicInteger TEMPLATE_IDS = new AtomicInteger();
    private static final AtomicInteger DATABASE_IDS = new AtomicInteger();
    private static final ConcurrentHashMap<String, Path> TEMPLATES = new ConcurrentHashMap<>();

    private TemplateH2Database() {
    }

    /** Clone of the migrated template using {@code MODE=MySQL}. */
    public static String newUrl() {
        return newUrl(";MODE=MySQL");
    }

    /**
     * Clone of the migrated template with extra H2 options.
     *
     * @param options H2 connection options, for example {@code ";MODE=MySQL;DATABASE_TO_LOWER=TRUE"}.
     *                {@code DB_CLOSE_DELAY} and {@code DB_CLOSE_ON_EXIT} are managed by this class.
     */
    public static String newUrl(String options) {
        String normalized = normalize(options);
        Path template = template(normalized);
        Path target = ROOT.resolve("db-" + DATABASE_IDS.incrementAndGet());
        try {
            Files.copy(template.resolveSibling(template.getFileName() + ".mv.db"),
                    target.resolveSibling(target.getFileName() + ".mv.db"));
        } catch (IOException failure) {
            throw new IllegalStateException("Cannot clone the migrated H2 template", failure);
        }
        target.toFile().deleteOnExit();
        target.resolveSibling(target.getFileName() + ".mv.db").toFile().deleteOnExit();
        return "jdbc:h2:file:" + target + normalized + ";DB_CLOSE_DELAY=-1;DB_CLOSE_ON_EXIT=FALSE";
    }

    private static Path template(String options) {
        return TEMPLATES.computeIfAbsent(options, key -> {
            Path path = ROOT.resolve("template-" + TEMPLATE_IDS.incrementAndGet());
            String url = "jdbc:h2:file:" + path + key + ";DB_CLOSE_ON_EXIT=FALSE";
            Flyway.configure()
                    .dataSource(url, "sa", "")
                    .locations("classpath:db/migration")
                    .baselineOnMigrate(true)
                    .validateOnMigrate(true)
                    .load()
                    .migrate();
            path.toFile().deleteOnExit();
            path.resolveSibling(path.getFileName() + ".mv.db").toFile().deleteOnExit();
            return path;
        });
    }

    private static String normalize(String options) {
        String normalized = options == null ? "" : options.trim();
        if (!normalized.isEmpty() && !normalized.startsWith(";")) {
            normalized = ";" + normalized;
        }
        return normalized
                .replaceAll(";DB_CLOSE_DELAY=\\d+", "")
                .replace(";DB_CLOSE_ON_EXIT=FALSE", "")
                .replace(";DB_CLOSE_ON_EXIT=TRUE", "");
    }

    private static Path createRoot() {
        try {
            Path root = Files.createTempDirectory("easyshell-test-h2-");
            root.toFile().deleteOnExit();
            return root;
        } catch (IOException failure) {
            throw new IllegalStateException("Cannot create the H2 test template directory", failure);
        }
    }
}

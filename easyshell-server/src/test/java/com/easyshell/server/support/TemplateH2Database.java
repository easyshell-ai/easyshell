package com.easyshell.server.support;

import org.flywaydb.core.Flyway;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.HexFormat;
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
    private static final Path TEMPLATE_ROOT = Path.of(System.getProperty("easyshell.test.h2Templates", ROOT.toString()));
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
        Path template = TEMPLATES.computeIfAbsent(normalized, TemplateH2Database::template);
        Path target = ROOT.resolve("db-" + DATABASE_IDS.incrementAndGet());
        try {
            Files.copy(template, databaseFile(target));
        } catch (IOException failure) {
            throw new IllegalStateException("Cannot clone the migrated H2 template", failure);
        }
        databaseFile(target).toFile().deleteOnExit();
        return "jdbc:h2:file:" + target + normalized + ";DB_CLOSE_DELAY=-1;DB_CLOSE_ON_EXIT=FALSE";
    }

    private static Path databaseFile(Path path) {
        return path.resolveSibling(path.getFileName() + ".mv.db");
    }

    private static Path template(String options) {
        String id = HexFormat.of().formatHex(options.getBytes(StandardCharsets.UTF_8));
        Path template = TEMPLATE_ROOT.resolve(id + ".mv.db");
        Path lock = TEMPLATE_ROOT.resolve(id + ".lock");
        if (TEMPLATE_ROOT.equals(ROOT)) {
            lock.toFile().deleteOnExit();
            template.toFile().deleteOnExit();
        }
        // The JVM cache serializes local callers. The file lock coordinates separate Gradle workers.
        try (FileChannel channel = FileChannel.open(lock, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var ignored = channel.lock()) {
            if (Files.isRegularFile(template)) return template;
            Path path = TEMPLATE_ROOT.resolve("template-" + id);
            Path pending = databaseFile(path);
            Files.deleteIfExists(pending);
            String url = "jdbc:h2:file:" + path + options + ";DB_CLOSE_ON_EXIT=FALSE";
            Flyway.configure()
                    .dataSource(url, "sa", "")
                    .locations("classpath:db/migration")
                    .baselineOnMigrate(true)
                    .validateOnMigrate(true)
                    .load()
                    .migrate();
            // Publish only after Flyway closes the migrated database.
            return Files.move(pending, template, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException failure) {
            throw new IllegalStateException("Cannot prepare the migrated H2 template", failure);
        }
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

# Server test database guide

Use `TemplateH2Database` for service and integration tests that need the real final schema
and triggers but are **not** testing the migration path.

```java
@DynamicPropertySource
static void database(DynamicPropertyRegistry registry) {
    String url = TemplateH2Database.newUrl(";MODE=MySQL;DATABASE_TO_LOWER=TRUE");
    registry.add("spring.datasource.url", () -> url);
}
```

The helper runs the complete `classpath:db/migration` chain once into a file-backed H2
template, then copies it for each test context. Every test still gets a fresh database,
including identity counters, Flyway history, triggers and immutable-evidence guards, without
replaying 83 migrations per test method.

## Rules

- Do **not** use `TemplateH2Database` in migration tests. Tests that assert Flyway upgrades,
  backfills, trigger behavior or schema history must run Flyway themselves from an empty
  database.
- Keep at least one test that runs the full `db/migration` chain; existing migration tests
  are the coverage guard.
- Give every Spring context its own `newUrl(...)` value. Do not share one URL across
  independent contexts unless the test resets all rows and identity counters.
- Prefer `@DirtiesContext(AFTER_CLASS)` plus explicit `@BeforeEach` cleanup where safe.
  `AFTER_EACH_TEST_METHOD` is supported: each new context gets a fresh template clone, not a
  fresh migration run.
- Do not add `DB_CLOSE_DELAY` yourself; the helper manages the template and clone lifecycle.
- Keep the same `DATABASE_TO_LOWER` setting used to build the template.
- Keep `h2.javaSystemCompiler=true` in `build.gradle.kts`; H2 2.3's in-process javac scans
  large provider SDK classpaths and makes migration tests take many minutes.

## Why this exists

The test schema is built by 83 migrations (52 SQL + 31 Java). Classes such as
`ScriptExecNodeExecutorTest` and `HostProvisionAttemptsTest` recreate a database for each
test method, so replaying all migrations dominated the full server test run. The template
keeps the same migration coverage once per JVM while preserving per-test isolation.

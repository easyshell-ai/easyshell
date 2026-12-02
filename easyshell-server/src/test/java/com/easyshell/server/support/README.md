# Server test database guide

Use `TemplateH2Database` for service and integration tests that need the **real final
schema and triggers** but do not test the migration path itself.

```java
@DynamicPropertySource
static void database(DynamicPropertyRegistry registry) {
    String url = TemplateH2Database.newUrl(";MODE=MySQL;DATABASE_TO_LOWER=TRUE");
    registry.add("spring.datasource.url", () -> url);
}
```

Why: `TemplateH2Database` runs the full `classpath:db/migration` chain **once** into a
file-backed H2 template, then copies that template for every test context. Each test still
gets a fresh database, including identity counters, Flyway history, triggers and immutable
evidence guards, without replaying 83 migrations per test method.

Rules:

- **Do not** use `TemplateH2Database` in migration tests. Tests that assert upgrade,
  backfill, trigger or schema-history behavior must run Flyway themselves from an empty
  database.
- Keep at least one test that runs the full `db/migration` chain; existing migration tests
  cover that path.
- If a test needs different H2 options, pass them to `newUrl(...)`; do not copy a template
  built with different `DATABASE_TO_LOWER` settings.
- Prefer `@DirtiesContext(AFTER_CLASS)` over `AFTER_EACH_TEST_METHOD` when the test can
  isolate itself with `@BeforeEach`. `AFTER_EACH_TEST_METHOD` is still supported: each new
  context gets a fresh template clone, not a fresh migration run.
- Do not add `DB_CLOSE_DELAY` yourself; the helper manages the lifecycle of template and
  clone connections.

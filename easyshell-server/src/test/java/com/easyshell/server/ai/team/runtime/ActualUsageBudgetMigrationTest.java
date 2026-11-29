package com.easyshell.server.ai.team.runtime;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import java.lang.reflect.InvocationTargetException;
import java.sql.*;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.*;

class ActualUsageBudgetMigrationTest {
    @Test void historical12111RowsIncludingZeroCountEmptyCounterAndCiphertextSurviveUpgrade() throws Exception {
        String url = url();
        Flyway.configure().dataSource(url, "sa", "").target("1.2.11.1").load().migrate();
        var j = fixtureJdbc(url, null, Map.of());
        consultation("setup", j);
        consultation("planning", j);
        consultation("child", j, 1);
        // Synthetic opaque data only; do not decrypt, regenerate, or log the stored value.
        j.update("INSERT INTO system_config(config_key,config_value) VALUES('ai.openai.api-key','synthetic-ciphertext-preserved-verbatim')");
        assertEquals(2, j.queryForObject("SELECT count(*) FROM ai_team_model_input WHERE input_token_count=0 AND token_counter=''", Integer.class));
        assertEquals(0, j.queryForObject("SELECT count(*) FROM information_schema.columns WHERE table_name='ai_team_work_item' AND column_name='budget_mode'", Integer.class));
        var before = historicalRows(j);
        var guards = j.queryForList("SELECT trigger_name,event_manipulation,action_timing FROM information_schema.triggers ORDER BY trigger_name,event_manipulation");

        assertEquals(1, Flyway.configure().dataSource(url, "sa", "").target("1.2.12").load().migrate().migrationsExecuted);

        // Compare every pre-existing column and row, including the opaque ciphertext.
        assertTrue(before.equals(historicalRows(j, before)), "Upgrade must preserve historical rows verbatim");
        assertTrue(j.queryForList("SELECT trigger_name,event_manipulation,action_timing FROM information_schema.triggers ORDER BY trigger_name,event_manipulation").containsAll(guards), "Historical guards must remain installed");
        // Later routing migrations replace named guards and add columns. Compare only the
        // columns captured at 1.2.11.1, then exercise retention with the last pre-retirement guards.
        var remaining = Flyway.configure().dataSource(url, "sa", "").target("1.2.29").load();
        int pending = remaining.info().pending().length;
        assertTrue(pending > 0, "The historical schema must include the subsequent routing migrations");
        assertEquals(pending, remaining.migrate().migrationsExecuted);
        assertTrue(before.equals(historicalRows(j, before)), "Later migrations must preserve historical rows verbatim");
        for (String table : List.of("ai_team_work_item", "ai_team_call", "ai_team_model_input")) {
            assertEquals(2, j.queryForObject("SELECT count(*) FROM " + table + " WHERE budget_mode='STRICT'", Integer.class));
        }
        assertEquals(2, j.queryForObject("SELECT count(*) FROM ai_team_model_input WHERE input_count_status='COUNTED' AND input_token_count=0 AND token_counter=''", Integer.class));
        rejected(() -> j.update("UPDATE ai_team_model_input SET input_json='changed' WHERE id='planning-input'"));
        rejected(() -> j.update("DELETE FROM ai_team_model_input WHERE id='planning-input'"));
        rejected(() -> j.update("UPDATE ai_team_call SET decision_json='changed' WHERE id='c0'"));
        assertEquals(0, Flyway.configure().dataSource(url, "sa", "").target("1.2.29").load().migrate().migrationsExecuted);
    }

    @Test void budgetModeIsImmutableForRootChildCallAndInput() throws Exception {
        for (String mode : List.of("STRICT", "ACTUAL_USAGE")) {
            String url = usageMigration();
            var j = fixtureJdbc(url, mode, Map.of());
            consultation("setup", j);
            consultation("planning", j);
            consultation("child", j, 1);
            String other = mode.equals("STRICT") ? "ACTUAL_USAGE" : "STRICT";
            for (String[] target : List.of(new String[]{"ai_team_work_item", "root"},
                    new String[]{"ai_team_work_item", "child1"}, new String[]{"ai_team_call", "c0"},
                    new String[]{"ai_team_call", "q1"}, new String[]{"ai_team_model_input", "planning-input"},
                    new String[]{"ai_team_model_input", "expert-input1"})) {
                rejected(() -> j.update("UPDATE " + target[0] + " SET budget_mode=? WHERE id=?", other, target[1]));
                assertEquals(mode, j.queryForObject("SELECT budget_mode FROM " + target[0] + " WHERE id=?", String.class, target[1]));
                for (String invalid : List.of("strict", "actual_usage", "STRICT ", "ACTUAL_USAGE ", "", "UNKNOWN")) {
                    rejected(() -> j.update("UPDATE " + target[0] + " SET budget_mode=? WHERE id=?", invalid, target[1]));
                }
            }
        }
    }

    @Test void childCallAndInputCannotUseADifferentModeFromTheirWork() throws Exception {
        for (String mode : List.of("STRICT", "ACTUAL_USAGE")) {
            String other = mode.equals("STRICT") ? "ACTUAL_USAGE" : "STRICT";
            for (String table : List.of("ai_team_call", "ai_team_model_input")) {
                String url = usageMigration();
                var j = fixtureJdbc(url, mode, Map.of(table, other));
                var failure = assertThrows(DataAccessException.class, () -> consultation("setup", j));
                assertTrue(hasReason(failure, "BUDGET_MODE_RELATION"), "Mode mismatch must reach the budget relation guard");
                assertEquals(0, j.queryForObject("SELECT count(*) FROM " + table, Integer.class));
            }
            String url = usageMigration();
            var j = fixtureJdbc(url, mode, Map.of());
            consultation("setup", j);
            consultation("planning", j);
            var mismatchedChild = fixtureJdbc(url, mode, Map.of("ai_team_work_item", other));
            var failure = assertThrows(DataAccessException.class, () -> consultation("child", mismatchedChild, 1));
            assertTrue(hasReason(failure, "BUDGET_MODE_RELATION"), "Child mode must match its root");
            assertEquals(0, j.queryForObject("SELECT count(*) FROM ai_team_work_item WHERE id='child1'", Integer.class));
        }
    }

    @Test void nonCanonicalModeStringsAreRejectedOnRootChildCallAndInputInsertion() throws Exception {
        for (String invalid : List.of("strict", "actual_usage", "STRICT ", "ACTUAL_USAGE ", "", "UNKNOWN")) {
            for (String table : List.of("ai_team_work_item", "ai_team_call", "ai_team_model_input")) {
                String url = usageMigration();
                var j = fixtureJdbc(url, "STRICT", Map.of(table, invalid));
                var failure = assertThrows(DataAccessException.class, () -> consultation("setup", j));
                assertTrue(hasReason(failure, "BUDGET_MODE"), "Noncanonical mode must be rejected by the budget guard");
                assertEquals(0, j.queryForObject("SELECT count(*) FROM " + table, Integer.class));
            }
            String url = usageMigration();
            var j = fixtureJdbc(url, "STRICT", Map.of());
            consultation("setup", j);
            consultation("planning", j);
            var invalidChild = fixtureJdbc(url, "STRICT", Map.of("ai_team_work_item", invalid));
            var failure = assertThrows(DataAccessException.class, () -> consultation("child", invalidChild, 1));
            assertTrue(hasReason(failure, "BUDGET_MODE"), "Noncanonical child mode must be rejected");
            assertEquals(0, j.queryForObject("SELECT count(*) FROM ai_team_work_item WHERE id='child1'", Integer.class));
        }
    }

    @Test void actualUsageAllowsUnknownNullableMeasurementsButStrictRejectsEachNull() throws Exception {
        String actualUrl = usageMigration();
        var actual = fixtureJdbc(actualUrl, "ACTUAL_USAGE", Map.of());
        consultation("setup", actual);
        consultation("planning", actual);
        consultation("child", actual, 1);
        assertEquals(2, actual.queryForObject("SELECT count(*) FROM ai_team_model_input WHERE budget_mode='ACTUAL_USAGE' AND input_count_status='UNKNOWN' AND token_counter IS NULL AND input_token_count IS NULL AND max_input_tokens IS NULL", Integer.class));
        assertEquals(2, actual.queryForObject("SELECT count(*) FROM ai_team_work_item WHERE budget_mode='ACTUAL_USAGE' AND max_tokens=0", Integer.class));
        assertEquals(2, actual.queryForObject("SELECT count(*) FROM ai_team_call WHERE budget_mode='ACTUAL_USAGE' AND reserved_tokens=0", Integer.class));
        for (String column : List.of("token_counter", "input_token_count", "max_input_tokens")) {
            String strictUrl = usageMigration();
            var strict = fixtureJdbc(strictUrl, "STRICT", Map.of());
            // Alter the INSERT, not an immutable existing input, to exercise the nullable CHECK.
            var nullInput = new JdbcTemplate(new DriverManagerDataSource(strictUrl, "sa", "")) {
                @Override public int update(String sql, Object... args) {
                    if (sql.startsWith("INSERT INTO ai_team_model_input(")) {
                        sql = sql.replace("'counter',10,1000", switch (column) {
                            case "token_counter" -> "NULL,10,1000";
                            case "input_token_count" -> "'counter',NULL,1000";
                            default -> "'counter',10,NULL";
                        });
                    }
                    return super.update(sql, args);
                }
            };
            rejected(() -> consultation("setup", nullInput));
            assertEquals(0, strict.queryForObject("SELECT count(*) FROM ai_team_model_input", Integer.class));
        }
    }

    @Test void actualUsageMigrationPreservesGuardsAndMakesOnlyInputMeasurementsNullable() throws Exception {
        String url=url(); Flyway.configure().dataSource(url,"sa","").target("1.2.12").load().migrate();
        try(var c=DriverManager.getConnection(url,"sa",""); var s=c.createStatement()) {
            try(var r=s.executeQuery("SELECT count(*) FROM information_schema.check_constraints WHERE constraint_name LIKE '%usage'")) {
                r.next(); assertEquals(3,r.getInt(1));
            }
            try(var r=s.executeQuery("SELECT count(*) FROM information_schema.columns WHERE table_name='ai_team_model_input' AND column_name IN ('token_counter','input_token_count','max_input_tokens') AND is_nullable='YES'")) {
                r.next(); assertEquals(3,r.getInt(1));
            }
            try(var r=s.executeQuery("SELECT count(DISTINCT trigger_name) FROM information_schema.triggers WHERE trigger_name LIKE 'trg_b4_%'")) {
                r.next(); assertTrue(r.getInt(1)>=7);
            }
        }
    }
    @Test void driftedPreviousCheckFailsBeforeModeColumnsAreAdded() throws Exception {
        String url=url(); Flyway.configure().dataSource(url,"sa","").target("1.2.11.1").load().migrate();
        try(var c=DriverManager.getConnection(url,"sa","");var s=c.createStatement()) {
            s.execute("ALTER TABLE ai_team_work_item DROP CONSTRAINT ck_team_work_shape_b4");
            s.execute("ALTER TABLE ai_team_work_item ADD CONSTRAINT ck_team_work_shape_b4 CHECK (revision>=0)");
        }
        assertThrows(Exception.class, () -> Flyway.configure().dataSource(url,"sa","").target("1.2.12").load().migrate());
        try(var c=DriverManager.getConnection(url,"sa","");var s=c.createStatement();var r=s.executeQuery("SELECT count(*) FROM information_schema.columns WHERE table_name='ai_team_work_item' AND column_name='budget_mode'")) {
            r.next(); assertEquals(0,r.getInt(1));
        }
    }
    private String url() { return "jdbc:h2:mem:usage_"+UUID.randomUUID()+";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1"; }

    /** V12's STRICT/ACTUAL_USAGE compatibility contract; latest usage-only has separate tests. */
    private String usageMigration() {
        String url = url();
        Flyway.configure().dataSource(url, "sa", "").target("1.2.12").load().migrate();
        return url;
    }

    /** Reuse the team's real guarded SQL fixture without widening its package-private API. */
    private static void consultation(String method, JdbcTemplate jdbc, Object... tail) {
        try {
            var type = Class.forName("com.easyshell.server.ai.team.AgentTeamConsultationMigrationTest");
            var fixture = tail.length == 0 ? type.getDeclaredMethod(method, JdbcTemplate.class)
                    : type.getDeclaredMethod(method, JdbcTemplate.class, int.class);
            fixture.setAccessible(true);
            if (tail.length == 0) fixture.invoke(null, jdbc);
            else fixture.invoke(null, jdbc, tail[0]);
        } catch (InvocationTargetException e) {
            if (e.getCause() instanceof RuntimeException failure) throw failure;
            if (e.getCause() instanceof Error failure) throw failure;
            throw new AssertionError("Team fixture failed", e.getCause());
        } catch (ReflectiveOperationException e) {
            throw new AssertionError("Team migration fixture is unavailable", e);
        }
    }

    /** Only adapt inserted budget fields; every original database guard stays enabled. */
    private static JdbcTemplate fixtureJdbc(String url, String mode, Map<String, String> overrides) {
        return new JdbcTemplate(new DriverManagerDataSource(url, "sa", "")) {
            @Override public int update(String sql) {
                return update(sql, new Object[0]);
            }

            @Override public int update(String sql, Object... args) {
                if (sql.startsWith("INSERT INTO ai_team_")) {
                    int columns = sql.indexOf('(');
                    String table = sql.substring("INSERT INTO ".length(), columns);
                    if (List.of("ai_team_work_item", "ai_team_call", "ai_team_model_input").contains(table)) {
                        if (mode == null) {
                            sql = sql.replace("'counter',10,1000", "'',0,1000");
                        } else {
                            String insertedMode = overrides.getOrDefault(table, mode);
                            boolean actual = insertedMode.equals("ACTUAL_USAGE");
                            int values = sql.indexOf(") VALUES(");
                            if (values < 0 || !sql.endsWith(")")) throw new AssertionError("Fixture INSERT shape changed");
                            String extraColumns = ",budget_mode";
                            String extraValues = ",'" + insertedMode + "'";
                            if (table.equals("ai_team_model_input")) {
                                extraColumns += ",input_count_status";
                                extraValues += actual ? ",'UNKNOWN'" : ",'COUNTED'";
                            }
                            sql = sql.substring(0, values) + extraColumns + sql.substring(values, sql.length() - 1) + extraValues + ")";
                            if (actual && table.equals("ai_team_model_input")) sql = sql.replace("'counter',10,1000", "NULL,NULL,NULL");
                            if (actual && table.equals("ai_team_work_item")) {
                                sql = sql.replace("'{}',4,10000,6", "'{}',4,0,6")
                                        .replace("'{}',1,1000,2", "'{}',1,0,2")
                                        .replace(",1,100,'RESERVED',0", ",1,0,'RESERVED',0");
                            }
                            if (actual && table.equals("ai_team_call")) sql = sql.replace(",1,100,'RESERVED'", ",1,0,'RESERVED'");
                        }
                    }
                }
                return super.update(sql, args);
            }
        };
    }

    private static Map<String, List<Map<String, Object>>> historicalRows(JdbcTemplate j) {
        return historicalRows(j, null);
    }

    private static Map<String, List<Map<String, Object>>> historicalRows(JdbcTemplate j,
            Map<String, List<Map<String, Object>>> before) {
        var result = new LinkedHashMap<String, List<Map<String, Object>>>();
        for (String table : List.of("ai_chat_session", "ai_team_identity", "ai_team_participant", "ai_team_topic",
                "ai_team_reception_operation", "ai_chat_message", "ai_team_work_item", "ai_team_run", "ai_team_call",
                "ai_team_model_input", "ai_team_message_mention", "ai_team_credential_metadata", "system_config")) {
            // Select the historical columns explicitly so the new columns do not mask row preservation.
            String columns = before != null && !before.get(table).isEmpty()
                    ? String.join(",", before.get(table).get(0).keySet())
                    : String.join(",", j.queryForList("SELECT column_name FROM information_schema.columns WHERE table_name=? AND column_name NOT IN ('budget_mode','input_count_status') ORDER BY ordinal_position", String.class, table));
            result.put(table, j.query("SELECT " + columns + " FROM " + table + " ORDER BY 1", (row, index) -> {
                var values = new LinkedHashMap<String, Object>();
                var metadata = row.getMetaData();
                for (int i = 1; i <= metadata.getColumnCount(); i++) {
                    Object value = row.getObject(i);
                    // H2 CLOB handles are connection-specific; compare their stored content instead.
                    if (value instanceof Clob clob) value = clob.getSubString(1, Math.toIntExact(clob.length()));
                    values.put(metadata.getColumnLabel(i), value);
                }
                return values;
            }));
        }
        return result;
    }

    private static void rejected(Runnable statement) {
        assertThrows(DataAccessException.class, statement::run);
    }

    private static boolean hasReason(Throwable failure, String reason) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause.getMessage() != null && cause.getMessage().contains(reason)) return true;
        }
        return false;
    }
}

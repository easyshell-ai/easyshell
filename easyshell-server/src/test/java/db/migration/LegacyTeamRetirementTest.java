package db.migration;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;

import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class LegacyTeamRetirementTest {
    @Test void unknownInlineH2ChatTriggerFailsBeforeAnyDdl() throws Exception {
        assertPreflightFailure("CREATE TRIGGER custom_chat BEFORE UPDATE ON ai_chat_session FOR EACH ROW AS "
                + "'org.h2.api.Trigger create() { return new org.h2.api.Trigger() { public void fire(java.sql.Connection c,Object[] o,Object[] n) { n[1]=o[1]; } }; }'",
                "custom_chat", "Unreviewed trigger");
    }

    @Test void knownNameWithChangedH2BodyFailsBeforeAnyDdl() throws Exception {
        assertPreflightFailure("CREATE TRIGGER trg_team_ai_chat_session BEFORE UPDATE ON ai_chat_session FOR EACH ROW AS "
                + "'org.h2.api.Trigger create() { return new org.h2.api.Trigger() { public void fire(java.sql.Connection c,Object[] o,Object[] n) {} }; }'",
                "trg_team_ai_chat_session", "definition changed");
    }

    @Test void unknownCheckOnRetiredColumnFailsBeforeAnyDdl() throws Exception {
        assertPreflightFailure("ALTER TABLE ai_chat_session ADD CONSTRAINT custom_mode CHECK(mode <> 'INVALID')",
                null, "Unexpected CHECK");
    }

    @Test void unknownInboundFkToRetiredColumnFailsBeforeAnyDdl() throws Exception {
        assertPreflightFailure("CREATE TABLE formal_resource(id INT PRIMARY KEY, legacy_id BIGINT, "
                + "CONSTRAINT custom_fk FOREIGN KEY(legacy_id) REFERENCES ai_chat_message(message_seq))",
                null, "Unexpected formal-resource FK");
    }

    @Test void unknownUniqueKeyOnRetiredColumnFailsBeforeAnyDdl() throws Exception {
        assertPreflightFailure("ALTER TABLE ai_chat_session ADD CONSTRAINT custom_mode_unique UNIQUE(mode)",
                null, "Unexpected unique key");
    }

    @Test void mysqlFrozenProductionDefinitionsMatchAndAlterationsFail() throws Exception {
        var statements = new java.util.ArrayList<String>();
        statements.addAll(V1_2_4_1__agent_team_immutable_guards.mysqlStatements());
        statements.addAll(V1_2_11_1__agent_team_bound_facts_guards.mysqlStatements());
        // V8's helpers are private in the frozen migration. Reflection is test-only;
        // V30 keeps its own fingerprints and does not execute old migration methods.
        for (String method : List.of("mysqlInsert", "mysqlUpdate")) {
            var render = V1_2_8_1__agent_team_consultation_guards.class.getDeclaredMethod(method, String.class);
            render.setAccessible(true);
            for (String table : List.of("ai_chat_session", "ai_chat_message"))
                statements.add(((String) render.invoke(null, table)).replace("__UTC_NOW__", "UTC_TIMESTAMP(6)"));
        }
        int matched = 0;
        var pattern = java.util.regex.Pattern.compile("CREATE TRIGGER (\\w+) BEFORE (\\w+) ON (ai_chat_\\w+) FOR EACH ROW (.*)", java.util.regex.Pattern.DOTALL);
        for (String statement : statements) {
            var m = pattern.matcher(statement);
            if (!m.matches()) continue;
            String name = m.group(1), event = m.group(2), table = m.group(3), body = m.group(4);
            assertTrue(V1_2_30__retire_legacy_team.matchesChatGuard(false,name,table,event,"BEFORE","ROW",body), name);
            assertTrue(V1_2_30__retire_legacy_team.matchesChatGuard(false,name,table,event,"before","row",
                    body.replace("NEW.", "new . ").replace("OLD.", "`OLD` . ")), name);
            assertFalse(V1_2_30__retire_legacy_team.matchesChatGuard(false,name,table,event,"AFTER","ROW",body));
            assertFalse(V1_2_30__retire_legacy_team.matchesChatGuard(false,name,table,"DELETE","BEFORE","ROW",body));
            assertFalse(V1_2_30__retire_legacy_team.matchesChatGuard(false,name,"task",event,"BEFORE","ROW",body));
            assertFalse(V1_2_30__retire_legacy_team.matchesChatGuard(false,name,table,event,"BEFORE","ROW",body+" DO 0;"));
            assertFalse(V1_2_30__retire_legacy_team.matchesChatGuard(false,name,table,event,"BEFORE","ROW",body.replace("'45000'", "'45001'")));
            matched++;
        }
        assertEquals(11,matched);
    }

    @Test void mysqlUnknownTriggerDependenciesAreDetectedWithoutMatchingPrefixes() {
        assertFalse(V1_2_30__retire_legacy_team.retiredDependency("ai_chat_session", "SET NEW.title=UPPER(NEW.title)"));
        assertFalse(V1_2_30__retire_legacy_team.retiredDependency("ai_chat_message", "SET NEW.content=NEW.content"));
        assertTrue(V1_2_30__retire_legacy_team.retiredDependency("ai_chat_session", "SET NEW.`runtime_mode`=OLD.`runtime_mode`"));
        assertTrue(V1_2_30__retire_legacy_team.retiredDependency("ai_chat_message", "SET NEW.`topic_id`=OLD.`topic_id`"));
        assertTrue(V1_2_30__retire_legacy_team.retiredDependency("task", "SELECT `mode` FROM `ai_chat_session`"));
        assertTrue(V1_2_30__retire_legacy_team.retiredDependency("task", "SELECT id FROM `ai_team_call`"));
        assertFalse(V1_2_30__retire_legacy_team.matchesChatGuard(false,"custom_chat","ai_chat_session","UPDATE","BEFORE","ROW","SET NEW.title=NEW.title"));
    }

    @Test void mysqlMetadataPreflightPreservesCustomTriggerAndRejectsRetiredDependencyWithoutDdl() throws Exception {
        var connection = mock(java.sql.Connection.class);
        var statement = mock(java.sql.PreparedStatement.class);
        var rows = mock(java.sql.ResultSet.class);
        when(connection.prepareStatement(anyString())).thenReturn(statement);
        when(statement.executeQuery()).thenReturn(rows);
        when(rows.next()).thenReturn(true,false);
        when(rows.getString(1)).thenReturn("custom_chat");
        when(rows.getString(2)).thenReturn("ai_chat_session");
        when(rows.getString(3)).thenReturn("UPDATE");
        when(rows.getString(4)).thenReturn("BEFORE");
        when(rows.getString(5)).thenReturn("ROW");
        when(rows.getString(6)).thenReturn("SET NEW.title=UPPER(NEW.title)");
        assertEquals(List.of(), V1_2_30__retire_legacy_team.preflightTriggers(connection,false,"easyshell"));
        when(rows.next()).thenReturn(true,false);
        when(rows.getString(6)).thenReturn("SET NEW.runtime_mode=OLD.runtime_mode");
        assertThrows(SQLException.class, () -> V1_2_30__retire_legacy_team.preflightTriggers(connection,false,"easyshell"));
        verify(connection,never()).createStatement();
        verify(statement,never()).execute();
    }

    private void assertPreflightFailure(String setup, String trigger, String expected) throws Exception {
        String url = "jdbc:h2:mem:retire-negative-" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE";
        try (var c = DriverManager.getConnection(url,"sa",""); var s = c.createStatement()) {
            // Minimal schema keeps these tests focused on preflight, with sentinel data
            // and a retired table that the old broad trigger/DDL loop would remove.
            s.execute("CREATE TABLE ai_chat_session(id VARCHAR(64) PRIMARY KEY, parent_session_id VARCHAR(64), mode VARCHAR(16), title VARCHAR(64))");
            s.execute("CREATE TABLE ai_chat_message(id BIGINT PRIMARY KEY,session_id VARCHAR(64),message_seq BIGINT, CONSTRAINT uk_team_message_seq UNIQUE(message_seq))");
            s.execute("CREATE TABLE ai_team_identity(id BIGINT PRIMARY KEY)");
            s.execute("INSERT INTO ai_chat_session(id,mode) VALUES('group','GROUP')");
            s.execute("INSERT INTO ai_chat_message VALUES(1,'group',1)");
            s.execute(setup);
            SQLException failure = assertThrows(SQLException.class, () -> V1_2_30__retire_legacy_team.retire(c));
            assertTrue(failure.getMessage().contains(expected), failure.getMessage());
            try (var r = s.executeQuery("SELECT mode FROM ai_chat_session WHERE id='group'")) {
                assertTrue(r.next()); assertEquals("GROUP",r.getString(1));
            }
            try (var r = s.executeQuery("SELECT message_seq FROM ai_chat_message")) { assertTrue(r.next()); assertEquals(1,r.getLong(1)); }
            try (var r = s.executeQuery("SELECT COUNT(*) FROM ai_team_identity")) { assertTrue(r.next()); }
            if (trigger != null) try (var p = c.prepareStatement("SELECT COUNT(*) FROM information_schema.triggers WHERE trigger_name=?")) {
                p.setString(1,trigger);
                try (var r = p.executeQuery()) { assertTrue(r.next()); assertTrue(r.getInt(1)>0); }
            }
        }
    }

    @Test void fullLegacyChainRetiresTeamWithoutChangingFormalRecordsOrHistory() throws Exception {
        assertFullLegacyChainRetirement(true);
    }

    @Test void uppercaseH2FullLegacyChainRetiresTeamWithoutChangingFormalRecordsOrHistory() throws Exception {
        assertFullLegacyChainRetirement(false);
    }

    private void assertFullLegacyChainRetirement(boolean lowercase) throws Exception {
        String url = "jdbc:h2:mem:retire-" + UUID.randomUUID() + ";MODE=MySQL;"
                + (lowercase ? "DATABASE_TO_LOWER=TRUE;" : "") + "DB_CLOSE_DELAY=-1";
        var old = Flyway.configure().dataSource(url,"sa","").locations("classpath:db/migration")
                .target("1.2.29").load();
        old.migrate();
        try (var c = DriverManager.getConnection(url,"sa",""); var s = c.createStatement()) {
            s.execute("INSERT INTO ai_chat_session(id,user_id,title,provider,message_count,summary_generated,created_at,updated_at) VALUES('root',1,'root','openai',1,FALSE,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)");
            s.execute("INSERT INTO ai_chat_session(id,user_id,title,provider,message_count,parent_session_id,summary_generated,created_at,updated_at) VALUES('child',1,'child','openai',0,'root',FALSE,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)");
            s.execute("INSERT INTO ai_chat_message(session_id,role,content,created_at,updated_at) VALUES('root','user','preserve',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)");
            s.execute("INSERT INTO ai_chat_session(id,user_id,title,provider,message_count,summary_generated,mode,created_at,updated_at) VALUES('group',1,'group','openai',0,FALSE,'GROUP',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)");
        }
        int history = old.info().applied().length;
        var current = Flyway.configure().dataSource(url,"sa","").locations("classpath:db/migration")
                .target("1.2.30").load();
        assertEquals(1,current.migrate().migrationsExecuted);
        assertEquals(history+1,current.info().applied().length);
        assertEquals(0,current.migrate().migrationsExecuted);
        try (var c = DriverManager.getConnection(url,"sa",""); var s = c.createStatement()) {
            try (var r = s.executeQuery("SELECT table_name FROM information_schema.tables WHERE table_schema=SCHEMA()")) {
                while(r.next()) assertFalse(r.getString(1).toLowerCase(java.util.Locale.ROOT).startsWith("ai_team_"));
            }
            for (var entry : V1_2_30__retire_legacy_team.COLUMNS.entrySet())
                try (var p = c.prepareStatement("SELECT column_name FROM information_schema.columns WHERE table_schema=SCHEMA() AND LOWER(table_name)=?")) {
                    p.setString(1,entry.getKey());
                    try (var r = p.executeQuery()) {
                        while (r.next()) assertFalse(entry.getValue().contains(r.getString(1).toLowerCase(java.util.Locale.ROOT)));
                    }
                }
            try (var r = s.executeQuery("SELECT id,parent_session_id FROM ai_chat_session ORDER BY id")) {
                assertTrue(r.next()); assertEquals("child",r.getString(1)); assertEquals("root",r.getString(2));
                assertTrue(r.next()); assertEquals("root",r.getString(1)); assertFalse(r.next());
            }
            try (var r = s.executeQuery("SELECT content FROM ai_chat_message")) {
                assertTrue(r.next()); assertEquals("preserve",r.getString(1)); assertFalse(r.next());
            }
            for(String table:java.util.List.of("task","job","audit_log","workflow_run","workflow_node_run",
                    "workflow_approval","dispatch_confirmation","job_send_attempt","resource_ai_agent"))
                try(var r=s.executeQuery("SELECT COUNT(*) FROM " + table)){assertTrue(r.next());}
        }
    }
}

package com.easyshell.server.ai.team;

import db.migration.V1_2_4_1__agent_team_immutable_guards;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import java.util.UUID;
import java.util.concurrent.*;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import static org.assertj.core.api.Assertions.*;

class AgentTeamMigrationTest {
    @Test void independentSequencesHoldSessionLockThroughCommit() throws Exception {
        var source = source();
        Flyway.configure().dataSource(source).target("1.2.4.1").load().migrate();
        var j = new JdbcTemplate(source);
        session(j,"sequence");
        var tx = new TransactionTemplate(new DataSourceTransactionManager(source));
        var locked = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var entered = new CountDownLatch(1);
        var pool = Executors.newFixedThreadPool(2);
        try {
            var first = pool.submit(() -> tx.execute(status -> {
                j.queryForObject("SELECT last_message_seq FROM ai_chat_session WHERE id='sequence' FOR UPDATE",Long.class);
                j.update("UPDATE ai_chat_session SET last_message_seq=last_message_seq+1,last_event_seq=last_event_seq+2 WHERE id='sequence'");
                locked.countDown();
                try { if (!release.await(10,TimeUnit.SECONDS)) throw new IllegalStateException("test timeout"); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new IllegalStateException(e); }
                return null;
            }));
            assertThat(locked.await(10,TimeUnit.SECONDS)).isTrue();
            var second = pool.submit(() -> tx.execute(status -> {
                entered.countDown();
                long seq = j.queryForObject("SELECT last_message_seq FROM ai_chat_session WHERE id='sequence' FOR UPDATE",Long.class);
                j.update("UPDATE ai_chat_session SET last_message_seq=last_message_seq+1,last_event_seq=last_event_seq+1 WHERE id='sequence'");
                return seq;
            }));
            assertThat(entered.await(10,TimeUnit.SECONDS)).isTrue();
            assertThatThrownBy(() -> second.get(100,TimeUnit.MILLISECONDS)).isInstanceOf(TimeoutException.class);
            release.countDown();
            first.get(10,TimeUnit.SECONDS);
            assertThat(second.get(10,TimeUnit.SECONDS)).isEqualTo(1L);
            assertThat(j.queryForObject("SELECT last_message_seq FROM ai_chat_session WHERE id='sequence'",Long.class)).isEqualTo(2L);
            assertThat(j.queryForObject("SELECT last_event_seq FROM ai_chat_session WHERE id='sequence'",Long.class)).isEqualTo(3L);
        } finally { release.countDown(); pool.shutdownNow(); }
    }
    @Test void classpathJavaMigrationPreservesLegacyOrphansAndInstallsRealGuards() {
        var source = source();
        Flyway.configure().dataSource(source).target("1.2.3").load().migrate();
        var j = new JdbcTemplate(source);
        session(j, "legacy");
        j.update("INSERT INTO ai_chat_message(session_id,role,content) VALUES('legacy','assistant','old')");
        j.update("INSERT INTO ai_chat_message(session_id,role,content) VALUES('orphan','tool','old tool')");
        var flyway = Flyway.configure().dataSource(source).target("1.2.4.1").load();
        assertThat(flyway.migrate().migrationsExecuted).isEqualTo(2);
        assertThat(flyway.info().current().getVersion().toString()).isEqualTo("1.2.4.1");
        assertThat(j.queryForObject("SELECT resource_agent_id FROM ai_chat_session WHERE id='legacy'", String.class)).isNull();
        assertThat(j.queryForObject("SELECT count(*) FROM ai_chat_message WHERE provenance_type IS NULL AND sender_kind IS NULL AND message_seq IS NULL", Integer.class)).isEqualTo(2);
        assertThatThrownBy(() -> j.update("UPDATE ai_chat_session SET resource_agent_id='anything' WHERE id='legacy'")).isInstanceOf(Exception.class);
        assertThatThrownBy(() -> j.update("UPDATE ai_chat_message SET sender_user_id=1 WHERE session_id='legacy'")).isInstanceOf(Exception.class);
        j.update("UPDATE ai_chat_message SET process_data='compatible old writer' WHERE session_id='legacy'");
        assertThat(flyway.migrate().migrationsExecuted).isZero();
    }

    @Test void sameSessionCompositeRelationsNullMatrixUniqueAndRestrictAreReal() {
        var source = source();
        Flyway.configure().dataSource(source).target("1.2.4.1").load().migrate();
        var j = new JdbcTemplate(source);
        session(j, "a"); session(j, "b");
        j.update("INSERT INTO ai_team_identity(id,kind,registration_key,state,display_name,created_at) VALUES('identity','PROFESSIONAL','controlled:identity','ACTIVE','Coordinator',CURRENT_TIMESTAMP)");
        participant(j,"pa","a"); participant(j,"pb","b");
        topic(j,"ta","a","pa"); topic(j,"tb","b","pb");
        assertThatThrownBy(() -> topic(j,"bad","a","pb")).isInstanceOf(Exception.class);
        assertThatThrownBy(() -> participant(j,"duplicate","a")).isInstanceOf(Exception.class);
        reception(j,"ra","a",1L,"digest");
        assertThatThrownBy(() -> reception(j,"duplicate-r","a",1L,"digest")).isInstanceOf(Exception.class);
        assertThatThrownBy(() -> j.update("UPDATE ai_team_reception_operation SET status='APPLIED' WHERE id='ra'")).isInstanceOf(Exception.class);
        assertThatThrownBy(() -> message(j,"a","tb","ra",1L,1L)).isInstanceOf(Exception.class);
        assertThatThrownBy(() -> message(j,"a","ta","ra",2L,1L)).isInstanceOf(Exception.class);
        message(j,"a","ta","ra",1L,1L);
        long id = j.queryForObject("SELECT id FROM ai_chat_message WHERE session_id='a'", Long.class);
        assertThatThrownBy(() -> message(j,"a","ta","ra",1L,1L)).isInstanceOf(Exception.class);
        assertThatThrownBy(() -> j.update("UPDATE ai_chat_message SET content='rewritten' WHERE id=?",id)).isInstanceOf(Exception.class);
        assertThatThrownBy(() -> j.update("INSERT INTO ai_team_message_mention VALUES('a',?,'pb','ADDRESS',0)",id)).isInstanceOf(Exception.class);
        j.update("INSERT INTO ai_team_message_mention VALUES('a',?,'pa','ADDRESS',0)",id);
        assertThatThrownBy(() -> j.update("DELETE FROM ai_chat_message WHERE id=?",id)).isInstanceOf(Exception.class);
        assertThatThrownBy(() -> j.update("DELETE FROM ai_team_participant WHERE id='pa'")).isInstanceOf(Exception.class);
        assertThatThrownBy(() -> j.update("DELETE FROM ai_chat_session WHERE id='a'")).isInstanceOf(Exception.class);
        assertThatThrownBy(() -> j.update("UPDATE ai_team_participant SET agent_identity_id=NULL WHERE id='pa'")).isInstanceOf(Exception.class);
        j.update("UPDATE ai_team_participant SET state='LEFT',left_at=CURRENT_TIMESTAMP WHERE id='pa'");
        participant(j,"rejoined","a");
        assertThat(j.queryForObject("SELECT count(*) FROM ai_team_participant WHERE session_id='a'",Integer.class)).isEqualTo(2);
    }

    @Test void managedSessionsCannotAcceptLegacyWritesOrFabricatedAgentRuns() {
        var source = source();
        Flyway.configure().dataSource(source).target("1.2.4.1").load().migrate();
        var j = new JdbcTemplate(source);
        session(j,"managed");
        j.update("INSERT INTO ai_team_identity(id,kind,registration_key,state,display_name,created_at) VALUES('identity','PROFESSIONAL','controlled:null-matrix','ACTIVE','Coordinator',CURRENT_TIMESTAMP)");
        participant(j,"coordinator","managed");
        j.update("UPDATE ai_chat_session SET coordinator_participant_id='coordinator' WHERE id='managed'");
        assertThatThrownBy(() -> j.update("UPDATE ai_chat_session SET team_enabled_at=CURRENT_TIMESTAMP WHERE id='managed'")).isInstanceOf(Exception.class);
        j.update("UPDATE ai_chat_session SET team_schema_version=1 WHERE id='managed'");
        assertThatThrownBy(() -> j.update("INSERT INTO ai_chat_message(session_id,role,content) VALUES('managed','assistant','anonymous')")).isInstanceOf(Exception.class);
        assertThatThrownBy(() -> j.update("INSERT INTO ai_chat_message(session_id,role,content,provenance_type) VALUES('managed','assistant','fake','AGENT_RUN')")).isInstanceOf(Exception.class);
        assertThatThrownBy(() -> j.update("INSERT INTO ai_chat_message(session_id,role,content,provenance_type) VALUES('managed','assistant','fake','LEGACY_UNATTRIBUTED')")).isInstanceOf(Exception.class);
    }

    @Test void eventEnvelopeIsImmutableButPublishingMetadataCanAdvance() {
        var source = source();
        Flyway.configure().dataSource(source).target("1.2.4.1").load().migrate();
        var j = new JdbcTemplate(source);
        session(j,"events");
        j.update("INSERT INTO ai_team_event(id,session_id,seq,schema_version,type,actor_kind,actor_producer,payload_json,occurred_at) VALUES('event','events',1,1,'reception.changed','SYSTEM','SESSION_SERVICE','{}',CURRENT_TIMESTAMP)");
        j.update("UPDATE ai_team_event SET published_at=CURRENT_TIMESTAMP,publish_attempts=publish_attempts+1 WHERE id='event'");
        assertThatThrownBy(() -> j.update("UPDATE ai_team_event SET payload_json='rewritten' WHERE id='event'")).isInstanceOf(Exception.class);
        assertThatThrownBy(() -> j.update("UPDATE ai_team_event SET actor_producer='ORCHESTRATOR' WHERE id='event'")).isInstanceOf(Exception.class);
        assertThatThrownBy(() -> j.update("INSERT INTO ai_team_event(id,session_id,seq,schema_version,type,actor_kind,payload_json,occurred_at) VALUES('null-producer','events',2,1,'reception.changed','SYSTEM','{}',CURRENT_TIMESTAMP)")).isInstanceOf(Exception.class);
        assertThat(j.queryForObject("SELECT publish_attempts FROM ai_team_event WHERE id='event'",Integer.class)).isOne();
    }

    @Test void mysqlStatementsUseNullSafeComparisonsAndNativeSignal() {
        var statements = V1_2_4_1__agent_team_immutable_guards.mysqlStatements();
        assertThat(statements).hasSize(9);
        assertThat(statements).allMatch(s -> s.startsWith("CREATE TRIGGER ") && s.contains("SIGNAL SQLSTATE '45000'"));
        assertThat(statements).anyMatch(s -> s.contains("CAST(OLD.resource_agent_id AS BINARY) <=> CAST(NEW.resource_agent_id AS BINARY)"));
        assertThat(statements).noneMatch(s -> s.contains("FOR UPDATE"));
        assertThat(statements).noneMatch(s -> s.contains("org.h2"));
        // Static dialect contract only. Native syntax/execution requires the guarded MySQL suite.
    }

    @Test void legacyUpdatesAndInsertsRespectTeamAndArchiveFences() {
        var source = source();
        Flyway.configure().dataSource(source).target("1.2.4.1").load().migrate();
        var j = new JdbcTemplate(source);
        for (String marker : java.util.List.of("mode='GROUP'", "team_schema_version=1", "archived_at=CURRENT_TIMESTAMP")) {
            String id = UUID.randomUUID().toString();
            session(j,id);
            j.update("INSERT INTO ai_chat_message(session_id,role,content) VALUES(?,'assistant','legacy')",id);
            j.update("UPDATE ai_chat_session SET " + marker + " WHERE id=?",id);
            String reason = marker.startsWith("archived_at") ? "SESSION_ARCHIVED" : "TEAM_PROVENANCE_REQUIRED";
            assertThatThrownBy(() -> j.update("UPDATE ai_chat_message SET process_data='late callback' WHERE session_id=?",id))
                    .hasStackTraceContaining(reason);
            assertThatThrownBy(() -> j.update("INSERT INTO ai_chat_message(session_id,role,content) VALUES(?,'assistant','late insert')",id))
                    .hasStackTraceContaining(reason);
        }
    }

    @Test void createSessionKeysAreAccountWideWhileSendKeysRemainSessionScoped() {
        var source = source();
        Flyway.configure().dataSource(source).target("1.2.4.1").load().migrate();
        var j = new JdbcTemplate(source);
        session(j,"first"); session(j,"second");
        reception(j,"create-first","first",1L,"create-key");
        // Reuse synthetic digest/deadlines while assigning a new CREATE_SESSION identity.
        j.update("INSERT INTO ai_team_reception_operation(id,session_id,requester_user_id,operation_type,idempotency_key_digest,lookup_digest_version,request_digest,request_digest_version,status,created_at,updated_at,idempotency_expires_at,apply_deadline_at) SELECT 'create-real',session_id,requester_user_id,'CREATE_SESSION',idempotency_key_digest,lookup_digest_version,request_digest,request_digest_version,status,created_at,updated_at,idempotency_expires_at,apply_deadline_at FROM ai_team_reception_operation WHERE id='create-first'");
        assertThatThrownBy(() -> j.update("INSERT INTO ai_team_reception_operation(id,session_id,requester_user_id,operation_type,idempotency_key_digest,lookup_digest_version,request_digest,request_digest_version,status,created_at,updated_at,idempotency_expires_at,apply_deadline_at) SELECT 'duplicate-create','second',requester_user_id,operation_type,idempotency_key_digest,lookup_digest_version,request_digest,request_digest_version,status,created_at,updated_at,idempotency_expires_at,apply_deadline_at FROM ai_team_reception_operation WHERE id='create-real'"))
                .isInstanceOf(Exception.class);
        reception(j,"send-second","second",1L,"create-key");
        assertThat(j.queryForObject("SELECT count(*) FROM ai_team_reception_operation WHERE operation_type='SEND_MESSAGE'",Integer.class)).isEqualTo(2);
    }

    @Test void checkConstraintsDoNotReferenceAutoIncrementMessageId() throws Exception {
        try (var stream = getClass().getResourceAsStream("/db/migration/V1_2_4__agent_team_foundation.sql")) {
            assertThat(stream).isNotNull();
            String sql = new String(stream.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            String messageCheck = sql.substring(sql.indexOf("ADD CONSTRAINT ck_team_message CHECK"), sql.indexOf("CREATE TABLE ai_team_message_mention"));
            assertThat(messageCheck).doesNotContain("legacy_message_id=id");
        }
    }

    private static DriverManagerDataSource source() {
        return new DriverManagerDataSource("jdbc:h2:mem:team_"+UUID.randomUUID()+";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1","sa","");
    }
    private static void session(JdbcTemplate j,String id) {
        j.update("INSERT INTO ai_chat_session(id,user_id,title,message_count) VALUES(?,1,'history',0)",id);
    }
    private static void participant(JdbcTemplate j,String id,String session) {
        j.update("INSERT INTO ai_team_participant(id,session_id,kind,agent_identity_id,agent_identity_kind,role,state,display_name_snapshot,joined_at) VALUES(?,?,'AGENT','identity','PROFESSIONAL','COORDINATOR','ACTIVE','Coordinator',CURRENT_TIMESTAMP)",id,session);
    }
    private static void topic(JdbcTemplate j,String id,String session,String participant) {
        j.update("INSERT INTO ai_team_topic(id,session_id,title,coordinator_participant_id,state,created_at,updated_at) VALUES(?,?,'topic',?,'OPEN',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)",id,session,participant);
    }
    private static void reception(JdbcTemplate j,String id,String session,long user,String digest) {
        j.update("INSERT INTO ai_team_reception_operation(id,session_id,requester_user_id,operation_type,idempotency_key_digest,lookup_digest_version,request_digest,request_digest_version,status,created_at,updated_at,idempotency_expires_at,apply_deadline_at) VALUES(?,?,?,'SEND_MESSAGE',?,1,'request',1,'ACCEPTED',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)",id,session,user,digest);
    }
    private static void message(JdbcTemplate j,String session,String topic,String reception,long user,long seq) {
        j.update("INSERT INTO ai_chat_message(session_id,role,content,message_seq,topic_id,kind,payload_schema_version,sender_kind,sender_user_id,provenance_type,reception_operation_id) VALUES(?,'user','hello',?,?,'TEXT',1,'USER',?,'USER_SUBMISSION',?)",session,seq,topic,user,reception);
    }
}

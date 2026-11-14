package com.easyshell.server.workflow;

import com.easyshell.server.ai.model.entity.AiChatSession;
import com.easyshell.server.ai.resource.ResourceAgent;
import com.easyshell.server.ai.model.entity.AiChatMessage;
import com.easyshell.server.ai.team.entity.AiTeamParticipant;
import com.easyshell.server.ai.team.entity.AiTeamReceptionOperation;
import com.easyshell.server.config.WorkflowSchemaConsistencyChecker;
import jakarta.persistence.EntityManagerFactory;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.domain.EntityScan;
import org.springframework.boot.autoconfigure.flyway.FlywayAutoConfiguration;
import org.springframework.boot.autoconfigure.orm.jpa.HibernateJpaAutoConfiguration;
import org.springframework.boot.autoconfigure.transaction.TransactionAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.orm.jpa.EntityManagerFactoryUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Real Flyway followed by Hibernate create/drop: no domain services or external infrastructure. */
class ResourceSchemaWiringTest {
    @Configuration(proxyBeanMethods = false)
    @EntityScan(basePackageClasses = {ResourceAgent.class, AiChatSession.class, AiTeamParticipant.class,
            com.easyshell.server.ai.team.credential.AiTeamCredentialMetadata.class})
    static class Entities { }

    @Test
    void hibernateInitializationAndShutdownPreserveResourceTablesAndMigrationConstraints() {
        var source = new DriverManagerDataSource("jdbc:h2:mem:resource_schema_" + UUID.randomUUID()
                + ";MODE=MySQL;DB_CLOSE_DELAY=-1;DB_CLOSE_ON_EXIT=FALSE", "sa", "");
        var jdbc = new JdbcTemplate(source);
        Flyway.configure().dataSource(source).target("1.2.3").load().migrate();
        insertIdentity(jdbc, "retained", "HOST", "host", 1);
        jdbc.update("INSERT INTO ai_chat_session(id,user_id,title,message_count,resource_agent_id) "
                + "VALUES('historical',1,'historical',0,'retained')");
        jdbc.update("INSERT INTO ai_chat_message(session_id,role,content,tool_call_id) "
                + "VALUES('historical','user','old user content',NULL),"
                + "('missing-old-session','tool','orphan tool content','legacy-call')");
        Flyway.configure().dataSource(source).load().migrate();

        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(FlywayAutoConfiguration.class,
                        HibernateJpaAutoConfiguration.class, TransactionAutoConfiguration.class))
                .withUserConfiguration(Entities.class)
                .withBean(DataSource.class, () -> source)
                // Do not inherit machine configuration, credentials or external service settings.
                .withInitializer(context -> {
                    context.getEnvironment().getPropertySources().remove("systemEnvironment");
                    context.getEnvironment().getPropertySources().remove("systemProperties");
                })
                .withPropertyValues(
                        "spring.jpa.hibernate.ddl-auto=create-drop",
                        "spring.jpa.properties.hibernate.hbm2ddl.halt_on_error=true",
                        "spring.jpa.properties.hibernate.hbm2ddl.schema_filter_provider="
                                + "com.easyshell.server.config.WorkflowSchemaFilterProvider",
                        "spring.flyway.locations=classpath:db/migration",
                        "spring.jpa.show-sql=false")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    var factory = context.getBean(EntityManagerFactory.class);
                    assertThat(factory.isOpen()).isTrue();
                    assertThat(new WorkflowSchemaConsistencyChecker(source, true).verify()).isEmpty();
                    assertCredentialMetadataConstraints(jdbc);
                    assertThat(jdbc.queryForObject("SELECT resource_agent_id FROM ai_chat_session "
                            + "WHERE id='historical'", String.class)).isEqualTo("retained");
                    assertLegacyMessages(jdbc);

                    var tx = new TransactionTemplate(context.getBean(PlatformTransactionManager.class));
                    tx.executeWithoutResult(status -> {
                        var entityManager = EntityManagerFactoryUtils.getTransactionalEntityManager(factory);
                        assertThat(entityManager).isNotNull();
                        assertThat(entityManager.find(ResourceAgent.class, "retained").getResourceGeneration()).isEqualTo(1);
                        var session = new AiChatSession();
                        session.setId("jpa-session");
                        session.setUserId(1L);
                        session.setTitle("persisted after Hibernate initialization");
                        entityManager.persist(session);
                        entityManager.flush();
                        entityManager.clear();
                        assertThat(entityManager.find(AiChatSession.class, session.getId()).getResourceAgentId())
                                .isNull();
                        var message = entityManager.createQuery("select m from AiChatMessage m where m.sessionId = :session",
                                        AiChatMessage.class).setParameter("session", "missing-old-session").getSingleResult();
                        assertThat(message.getSenderUserId()).isNull();
                        assertThat(message.getProvenanceType()).isNull();
                        assertThat(message.getToolCallId()).isEqualTo("legacy-call");
                        var metadata = entityManager.find(
                                com.easyshell.server.ai.team.credential.AiTeamCredentialMetadata.class, "ai.openai.api-key");
                        assertThat(metadata).isNotNull();
                        assertThat(java.util.UUID.fromString(metadata.getCredentialRef()).toString())
                                .isEqualTo(metadata.getCredentialRef());
                        assertThat(metadata.getCredentialVersion()).isNull();
                    });
                    tx.executeWithoutResult(status -> {
                        var entityManager = EntityManagerFactoryUtils.getTransactionalEntityManager(factory);
                        var reception = new AiTeamReceptionOperation();
                        reception.setId("create-operation");
                        reception.setSessionId("historical");
                        reception.setRequesterUserId(2L);
                        reception.setOperationType(com.easyshell.server.ai.team.entity.TeamTypes.OperationType.CREATE_SESSION);
                        reception.setIdempotencyKeyDigest("a".repeat(64));
                        reception.setLookupDigestVersion(1);
                        reception.setRequestDigest("b".repeat(64));
                        reception.setRequestDigestVersion(1);
                        reception.setStatus(com.easyshell.server.ai.team.entity.TeamTypes.ReceptionStatus.ACCEPTED);
                        var now = java.time.LocalDateTime.now();
                        reception.setCreatedAt(now);
                        reception.setUpdatedAt(now);
                        reception.setIdempotencyExpiresAt(now.plusHours(1));
                        reception.setApplyDeadlineAt(now.plusMinutes(1));
                        entityManager.persist(reception);
                        entityManager.flush();
                        entityManager.clear();
                        var reloaded = entityManager.find(AiTeamReceptionOperation.class, "create-operation");
                        assertThat(reloaded.getCreateRequesterUserId()).isEqualTo(2L);
                        assertThat(reloaded.getCreateIdempotencyKeyDigest()).isEqualTo("a".repeat(64));
                        assertThatThrownBy(() -> insertReception(jdbc, "duplicate-create", "jpa-session", "CREATE_SESSION"))
                                .isInstanceOf(DataIntegrityViolationException.class);
                        insertReception(jdbc, "send-one", "historical", "SEND_MESSAGE");
                        insertReception(jdbc, "send-two", "jpa-session", "SEND_MESSAGE");
                        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ai_team_reception_operation "
                                + "WHERE operation_type='SEND_MESSAGE' AND create_requester_user_id IS NULL "
                                + "AND create_idempotency_key_digest IS NULL", Integer.class)).isEqualTo(2);
                        assertThatThrownBy(() -> insertReception(jdbc, "duplicate-send", "historical", "SEND_MESSAGE"))
                                .isInstanceOf(DataIntegrityViolationException.class);
                        status.setRollbackOnly();
                    });
                    tx.executeWithoutResult(status -> {
                        assertLedgerMappingAndConstraints(jdbc, factory);
                        status.setRollbackOnly();
                    });
                    tx.executeWithoutResult(status -> {
                        var entityManager = EntityManagerFactoryUtils.getTransactionalEntityManager(factory);
                        var participant = new AiTeamParticipant();
                        participant.setId("generated-user");
                        participant.setSessionId("historical");
                        participant.setKind(com.easyshell.server.ai.team.entity.TeamTypes.ParticipantKind.USER);
                        participant.setUserId(2L);
                        participant.setRole(com.easyshell.server.ai.team.entity.TeamTypes.ParticipantRole.USER);
                        participant.setState(com.easyshell.server.ai.team.entity.TeamTypes.ParticipantState.ACTIVE);
                        participant.setDisplayNameSnapshot("second user");
                        participant.setJoinedAt(java.time.LocalDateTime.now());
                        entityManager.persist(participant);
                        entityManager.flush();
                        entityManager.clear();
                        var reloaded = entityManager.find(AiTeamParticipant.class, "generated-user");
                        assertThat(reloaded.getActiveUserId()).isEqualTo(2L);
                        assertThat(reloaded.getActiveAgentIdentityId()).isNull();
                        status.setRollbackOnly();
                    });
                    assertConstraints(jdbc);
                    assertTeamConstraints(jdbc);
                    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM information_schema.indexes "
                            + "WHERE UPPER(table_name)='AI_CHAT_SESSION' "
                            + "AND UPPER(index_name)='IDX_AI_CHAT_SESSION_RESOURCE'", Integer.class)).isOne();
                });

        // create-drop must not delete either permanent table, including at context shutdown.
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM resource_ai_agent", Integer.class)).isOne();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ai_chat_session", Integer.class)).isEqualTo(2);
        assertConstraints(jdbc);
        assertLegacyMessages(jdbc);
        assertTeamConstraints(jdbc);
        assertThat(jdbc.queryForObject("SELECT credential_version FROM ai_team_credential_metadata "
                + "WHERE config_key='ai.openai.api-key'", String.class)).isNull();
        assertThatThrownBy(() -> jdbc.update("DELETE FROM ai_team_credential_metadata"))
                .isInstanceOf(DataAccessException.class).hasMessageContaining("CREDENTIAL_METADATA_RETAINED");
        assertCredentialMetadataConstraints(jdbc);
    }

    private static void assertCredentialMetadataConstraints(JdbcTemplate jdbc) {
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ai_team_credential_metadata", Integer.class)).isOne();
        assertThat(jdbc.queryForList("SELECT column_name FROM information_schema.columns "
                + "WHERE UPPER(table_name)='AI_TEAM_CREDENTIAL_METADATA' ORDER BY ordinal_position", String.class))
                .map(String::toLowerCase).containsExactly("config_key", "credential_ref", "credential_version");
        for (String invalid : new String[]{"AI.openai.api-key", "ai.openai.api-key ", "ai.anthropic.api-key"}) {
            assertThatThrownBy(() -> jdbc.update("INSERT INTO ai_team_credential_metadata(config_key,credential_ref) VALUES(?,?)",
                    invalid, java.util.UUID.randomUUID().toString())).isInstanceOf(DataIntegrityViolationException.class);
        }
        assertThatThrownBy(() -> jdbc.update("UPDATE ai_team_credential_metadata SET credential_ref=?",
                java.util.UUID.randomUUID().toString()))
                .isInstanceOf(DataAccessException.class).hasMessageContaining("CREDENTIAL_METADATA_IMMUTABLE");
        for (String invalid : new String[]{"not-a-uuid", "ABCDEFAB-1234-1234-1234-ABCDEFABCDEF",
                "abcdefab-1234-1234-1234-abcdefabcdef ", "abcdefab-1234-1234-1234-abcdefabcdeg"}) {
            assertThatThrownBy(() -> jdbc.update("UPDATE ai_team_credential_metadata SET credential_version=?", invalid))
                    .isInstanceOf(DataIntegrityViolationException.class);
        }
        String reference = jdbc.queryForObject("SELECT credential_ref FROM ai_team_credential_metadata", String.class);
        String version = java.util.UUID.randomUUID().toString();
        try {
            jdbc.update("UPDATE ai_team_credential_metadata SET credential_version=?", version);
            assertThat(jdbc.queryForObject("SELECT credential_version FROM ai_team_credential_metadata", String.class))
                    .isEqualTo(version);
            assertThat(jdbc.queryForObject("SELECT credential_ref FROM ai_team_credential_metadata", String.class))
                    .isEqualTo(reference);
        } finally {
            jdbc.update("UPDATE ai_team_credential_metadata SET credential_version=NULL");
        }
    }

    private static void assertLegacyMessages(JdbcTemplate jdbc) {
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ai_chat_message", Integer.class)).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ai_chat_message WHERE sender_kind IS NULL "
                + "AND sender_user_id IS NULL AND sender_participant_id IS NULL AND sender_agent_identity_id IS NULL "
                + "AND sender_producer IS NULL AND sender_display_name_snapshot IS NULL AND provenance_type IS NULL "
                + "AND message_seq IS NULL AND topic_id IS NULL", Integer.class)).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT content FROM ai_chat_message WHERE session_id='missing-old-session'",
                String.class)).isEqualTo("orphan tool content");
    }

    private static void assertTeamConstraints(JdbcTemplate jdbc) {
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM information_schema.table_constraints "
                + "WHERE UPPER(table_name)='AI_TEAM_PARTICIPANT' "
                + "AND UPPER(constraint_name)='FK_TEAM_PARTICIPANT_SESSION' "
                + "AND constraint_type='FOREIGN KEY'", Integer.class)).isOne();
        assertThatThrownBy(() -> jdbc.update("INSERT INTO ai_team_participant(id,session_id,kind,user_id,role,state,"
                + "display_name_snapshot,joined_at) VALUES('invalid','missing','USER',1,'USER','ACTIVE','user',CURRENT_TIMESTAMP)"))
                .isInstanceOf(DataAccessException.class).hasMessageContaining("B4_RELATION");
        assertThatThrownBy(() -> jdbc.update("INSERT INTO ai_team_identity(id,kind,registration_key,state,display_name,created_at) "
                + "VALUES('invalid','RESOURCE','invalid','ACTIVE','invalid',CURRENT_TIMESTAMP)"))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbc.update("INSERT INTO ai_chat_message(session_id,role,content,sender_user_id) "
                + "VALUES('historical','user','forged author',1)"))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbc.update("UPDATE ai_chat_session SET resource_agent_id=NULL WHERE id='historical'"))
                .isInstanceOf(DataAccessException.class).hasMessageContaining("TEAM_IMMUTABLE");
        assertThatThrownBy(() -> jdbc.update("UPDATE ai_chat_message SET sender_user_id=1 WHERE session_id='missing-old-session'"))
                .isInstanceOf(DataAccessException.class).hasMessageContaining("TEAM_IMMUTABLE");
        for (String table : new String[]{"ai_team_identity", "ai_team_participant", "ai_team_topic",
                "ai_team_reception_operation", "ai_team_event", "ai_team_message_mention",
                "ai_team_work_item", "ai_team_run", "ai_team_call", "ai_team_model_input"}) {
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Integer.class)).isZero();
        }
    }

    private static void assertConstraints(JdbcTemplate jdbc) {
        assertThatThrownBy(() -> insertIdentity(jdbc, "duplicate", "HOST", "host", 1))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> insertIdentity(jdbc, "bad-host", "HOST", "other", 0))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> insertIdentity(jdbc, "bad-cluster", "CLUSTER", "7", 1))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> insertIdentity(jdbc, "bad-type", "OTHER", "7", 0))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbc.update("INSERT INTO ai_chat_session(id,user_id,title,message_count,resource_agent_id) "
                + "VALUES('dangling',1,'dangling',0,'missing')"))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbc.update("DELETE FROM resource_ai_agent WHERE id='retained'"))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbc.update("UPDATE resource_ai_agent SET id='renamed' WHERE id='retained'"))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    private static void insertIdentity(JdbcTemplate jdbc, String id, String type, String resourceId, long generation) {
        jdbc.update("INSERT INTO resource_ai_agent(id,resource_type,resource_id,resource_generation,"
                        + "display_name,template_key,archived,created_at) VALUES(?,?,?,?,?,?,false,CURRENT_TIMESTAMP)",
                id, type, resourceId, generation, "schema-test", "resource-host");
    }

    private static void insertReception(JdbcTemplate jdbc, String id, String session, String operation) {
        jdbc.update("INSERT INTO ai_team_reception_operation(id,session_id,requester_user_id,operation_type,"
                + "idempotency_key_digest,lookup_digest_version,request_digest,request_digest_version,status,"
                + "created_at,updated_at,idempotency_expires_at,apply_deadline_at) "
                + "VALUES(?,?,2,?,?,1,?,1,'ACCEPTED',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,"
                + "CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)", id, session, operation, "a".repeat(64), "b".repeat(64));
    }

    private static void assertLedgerMappingAndConstraints(JdbcTemplate jdbc, EntityManagerFactory factory) {
        var entityManager = EntityManagerFactoryUtils.getTransactionalEntityManager(factory);
        long eventSeq = 1;
        for (String type : new String[]{"work_item.changed", "run.changed", "call.changed"}) {
            var event = new com.easyshell.server.ai.team.entity.AiTeamEvent();
            event.setId("ledger-" + type);
            event.setSessionId("historical");
            event.setSeq(eventSeq++);
            event.setSchemaVersion(1);
            event.setType(type);
            event.setActorKind(com.easyshell.server.ai.team.entity.TeamTypes.ActorKind.SYSTEM);
            event.setActorProducer(com.easyshell.server.ai.team.entity.TeamTypes.Producer.ORCHESTRATOR);
            event.setPayloadJson("{}");
            event.setOccurredAt(java.time.LocalDateTime.now());
            entityManager.persist(event);
            entityManager.flush();
            entityManager.clear();
            assertThat(entityManager.find(com.easyshell.server.ai.team.entity.AiTeamEvent.class, event.getId()).getType())
                    .isEqualTo(type);
        }
        assertThatThrownBy(() -> jdbc.update("INSERT INTO ai_team_event(id,session_id,seq,schema_version,type,actor_kind,"
                + "actor_producer,payload_json,occurred_at) VALUES('bad-event-type','historical',4,1,'ledger.unreviewed',"
                + "'SYSTEM','ORCHESTRATOR','{}',CURRENT_TIMESTAMP)"))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbc.update("INSERT INTO ai_team_event(id,session_id,seq,schema_version,type,actor_kind,"
                + "actor_user_id,actor_producer,payload_json,occurred_at) VALUES('bad-event-actor','historical',4,1,'call.changed',"
                + "'SYSTEM',1,'ORCHESTRATOR','{}',CURRENT_TIMESTAMP)"))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbc.update("UPDATE ai_team_event SET type='run.changed' WHERE id='ledger-call.changed'"))
                .isInstanceOf(DataAccessException.class).hasMessageContaining("TEAM_IMMUTABLE");
        jdbc.update("INSERT INTO ai_team_identity(id,kind,registration_key,state,display_name,created_at) "
                + "VALUES('ledger-identity','PROFESSIONAL','ledger-identity','ACTIVE','expert',CURRENT_TIMESTAMP)");
        jdbc.update("INSERT INTO ai_team_participant(id,session_id,kind,agent_identity_id,agent_identity_kind,role,state,display_name_snapshot,joined_at) "
                + "VALUES('ledger-agent','jpa-session','AGENT','ledger-identity','PROFESSIONAL','COORDINATOR','ACTIVE','expert',CURRENT_TIMESTAMP)");
        jdbc.update("INSERT INTO ai_team_topic(id,session_id,title,coordinator_participant_id,state,created_at,updated_at) "
                + "VALUES('ledger-topic','jpa-session','ledger','ledger-agent','OPEN',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)");
        jdbc.update("INSERT INTO ai_team_work_item(id,session_id,topic_id,root_work_item_id,recipient_participant_id,"
                + "coordinator_participant_id,execution_owner_id,initiator_user_id,state,scope_snapshot_id,scope_schema_version,"
                + "scope_digest,scope_captured_at,scope_snapshot_json,budget_json,max_model_calls,max_tokens,max_calls,"
                + "deadline_at,created_at,updated_at) VALUES('ledger-work','jpa-session','ledger-topic','ledger-work',"
                + "'ledger-agent','ledger-agent','ledger-agent',2,'QUEUED','ledger-scope',1,?,CURRENT_TIMESTAMP,'{}','{}',"
                + "1,10,1,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)", "c".repeat(64));
        jdbc.update("INSERT INTO ai_team_run(id,session_id,topic_id,work_item_id,attempt,state,created_at) "
                + "VALUES('ledger-run','jpa-session','ledger-topic','ledger-work',1,'QUEUED',CURRENT_TIMESTAMP)");
        jdbc.update("UPDATE ai_chat_session SET coordinator_participant_id='ledger-agent',team_schema_version=1,"
                + "team_enabled_at=CURRENT_TIMESTAMP,last_message_seq=1 WHERE id='jpa-session'");
        insertReception(jdbc, "input-reception", "jpa-session", "SEND_MESSAGE");
        jdbc.update("INSERT INTO ai_chat_message(session_id,role,content,message_seq,topic_id,kind,payload_schema_version,"
                + "sender_kind,sender_user_id,initiator_user_id,provenance_type,reception_operation_id) VALUES('jpa-session','user',"
                + "'safe model input',1,'ledger-topic','TEXT',1,'USER',2,2,'USER_SUBMISSION','input-reception')");
        Long sourceId = jdbc.queryForObject("SELECT id FROM ai_chat_message WHERE reception_operation_id='input-reception'", Long.class);
        jdbc.update("INSERT INTO ai_team_model_input(id,session_id,topic_id,work_item_id,source_message_id,message_cutoff_seq,"
                + "speaker_participant_id,speaker_agent_identity_id,template_ref,template_version,config_schema_version,config_json,"
                + "input_schema_version,input_json,input_digest,config_digest,token_counter,input_token_count,max_input_tokens,"
                + "max_output_tokens,timeout_millis,created_at) VALUES('ledger-input','jpa-session','ledger-topic','ledger-work',?,"
                + "1,'ledger-agent','ledger-identity','expert','v1',1,'{}',1,'{}',?,?,'test-counter',1,10,10,1000,CURRENT_TIMESTAMP)",
                sourceId, "f".repeat(64), "a".repeat(64));
        entityManager.clear();
        var input = entityManager.find(com.easyshell.server.ai.team.entity.AiTeamModelInput.class, "ledger-input");
        assertThat(input.getSourceMessageId()).isEqualTo(sourceId);
        assertThat(input.getInputTokenCount()).isEqualTo(1L);
        assertThat(input.getModelPhase()).isEqualTo(com.easyshell.server.ai.team.entity.TeamTypes.ModelPhase.SINGLE);
        assertThatThrownBy(() -> jdbc.update("UPDATE ai_team_model_input SET input_json='changed' WHERE id='ledger-input'"))
                .isInstanceOf(DataAccessException.class).hasMessageContaining("MODEL_INPUT_IMMUTABLE");
        // Latest admission requires the actual active run and matching fence, including SINGLE calls.
        jdbc.update("UPDATE ai_team_run SET state='RUNNING',started_at=CURRENT_TIMESTAMP WHERE id='ledger-run'");
        jdbc.update("UPDATE ai_team_work_item SET state='RUNNING',active_run_id='ledger-run',fence_token=1,"
                + "lease_owner_id='schema-fixture',lease_expires_at=DATEADD('HOUR',1,CURRENT_TIMESTAMP) WHERE id='ledger-work'");
        jdbc.update("INSERT INTO ai_team_call(id,session_id,topic_id,work_item_id,run_id,call_kind,status,scope_snapshot_id,"
                + "admission_fence,speaker_participant_id,speaker_agent_identity_id,requester_participant_id,request_digest,"
                + "reservation_id,reserved_model_calls,reserved_tokens,settlement_state,created_at,model_input_id) "
                + "VALUES('ledger-call','jpa-session','ledger-topic','ledger-work','ledger-run','MODEL','QUEUED','ledger-scope',"
                + "1,'ledger-agent','ledger-identity','ledger-agent',?,'ledger-reservation',1,10,'RESERVED',CURRENT_TIMESTAMP,'ledger-input')", "d".repeat(64));
        entityManager.clear();
        var work = entityManager.find(com.easyshell.server.ai.team.entity.AiTeamWorkItem.class, "ledger-work");
        assertThat(work.getParentWorkItemId()).isNull();
        assertThat(work.getMaxToolCalls()).isZero();
        assertThat(work.getExecutionPlan()).isEqualTo(com.easyshell.server.ai.team.entity.TeamTypes.ExecutionPlan.SINGLE_MODEL);
        assertThat(entityManager.find(com.easyshell.server.ai.team.entity.AiTeamRun.class, "ledger-run")
                .getActiveWorkItemId()).isEqualTo("ledger-work");
        assertThat(entityManager.find(com.easyshell.server.ai.team.entity.AiTeamCall.class, "ledger-call")
                .getUsageStatus()).isEqualTo(com.easyshell.server.ai.team.entity.TeamTypes.UsageStatus.UNKNOWN);
        assertThat(entityManager.find(com.easyshell.server.ai.team.entity.AiTeamCall.class, "ledger-call")
                .getModelInputId()).isEqualTo("ledger-input");
        assertThatThrownBy(() -> jdbc.update("UPDATE ai_team_call SET model_input_id=NULL WHERE id='ledger-call'"))
                .isInstanceOf(DataAccessException.class).hasMessageContaining("MODEL_INPUT_IMMUTABLE");
        assertThatThrownBy(() -> jdbc.update("DELETE FROM ai_team_model_input WHERE id='ledger-input'"))
                .isInstanceOf(DataAccessException.class).hasMessageContaining("MODEL_INPUT_RETAINED");
        assertThatThrownBy(() -> jdbc.update("UPDATE ai_team_work_item SET max_tool_calls=1 WHERE id='ledger-work'"))
                .isInstanceOf(DataAccessException.class).hasMessageContaining("LEDGER_IMMUTABLE");
        assertThatThrownBy(() -> jdbc.update("INSERT INTO ai_team_run(id,session_id,topic_id,work_item_id,attempt,state,created_at) "
                + "VALUES('duplicate-active','jpa-session','ledger-topic','ledger-work',2,'QUEUED',CURRENT_TIMESTAMP)"))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbc.update("UPDATE ai_team_call SET usage_status='INVALID' WHERE id='ledger-call'"))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbc.update("UPDATE ai_team_call SET usage_status='NOT_SENT' WHERE id='ledger-call'"))
                .isInstanceOf(DataIntegrityViolationException.class);
        jdbc.update("INSERT INTO ai_team_call(id,session_id,topic_id,work_item_id,run_id,call_kind,status,scope_snapshot_id,"
                + "admission_fence,speaker_participant_id,speaker_agent_identity_id,requester_participant_id,request_digest,"
                + "reservation_id,reserved_model_calls,reserved_tokens,settlement_state,settled_model_calls,"
                + "settlement_revision,usage_status,usage_json,finished_at,created_at,model_input_id) "
                + "VALUES('not-sent','jpa-session','ledger-topic','ledger-work','ledger-run','MODEL','FAILED','ledger-scope',"
                + "1,'ledger-agent','ledger-identity','ledger-agent',?,'not-sent-reservation',1,10,'SETTLED',1,1,"
                + "'NOT_SENT','{\"reason\":\"ADAPTER_NOT_SENT\"}',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,'ledger-input')", "e".repeat(64));
        entityManager.clear();
        var notSent = entityManager.find(com.easyshell.server.ai.team.entity.AiTeamCall.class, "not-sent");
        // Multiple historical SINGLE calls must not acquire B3 phase uniqueness keys.
        assertThat(notSent.getModelPhase()).isEqualTo(com.easyshell.server.ai.team.entity.TeamTypes.ModelPhase.SINGLE);
        assertThat(notSent.getModelWorkItemId()).isNull();
        assertThat(notSent.getModelPhaseKey()).isNull();
        assertThat(notSent.getUsageStatus()).isEqualTo(com.easyshell.server.ai.team.entity.TeamTypes.UsageStatus.NOT_SENT);
        assertThat(notSent.getSettledModelCalls()).isEqualTo(1L);
        assertThat(notSent.getSettledTokens()).isZero();
        assertThatThrownBy(() -> jdbc.update("UPDATE ai_team_call SET settled_tokens=1 WHERE id='not-sent'"))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbc.update("UPDATE ai_team_call SET usage_json=NULL WHERE id='not-sent'"))
                .isInstanceOf(DataIntegrityViolationException.class);
        // Reported provider use is a fact, even when it exceeds the admission budget.
        jdbc.update("UPDATE ai_team_work_item SET consumed_tokens=20 WHERE id='ledger-work'");
        jdbc.update("UPDATE ai_team_call SET status='SUCCEEDED',finished_at=CURRENT_TIMESTAMP,settlement_state='SETTLED',"
                + "settlement_revision=1,settled_model_calls=1,settled_tokens=20,usage_revision=1,usage_status='REPORTED' "
                + "WHERE id='ledger-call'");
        entityManager.clear();
        assertThat(entityManager.find(com.easyshell.server.ai.team.entity.AiTeamCall.class, "ledger-call").getSettledTokens())
                .isEqualTo(20L);
        assertThatThrownBy(() -> jdbc.update("DELETE FROM ai_team_run WHERE id='ledger-run'"))
                .isInstanceOf(DataIntegrityViolationException.class);
    }
}

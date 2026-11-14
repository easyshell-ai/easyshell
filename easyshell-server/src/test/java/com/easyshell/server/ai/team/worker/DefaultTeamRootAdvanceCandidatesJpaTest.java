package com.easyshell.server.ai.team.worker;

import com.easyshell.server.ai.model.entity.AiChatSession;
import com.easyshell.server.ai.team.entity.*;
import com.easyshell.server.model.entity.User;
import org.hibernate.cfg.Configuration;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.orm.jpa.JpaTransactionManager;
import org.springframework.orm.jpa.SharedEntityManagerCreator;
import org.springframework.orm.jpa.vendor.HibernateJpaDialect;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.*;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/** Query-only fixtures: eligibility of a resource remains the state transaction's responsibility. */
class DefaultTeamRootAdvanceCandidatesJpaTest {
    @Test void rotatesPastStaleHintsAcrossTiesWrapsAndRevisitsUpdatedRows() {
        var source = new DriverManagerDataSource("jdbc:h2:mem:root_rotation_" + UUID.randomUUID()
                + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1", "sa", "");
        var jdbc = new JdbcTemplate(source);
        jdbc.execute("create table ai_chat_session (id varchar(64) primary key, archived_at timestamp, team_enabled_at timestamp, team_schema_version integer, resource_agent_id varchar(64))");
        jdbc.execute("create table ai_team_topic (id varchar(64) primary key, session_id varchar(64), state varchar(32))");
        jdbc.execute("create table ai_team_work_item (id varchar(64) primary key, session_id varchar(64), topic_id varchar(64), parent_work_item_id varchar(64), root_work_item_id varchar(64), depth integer, execution_plan varchar(32), state varchar(32), collaboration_stage varchar(32), active_run_id varchar(64), deadline_at timestamp, child_slot integer, root_cancellation_generation bigint, cancellation_generation bigint, scope_schema_version integer, binding_resource_agent_id varchar(64), revision bigint, updated_at timestamp)");
        jdbc.execute("create table ai_team_call (id varchar(64) primary key, work_item_id varchar(64), session_id varchar(64), topic_id varchar(64), model_phase varchar(32), status varchar(32), decision_digest varchar(64))");
        jdbc.update("insert into ai_chat_session values ('s',null,?,1,'resource')", LocalDateTime.of(2029, 1, 1, 0, 0));
        jdbc.update("insert into ai_team_topic values ('t','s','OPEN')");
        var timestamp = LocalDateTime.of(2030, 1, 1, 0, 0);
        for (int i = 0; i < 5; i++) {
            String root = "root-" + i;
            jdbc.update("insert into ai_team_work_item values (?,'s','t',null,?,0,'ONE_ROUND_TWO_EXPERTS','WAITING_CHILDREN','CONSULTING',null,?,null,null,0,2,'resource',0,?)",
                    root, root, timestamp.plusDays(1), timestamp);
            for (int slot = 1; slot <= 2; slot++) {
                jdbc.update("insert into ai_team_work_item values (?,'s','t',?,?,1,'ONE_ROUND_TWO_EXPERTS','FINISHED','FINISHED',null,?,?,0,0,2,'resource',0,?)",
                        root + "-child-" + slot, root, root, timestamp.plusDays(1), slot, timestamp);
            }
            jdbc.update("insert into ai_team_call values (?,?,'s','t','PLANNING','SUCCEEDED','decision')", "call-" + i, root);
        }
        var config = new Configuration();
        for (var type : List.of(User.class, AiChatSession.class, AiTeamWorkItem.class, AiTeamTopic.class,
                AiTeamParticipant.class, AiTeamIdentity.class, AiTeamRun.class, AiTeamCall.class)) config.addAnnotatedClass(type);
        config.getProperties().put("hibernate.connection.datasource", source);
        config.setProperty("hibernate.hbm2ddl.auto", "none");
        config.setProperty("hibernate.dialect", "org.hibernate.dialect.H2Dialect");
        config.setProperty("hibernate.connection.handling_mode", "DELAYED_ACQUISITION_AND_HOLD");
        try (var factory = config.buildSessionFactory()) {
            var manager = new JpaTransactionManager(factory);
            manager.setDataSource(source);
            manager.setJpaDialect(new HibernateJpaDialect());
            var tx = new TransactionTemplate(manager);
            var candidates = new DefaultTeamRootAdvanceCandidates(SharedEntityManagerCreator.createSharedEntityManager(factory),
                    () -> true, Clock.fixed(timestamp.toInstant(ZoneOffset.UTC), ZoneOffset.UTC));
            // Simulate the first four hints being rejected by the authoritative state transaction.
            assertEquals(List.of("root-0", "root-1"), page(tx, candidates));
            assertEquals(List.of("root-2", "root-3"), page(tx, candidates));
            assertEquals(List.of("root-4"), page(tx, candidates));
            assertEquals(List.of("root-0", "root-1"), page(tx, candidates));
            // A previously scanned root moving forward must still be visited.
            jdbc.update("update ai_team_work_item set updated_at=? where id='root-0'", timestamp.plusHours(1));
            assertEquals(List.of("root-2", "root-3"), page(tx, candidates));
            assertEquals(List.of("root-4", "root-0"), page(tx, candidates));
            assertTrue(page(tx, candidates).isEmpty());
            assertEquals(List.of("root-1", "root-2"), page(tx, candidates));
            // A row moved behind the cursor is recovered on the next wrap.
            jdbc.update("update ai_team_work_item set updated_at=? where id='root-0'", timestamp.minusHours(1));
            assertEquals(List.of("root-3", "root-4"), page(tx, candidates));
            assertTrue(page(tx, candidates).isEmpty());
            assertEquals(List.of("root-0", "root-1"), page(tx, candidates));
        }
    }

    private static List<String> page(TransactionTemplate tx, DefaultTeamRootAdvanceCandidates candidates) {
        return tx.execute(status -> candidates.readyRoots(2).stream().map(r -> r.root().workItemId()).toList());
    }
}

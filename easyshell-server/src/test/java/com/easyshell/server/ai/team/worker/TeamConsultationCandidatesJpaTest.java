package com.easyshell.server.ai.team;

import com.easyshell.server.ai.model.entity.AiChatSession;
import com.easyshell.server.ai.team.entity.*;
import com.easyshell.server.ai.team.worker.*;
import com.easyshell.server.model.entity.User;
import org.hibernate.cfg.Configuration;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.orm.jpa.*;
import org.springframework.orm.jpa.vendor.HibernateJpaDialect;
import org.springframework.transaction.support.TransactionTemplate;
import java.time.Clock;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;

/** Same test package deliberately reuses existing guarded B3 migration fixtures, no production writes. */
class TeamConsultationCandidatesJpaTest {
    @Test void queuedPrebuiltExpertsThenDurableAdvanceHintsUseActualJpa() {
        var source = AgentTeamLedgerMigrationTest.source();
        Flyway.configure().dataSource(source).load().migrate();
        var jdbc = new org.springframework.jdbc.core.JdbcTemplate(source);
        if (jdbc.queryForObject("SELECT count(*) FROM sys_user WHERE id=1", Integer.class)==0)
            jdbc.update("INSERT INTO sys_user(id,status,role,username,password) VALUES(1,1,'USER','candidate-fixture','fixture')");
        // Reuse guarded fixture sequence; populate template at initial INSERT (column is immutable).
        var fixture = new org.springframework.jdbc.core.JdbcTemplate(jdbc.getDataSource()) {
            @Override public int update(String sql) { return update(sql, new Object[0]); }
            @Override public int update(String sql, Object... args) {
                // Shared migration helpers use CURRENT_TIMESTAMP. Normalize only this fixture's
                // SQL to the same UTC DATETIME convention as mapped worker fields; session timezone
                // must not move an intended one-hour deadline by nine hours.
                sql=sql.replace("CURRENT_TIMESTAMP",db.migration.V1_2_8_1__agent_team_consultation_guards.utcNowSql(true));
                if(sql.startsWith("UPDATE ai_team_run SET state='RUNNING',started_at=") && args.length==1
                        && "RUNNING".equals(queryForObject("SELECT state FROM ai_team_run WHERE id=?",String.class,args[0])))
                    return 0; // Preserve immutable started_at on the already-running proof fixture.
                String[] keys={"coordinator","operations","security"};
                boolean identityInsert=sql.startsWith("INSERT INTO ai_team_identity(");
                boolean participantInsert=sql.startsWith("INSERT INTO ai_team_participant(");
                int seat=participantInsert?Integer.parseInt(args[0].toString().substring(1)):-1;
                if (sql.startsWith("INSERT INTO ai_team_participant(")) {
                    sql = sql.replace("role,state,display_name_snapshot", "template_ref,role,state,display_name_snapshot")
                            .replace("'PROFESSIONAL',?,'ACTIVE'", "'PROFESSIONAL','team."+keys[seat]+".model-only.v1',?,'ACTIVE'");
                }
                if(identityInsert) sql=sql.replace("state,display_name", "template_ref,state,display_name")
                        .replace("?,'ACTIVE','Synthetic'", "?,'team."+keys[Integer.parseInt(args[0].toString().substring(1))]+".model-only.v1','ACTIVE','Synthetic'");
                for(int i=0;i<3;i++) {
                    sql=sql.replace("'i"+i+"'", "'professional-"+keys[i]+"-model-only-v1'");
                    for(int a=0;a<args.length;a++) {
                        if(("i"+i).equals(args[a])) args[a]="professional-"+keys[i]+"-model-only-v1";
                        else if(("controlled:"+i).equals(args[a])) args[a]="team."+keys[i]+".model-only.v1";
                    }
                }
                return super.update(sql, args);
            }
        };
        AgentTeamConsultationMigrationTest.setup(fixture);
        AgentTeamConsultationMigrationTest.planning(fixture);
        AgentTeamConsultationMigrationTest.child(fixture,1);
        AgentTeamConsultationMigrationTest.child(fixture,2);
        var configuration = new Configuration();
        for(var type:List.of(User.class,AiChatSession.class,AiTeamWorkItem.class,AiTeamTopic.class,
                AiTeamParticipant.class,AiTeamIdentity.class,AiTeamRun.class,AiTeamCall.class)) configuration.addAnnotatedClass(type);
        configuration.getProperties().put("hibernate.connection.datasource",jdbc.getDataSource());
        configuration.setProperty("hibernate.hbm2ddl.auto","none");
        configuration.setProperty("hibernate.dialect","org.hibernate.dialect.H2Dialect");
        configuration.setProperty("hibernate.connection.handling_mode","DELAYED_ACQUISITION_AND_HOLD");
        try(var factory=configuration.buildSessionFactory()) {
            var manager=new JpaTransactionManager(factory); manager.setDataSource(jdbc.getDataSource());
            manager.setJpaDialect(new HibernateJpaDialect());
            var tx=new TransactionTemplate(manager);
            var em=SharedEntityManagerCreator.createSharedEntityManager(factory);
            // Read DATETIME via JDBC 4.2 and exercise the mapped JPQL boundary, independent of
            // JVM default zone. No native time predicates or Timestamp conversions are involved.
            var storedDeadline=jdbc.queryForObject("SELECT deadline_at FROM ai_team_work_item WHERE id='root'",
                    (rs,row)->rs.getObject(1,java.time.LocalDateTime.class)).toInstant(java.time.ZoneOffset.UTC);
            var storedLease=jdbc.queryForObject("SELECT lease_expires_at FROM ai_team_work_item WHERE id='root'",
                    (rs,row)->rs.getObject(1,java.time.LocalDateTime.class)).toInstant(java.time.ZoneOffset.UTC);
            var beforeBoth=(storedDeadline.isBefore(storedLease)?storedDeadline:storedLease).minusSeconds(1);
            assertTrue(tx.execute(status->new DefaultTeamConsultationExpiryCandidates(em,
                    Clock.fixed(beforeBoth,java.time.ZoneOffset.UTC),()->true).expired(100)).isEmpty());
            var exactlyDeadline=tx.execute(status->new DefaultTeamConsultationExpiryCandidates(em,
                    Clock.fixed(storedDeadline,java.time.ZoneOffset.UTC),()->true).expired(1));
            assertEquals(com.easyshell.server.ai.team.execution.TeamConsultationContract.ExpirationReason.DEADLINE_EXCEEDED,
                    exactlyDeadline.get(0).reason());
            assertNull(exactlyDeadline.get(0).expiredLease());
            assertTrue(storedDeadline.isAfter(java.time.Instant.now()),"fixture deadline must be in the future");
            assertTrue(storedDeadline.isBefore(java.time.Instant.now().plusSeconds(7200)),
                    "fixture one-hour deadline must not inherit H2 session timezone offset");
            var future=storedDeadline.plusSeconds(1);
            // Query against a later clock; do not alter immutable persisted deadlines.
            var expiry=new DefaultTeamConsultationExpiryCandidates(em,Clock.fixed(future,java.time.ZoneOffset.UTC),()->true);
            var deadlineProof=tx.execute(status->expiry.expired(1));
            assertEquals(1,deadlineProof.size(),"deadline+1 second must return the unfinished root");
            assertEquals(com.easyshell.server.ai.team.execution.TeamConsultationContract.ExpirationReason.DEADLINE_EXCEEDED,
                    deadlineProof.get(0).reason());
            assertNull(deadlineProof.get(0).expiredLease());
            // Root lease expires before its deadline, yielding exact owner/fence/revision/run evidence.
            jdbc.update("UPDATE ai_team_work_item SET lease_expires_at=? WHERE id='root'",
                    java.time.LocalDateTime.now(java.time.ZoneOffset.UTC).minusMinutes(1));
            var liveExpiry=new DefaultTeamConsultationExpiryCandidates(em,Clock.systemUTC(),()->true);
            var oldProof=tx.execute(status->liveExpiry.expired(1)).get(0);
            assertEquals("root",oldProof.expiredLease().run().work().workItemId());
            assertEquals("r0",oldProof.expiredLease().run().runId());
            var proofInstant=oldProof.expiredLease().expiresAt();
            assertTrue(tx.execute(status->new DefaultTeamConsultationExpiryCandidates(em,
                    Clock.fixed(proofInstant.minusSeconds(1),java.time.ZoneOffset.UTC),()->true).expired(1)).isEmpty());
            var exactLease=tx.execute(status->new DefaultTeamConsultationExpiryCandidates(em,
                    Clock.fixed(proofInstant,java.time.ZoneOffset.UTC),()->true).expired(1)).get(0);
            assertEquals(com.easyshell.server.ai.team.execution.TeamConsultationContract.ExpirationReason.LEASE_EXPIRED,exactLease.reason());
            assertEquals(oldProof.expiredLease(),exactLease.expiredLease());
            tx.executeWithoutResult(status->fixture.update("UPDATE ai_team_work_item SET revision=revision+1,lease_expires_at=DATEADD('HOUR',1,CURRENT_TIMESTAMP) WHERE id='root'"));
            assertTrue(tx.execute(status->liveExpiry.expired(1)).isEmpty());
            assertNotEquals(oldProof.expiredLease().workRevision(),jdbc.queryForObject("SELECT revision FROM ai_team_work_item WHERE id='root'",Long.class));
            // This is fresh query evidence only; actual state-service rejection is covered by its owner.
            fixture.update("UPDATE ai_team_run SET state='FINISHED',outcome='COMPLETED',finished_at=CURRENT_TIMESTAMP WHERE id='r0'");
            jdbc.update("UPDATE ai_team_work_item SET state='WAITING_CHILDREN',collaboration_stage='CONSULTING',active_run_id=NULL,lease_owner_id=NULL,lease_expires_at=NULL WHERE id='root'");
            var candidates=new DefaultTeamWorkerCandidates(em,Clock.systemUTC(),new DefaultTeamWorkerCandidates.Qualification(){
                public boolean enabled(){return true;}
                public boolean eligible(AiChatSession s,AiTeamTopic t,long user){return true;}
                public boolean consultationEligible(AiChatSession s,AiTeamTopic t,AiTeamWorkItem w,long user){return true;}
            });
            var advance=new DefaultTeamRootAdvanceCandidates(em,()->true);
            var queued=tx.execute(status->candidates.queued(100));
            assertEquals(List.of("child1","child2"),queued.stream().map(q->q.work().workItemId()).sorted().toList());
            assertTrue(queued.stream().allMatch(TeamWorkerCandidates.Queued::consultation));
            // One disabled seat invalidates both experts in SQL; restoring it exposes later queued work.
            jdbc.update("UPDATE ai_team_participant SET state='UNAVAILABLE' WHERE id='p1'");
            assertTrue(tx.execute(status->candidates.queued(1)).isEmpty());
            jdbc.update("UPDATE ai_team_participant SET state='ACTIVE' WHERE id='p1'");
            assertEquals("child1",tx.execute(status->candidates.queued(1)).get(0).work().workItemId());
            // Expired child proof contains child revision/fence but the root's CAS revision/generation.
            fixture.update("UPDATE ai_team_run SET state='RUNNING',started_at=CURRENT_TIMESTAMP WHERE id='r1'");
            jdbc.update("UPDATE ai_team_work_item SET state='RUNNING',lease_owner_id='proof-worker',fence_token=1,revision=1,lease_expires_at=? WHERE id='child1'",
                    java.time.LocalDateTime.now(java.time.ZoneOffset.UTC).minusMinutes(1));
            var childProof=tx.execute(status->liveExpiry.expired(1)).get(0);
            assertEquals("root",childProof.root().workItemId());
            assertEquals("child1",childProof.expiredLease().run().work().workItemId());
            assertEquals("proof-worker",childProof.expiredLease().ownerId());
            assertEquals(1,childProof.expiredLease().workRevision());
            fixture.update("UPDATE ai_team_work_item SET revision=2,lease_expires_at=DATEADD('HOUR',1,CURRENT_TIMESTAMP) WHERE id='child1'");
            assertTrue(tx.execute(status->liveExpiry.expired(1)).isEmpty());
            assertEquals("child2",tx.execute(status->candidates.queued(1)).get(0).work().workItemId());
            assertTrue(tx.execute(status->advance.readyRoots(100)).isEmpty());
            AgentTeamConsultationMigrationTest.expert(fixture,1);
            assertEquals(List.of("child2"),tx.execute(status->candidates.queued(100)).stream()
                    .map(q->q.work().workItemId()).toList());
            assertTrue(tx.execute(status->advance.readyRoots(100)).isEmpty());
            AgentTeamConsultationMigrationTest.expert(fixture,2);
            assertTrue(tx.execute(status->candidates.queued(100)).isEmpty());
            var ready=tx.execute(status->advance.readyRoots(1));
            assertEquals(1,ready.size());
            assertEquals("root",ready.get(0).root().workItemId());
            assertEquals("decision",ready.get(0).initialDecisionDigest());
            assertEquals(0,ready.get(0).expectedRootGeneration());
            var lateAdvance=new DefaultTeamRootAdvanceCandidates(em,()->true,Clock.fixed(future,java.time.ZoneOffset.UTC));
            assertTrue(tx.execute(status->lateAdvance.readyRoots(1)).isEmpty());
            assertEquals(com.easyshell.server.ai.team.execution.TeamConsultationContract.ExpirationReason.DEADLINE_EXCEEDED,
                    tx.execute(status->expiry.expired(1)).get(0).reason());
        }
    }
}

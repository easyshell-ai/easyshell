package com.easyshell.server.ai.resource;

import com.easyshell.server.ai.model.entity.*;
import com.easyshell.server.ai.repository.AiChatSessionRepository;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.ai.team.entity.*;
import com.easyshell.server.ai.team.execution.*;
import com.easyshell.server.ai.team.repository.*;
import com.easyshell.server.ai.team.service.*;
import com.easyshell.server.model.entity.User;
import com.easyshell.server.repository.UserRepository;
import com.easyshell.server.security.LiteUserAccess;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.flywaydb.core.Flyway;
import org.hibernate.SessionFactory;
import org.hibernate.cfg.Configuration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.data.jpa.repository.support.JpaRepositoryFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.orm.jpa.*;
import org.springframework.orm.jpa.vendor.HibernateJpaDialect;
import org.springframework.transaction.support.TransactionTemplate;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import static com.easyshell.server.ai.team.execution.TeamExecutionCommands.*;
import static com.easyshell.server.ai.team.execution.TeamExecutionTypes.*;
import static com.easyshell.server.ai.team.execution.TeamExecutionDependencies.*;
import static org.assertj.core.api.Assertions.*;

/** Real Flyway + Hibernate + central state transactions. No provider, host or Q-chain claim. */
@EnabledIfEnvironmentVariable(named="EASYSHELL_RESOURCE_MYSQL_URL",matches="(?s).+")
class AgentTeamConcurrencyMySqlTest {
    @Test void sameSourceAdmissionAndCompetingClaimsConvergeAndCancelledLeaseCannotRenew() throws Exception {
        var source=new GuardedResourceMySqlDataSource();
        try(var c=source.getConnection()){source.requireGuardOnly(c);}
        Flyway.configure().dataSource(source).baselineOnMigrate(true).baselineVersion("0").cleanDisabled(true).load().migrate();
        var jdbc=new JdbcTemplate(source);
        fixtures(jdbc);
        var cfg=new Configuration();
        for(var type:List.of(User.class,AiChatSession.class,AiChatMessage.class,AiTeamIdentity.class,AiTeamParticipant.class,
                AiTeamTopic.class,AiTeamReceptionOperation.class,AiTeamEvent.class,AiTeamMessageMention.class,
                AiTeamWorkItem.class,AiTeamRun.class,AiTeamCall.class,AiTeamModelInput.class))cfg.addAnnotatedClass(type);
        cfg.getProperties().put("hibernate.connection.datasource",source);
        cfg.setProperty("hibernate.hbm2ddl.auto","none");
        cfg.setProperty("hibernate.connection.handling_mode","DELAYED_ACQUISITION_AND_HOLD");
        try(SessionFactory factory=cfg.buildSessionFactory()) {
            var manager=new JpaTransactionManager(factory);manager.setJpaDialect(new HibernateJpaDialect());
            var tx=new TransactionTemplate(manager);
            // Simulate TeamService's real READ_COMMITTED caller: REQUIRED admission joins it.
            tx.setIsolationLevel(org.springframework.transaction.TransactionDefinition.ISOLATION_READ_COMMITTED);
            var em=SharedEntityManagerCreator.createSharedEntityManager(factory);
            var repos=new JpaRepositoryFactory(em);
            var users=new LiteUserAccess(repos.getRepository(UserRepository.class));
            var json=new ObjectMapper().findAndRegisterModules();
            var appender=new DefaultTeamTranscriptAppender(em,users,new SensitiveDataFilter(),json,new TeamFeaturePolicy(true));
            Admission admission=new Admission() {
                public void requireEnabled() {}
                public Speaker requireCoordinator(AiChatSession session,AiTeamTopic topic,long user) {
                    assertThat(user).isEqualTo(1L);
                    em.unwrap(org.hibernate.Session.class).doWork(c->assertThat(c.getTransactionIsolation()).isEqualTo(java.sql.Connection.TRANSACTION_READ_COMMITTED));
                    return new Speaker("p","professional-coordinator-model-only-v1");
                }
                public BudgetLimits clamp(BudgetLimits requested){return requested;}
            };
            var service=new DefaultTeamExecutionService(em,repos.getRepository(AiChatSessionRepository.class),
                    repos.getRepository(AiTeamWorkItemRepository.class),repos.getRepository(AiTeamRunRepository.class),
                    repos.getRepository(AiTeamCallRepository.class),users,admission,
                    (call,config,input,digest,tokens,output)->{throw new AssertionError("No model admission in concurrency proof");},
                    new TeamExecutionLifecycleEvents(appender),appender,json,Clock.systemUTC(),manager);
            long sourceId=jdbc.queryForObject("SELECT id FROM ai_chat_message WHERE reception_operation_id='reception'",Long.class);
            var command=new AdmitWork("s","t",Long.toString(sourceId),"reception",0,new Initiator("1","127.0.0.1"),
                    new BudgetLimits(1,1000,Instant.now().plusSeconds(600)));
            List<WorkView> admissions=race(()->tx.execute(s->service.admitWork(command)),()->tx.execute(s->service.admitWork(command)));
            assertThat(admissions.get(0).ref()).isEqualTo(admissions.get(1).ref());
            assertThat(jdbc.queryForObject("SELECT count(*) FROM ai_team_work_item",Integer.class)).isOne();
            WorkView work=admissions.get(0);
            List<Optional<Lease>> claims=race(()->service.claim(new Claim(work.ref(),work.revision(),"worker-a",Duration.ofMinutes(2))),
                    ()->service.claim(new Claim(work.ref(),work.revision(),"worker-b",Duration.ofMinutes(2))));
            assertThat(claims.stream().filter(Optional::isPresent).count()).isEqualTo(1L);
            Lease winner=claims.stream().flatMap(Optional::stream).findFirst().orElseThrow();
            assertThat(jdbc.queryForObject("SELECT count(*) FROM ai_team_run",Integer.class)).isOne();
            assertThat(jdbc.queryForObject("SELECT fence_token FROM ai_team_work_item WHERE id=?",Long.class,work.ref().workItemId())).isEqualTo(winner.fence());
            long revision=jdbc.queryForObject("SELECT revision FROM ai_team_work_item WHERE id=?",Long.class,work.ref().workItemId());
            service.expireOrCancel(new ExpireOrCancel(work.ref(),revision,StopReason.CANCEL_REQUESTED,new UserCancellation(new Initiator("1","127.0.0.1"))));
            assertThatThrownBy(()->service.renew(new Renew(winner,Duration.ofMinutes(2)))).isInstanceOf(RuntimeException.class);
            assertThat(jdbc.queryForObject("SELECT state FROM ai_team_work_item WHERE id=?",String.class,work.ref().workItemId())).isEqualTo("FINISHED");
            assertThat(jdbc.queryForObject("SELECT outcome FROM ai_team_work_item WHERE id=?",String.class,work.ref().workItemId())).isEqualTo("CANCELLED");
            assertThat(jdbc.queryForObject("SELECT count(*) FROM ai_team_call",Integer.class)).isZero();
            assertThat(jdbc.queryForObject("SELECT count(*) FROM ai_team_event",Integer.class)).isGreaterThan(0);
        }
    }
    private static <T> List<T> race(Callable<T> first,Callable<T> second)throws Exception {
        var ready=new CountDownLatch(2);var start=new CountDownLatch(1);var pool=Executors.newFixedThreadPool(2);
        try {
            Callable<T> a=()->{ready.countDown();if(!start.await(10,TimeUnit.SECONDS))throw new IllegalStateException("start timeout");return first.call();};
            Callable<T> b=()->{ready.countDown();if(!start.await(10,TimeUnit.SECONDS))throw new IllegalStateException("start timeout");return second.call();};
            var one=pool.submit(a);var two=pool.submit(b);
            assertThat(ready.await(10,TimeUnit.SECONDS)).isTrue();start.countDown();
            return List.of(one.get(30,TimeUnit.SECONDS),two.get(30,TimeUnit.SECONDS));
        } finally {start.countDown();pool.shutdownNow();}
    }
    private static void fixtures(JdbcTemplate j) {
        j.update("INSERT INTO sys_user(id,status,role,username,password) VALUES(1,1,'USER','native-team-proof','synthetic')");
        j.update("INSERT INTO ai_chat_session(id,user_id,title,message_count) VALUES('s',1,'native proof',0)");
        j.update("INSERT INTO ai_team_identity(id,kind,registration_key,template_ref,state,display_name,created_at) VALUES('professional-coordinator-model-only-v1','PROFESSIONAL','team.coordinator.model-only.v1','team.coordinator.model-only.v1','ACTIVE','Coordinator',UTC_TIMESTAMP(6))");
        j.update("INSERT INTO ai_team_participant(id,session_id,kind,agent_identity_id,agent_identity_kind,template_ref,role,state,display_name_snapshot,joined_at) VALUES('p','s','AGENT','professional-coordinator-model-only-v1','PROFESSIONAL','team.coordinator.model-only.v1','COORDINATOR','ACTIVE','Coordinator',UTC_TIMESTAMP(6))");
        j.update("INSERT INTO ai_team_topic(id,session_id,title,coordinator_participant_id,state,created_at,updated_at) VALUES('t','s','topic','p','OPEN',UTC_TIMESTAMP(6),UTC_TIMESTAMP(6))");
        j.update("UPDATE ai_chat_session SET coordinator_participant_id='p',team_schema_version=1,team_enabled_at=UTC_TIMESTAMP(6),last_message_seq=1 WHERE id='s'");
        j.update("INSERT INTO ai_team_reception_operation(id,session_id,requester_user_id,operation_type,idempotency_key_digest,lookup_digest_version,request_digest,request_digest_version,status,created_at,updated_at,idempotency_expires_at,apply_deadline_at) VALUES('reception','s',1,'SEND_MESSAGE','digest',1,'request',1,'ACCEPTED',UTC_TIMESTAMP(6),UTC_TIMESTAMP(6),'2099-01-01','2099-01-01')");
        j.update("INSERT INTO ai_chat_message(session_id,role,content,message_seq,topic_id,kind,payload_schema_version,payload_json,sender_kind,sender_user_id,initiator_user_id,provenance_type,reception_operation_id) VALUES('s','user','synthetic source',1,'t','TEXT',1,'{}','USER',1,1,'USER_SUBMISSION','reception')");
    }
}

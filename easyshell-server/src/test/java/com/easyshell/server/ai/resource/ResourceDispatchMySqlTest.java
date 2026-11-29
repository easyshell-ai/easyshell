package com.easyshell.server.ai.resource;

import com.easyshell.server.ai.model.vo.RiskAssessment;
import com.easyshell.server.ai.risk.*;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.dto.*;
import com.easyshell.server.repository.*;
import com.easyshell.server.security.*;
import com.easyshell.server.service.*;
import com.easyshell.server.service.impl.*;
import com.easyshell.server.websocket.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.persistence.EntityManagerFactory;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.context.annotation.*;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.orm.jpa.*;
import org.springframework.orm.jpa.vendor.HibernateJpaVendorAdapter;
import org.springframework.transaction.*;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.support.TransactionTemplate;
import javax.sql.DataSource;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Native MySQL/InnoDB proof. Dedicated fresh guard-only schema, no provisioning/cleanup.
 * Uses the exact EASYSHELL_RESOURCE_MYSQL_* guarded connection contract. One test owns the
 * whole schema. Sender is mocked: DB acceptance/rollback proof, not transport proof. */
@EnabledIfEnvironmentVariable(named="EASYSHELL_RESOURCE_MYSQL_URL",matches="(?s).+")
class ResourceDispatchMySqlTest {
    @Configuration
    @EnableTransactionManagement(proxyTargetClass=true)
    @EnableJpaRepositories(basePackageClasses=TaskRepository.class,
            includeFilters=@ComponentScan.Filter(type=FilterType.ASSIGNABLE_TYPE,classes={TaskRepository.class,
                    JobRepository.class,AgentRepository.class,UserRepository.class,DispatchConfirmationRepository.class,AuditLogRepository.class}))
    @Import({TaskServiceImpl.class,TaskCounterService.class,DispatchConfirmationService.class,DispatchConfirmationFailureAudit.class,
            DispatchProvenanceService.class,ClusterMembershipService.class,HostIdentityService.class,TaskTargetSnapshotRepository.class})
    static class Config {
        @Bean static org.springframework.context.support.PropertySourcesPlaceholderConfigurer syntheticAuthProperties() {
            // Plain AnnotationConfigApplicationContext does not load Boot's application properties.
            // @Value injection still runs on @Bean Mockito instances, including JwtUtils.
            var properties = new Properties();
            properties.setProperty("easyshell.auth.jwt-secret", "synthetic-resource-dispatch-proof-key-32-bytes");
            properties.setProperty("easyshell.auth.jwt-expire", "3600000");
            properties.setProperty("easyshell.auth.refresh-expire", "86400000");
            properties.setProperty("easyshell.auth.agent-token-expire", "3600000");
            var configurer = new org.springframework.context.support.PropertySourcesPlaceholderConfigurer();
            configurer.setProperties(properties);
            configurer.setLocalOverride(true);
            return configurer;
        }
        @Bean LocalContainerEntityManagerFactoryBean entityManagerFactory(DataSource source) {
            var f=new LocalContainerEntityManagerFactoryBean(); f.setDataSource(source);
            f.setPackagesToScan("com.easyshell.server.model.entity"); f.setJpaVendorAdapter(new HibernateJpaVendorAdapter());
            f.setJpaPropertyMap(Map.of("hibernate.hbm2ddl.auto","none","hibernate.show_sql","false",
                    "hibernate.dialect","org.hibernate.dialect.MySQLDialect")); return f;
        }
        @Bean PlatformTransactionManager transactionManager(EntityManagerFactory factory) { return new JpaTransactionManager(factory); }
        @Bean JdbcTemplate jdbc(DataSource source) { return new JdbcTemplate(source); }
        @Bean AgentConnectionFence connectionFence(HostIdentityService identities, PlatformTransactionManager manager) {
            return new AgentConnectionFence(identities, manager);
        }
        @Bean JobSendLedger sendLedger(JdbcTemplate jdbc, JobRepository jobs, TaskCounterService counters,
                                       PlatformTransactionManager manager) {
            return new JobSendLedger(jdbc, jobs, counters, manager);
        }
        @Bean com.easyshell.server.security.JwtUtils jwtUtils() { return mock(com.easyshell.server.security.JwtUtils.class); }
        @Bean com.easyshell.server.security.AgentCredentialGenerationValidator credentialGenerations() {
            return mock(com.easyshell.server.security.AgentCredentialGenerationValidator.class);
        }
        @Bean ObjectMapper mapper() { return new ObjectMapper(); }
        @Bean LiteUserAccess users(UserRepository users) { return new LiteUserAccess(users); }
        @Bean HostAclService hosts(HostIdentityService identities,UserRepository users) { return new HostAclService(identities,users); }
        @Bean AuditLogService audit(AuditLogRepository logs) { return new AuditLogServiceImpl(logs); }
        @Bean SensitiveDataFilter filter() { return new SensitiveDataFilter(); }
        @Bean DispatchConfirmationHmac signatures() { return new DispatchConfirmationHmac(Base64.getEncoder().encodeToString(new byte[32])); }
        @Bean CommandRiskEngine risks() {
            var r=mock(CommandRiskEngine.class);
            when(r.assessScript(anyString())).thenReturn(RiskAssessment.of(RiskLevel.HIGH,List.of())); return r;
        }
        @Bean ScriptAccess scripts() { return mock(ScriptAccess.class); }
        @Bean ClusterService clusters() { return mock(ClusterService.class); }
        @Bean TagService tags() { return mock(TagService.class); }
        @Bean TaskLogWebSocketHandler taskSocket() { return mock(TaskLogWebSocketHandler.class); }
        @Bean UserSessionAccess sessions() { return mock(UserSessionAccess.class); }
        @Bean AgentWebSocketHandler sender() {
            var sender = mock(AgentWebSocketHandler.class);
            when(sender.dispatchJob(anyString(), any(), anyString(), anyInt(), anyLong(), eq(true)))
                    .thenReturn(AgentWebSocketHandler.DispatchOutcome.SENT);
            return sender;
        }
    }

    @Test void resourceAcceptanceRacesFreshnessProvenanceAndRollback() throws Exception {
        var source=new GuardedResourceMySqlDataSource();
        try(var guard=source.getConnection()) {
            source.requireGuardOnly(guard);
            try(var s=guard.createStatement(); var r=s.executeQuery("SELECT GET_LOCK('easyshell_resource_dispatch_proof',0)")) {
                assertThat(r.next()).isTrue(); assertThat(r.getInt(1)).isOne();
            }
            var flyway=Flyway.configure().dataSource(source).locations("classpath:db/migration")
                    .baselineOnMigrate(true).baselineVersion("0").cleanDisabled(true).load();
            flyway.migrate(); flyway.validate(); assertThat(flyway.migrate().migrationsExecuted).isZero();
            try(var context=new AnnotationConfigApplicationContext()) {
                context.registerBean(DataSource.class,()->source); context.register(Config.class); context.refresh();
                var jdbc=context.getBean(JdbcTemplate.class); fixture(jdbc);
                var tasks=context.getBean(TaskService.class); var memberships=context.getBean(ClusterMembershipService.class);
                var manager=context.getBean(PlatformTransactionManager.class);
                var rr=new TransactionTemplate(manager); rr.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
                var tx=new TransactionTemplate(manager);
                var scope=scope(1); var origin=DispatchSource.chatSession("proof-session","192.0.2.1");

                // A genuine RESOURCE source may never be interpreted as GLOBAL, even for LOW.
                when(context.getBean(CommandRiskEngine.class).assessScript(anyString())).thenReturn(RiskAssessment.of(RiskLevel.LOW,List.of()));
                long before=count(jdbc,"task");
                assertThatThrownBy(()->tasks.createAndDispatch(request("forged-global"),42L,origin,null)).isInstanceOf(BusinessException.class);
                var forged=new ResourceScope("proof-binding",ResourceType.CLUSTER,"42",0,42L,"192.0.2.1",
                        List.of(new ResourceScope.HostTarget("proof-host",8)),1);
                assertThatThrownBy(()->tasks.createAndDispatch(request("forged-generation"),42L,origin,forged)).isInstanceOf(BusinessException.class);
                assertThat(count(jdbc,"task")).isEqualTo(before);
                when(context.getBean(CommandRiskEngine.class).assessScript(anyString())).thenReturn(RiskAssessment.of(RiskLevel.HIGH,List.of()));

                // Two transactions race the ordinary confirmation API: one exact consumption.
                var pending=tasks.submitForConfirmation(request("single-use"),42L,"ai_team","192.0.2.1",origin,scope);
                var results=race(()->confirm(tasks,pending.getId()),()->confirm(tasks,pending.getId()));
                assertThat(results).containsExactlyInAnyOrder(200,409);
                assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM dispatch_confirmation WHERE pending_task_id=? AND consumed_at IS NOT NULL AND dispatched_task_id IS NOT NULL",
                        Integer.class,pending.getId())).isOne();

                // Establish an RR snapshot, then let removal+re-add commit. Current reads must see epoch 3.
                var aba=tasks.submitForConfirmation(request("aba"),42L,"ai_team","192.0.2.1",origin,scope);
                var snapshot=new CountDownLatch(1); var changed=new CountDownLatch(1); var pool=Executors.newSingleThreadExecutor();
                try {
                    var stale=pool.submit(()->rr.execute(status->{
                        assertThat(jdbc.queryForObject("SELECT membership_revision FROM cluster WHERE id=42",Long.class)).isOne();
                        snapshot.countDown(); await(changed);
                        // The nested transactional confirmation marks the shared transaction rollback-only.
                        // Explicitly roll this proof transaction back so its intended rejection is observable.
                        status.setRollbackOnly(); return confirm(tasks,aba.getId());
                    }));
                    await(snapshot); memberships.removeAgent(42L,"proof-host"); memberships.addAgents(42L,List.of("proof-host"));
                    changed.countDown(); assertThat(stale.get(15,TimeUnit.SECONDS)).isEqualTo(409);
                } finally { changed.countDown(); pool.shutdownNow(); }
                assertThat(jdbc.queryForObject("SELECT membership_revision FROM cluster WHERE id=42",Long.class)).isEqualTo(3);
                assertPending(jdbc,aba.getId());

                // Accepted transaction holds the parent until commit; a member writer must wait.
                var accepted=tasks.submitForConfirmation(request("accepted-first"),42L,"ai_team","192.0.2.1",origin,scope(3));
                var locked=new CountDownLatch(1); var release=new CountDownLatch(1); var attempted=new CountDownLatch(1);
                var writers=Executors.newFixedThreadPool(2);
                try {
                    var first=writers.submit(()->tx.execute(status->{
                        var result=tasks.confirmExecution(accepted.getId(),42L); locked.countDown(); await(release); return result.getId();
                    }));
                    await(locked);
                    var second=writers.submit(()->{ attempted.countDown(); memberships.removeAgent(42L,"proof-host"); });
                    await(attempted); assertThatThrownBy(()->second.get(150,TimeUnit.MILLISECONDS)).isInstanceOf(TimeoutException.class);
                    release.countDown(); String actual=first.get(15,TimeUnit.SECONDS); second.get(15,TimeUnit.SECONDS);
                    assertThat(jdbc.queryForObject("SELECT target_count FROM task_target_snapshot WHERE task_id=?",Integer.class,actual)).isOne();
                } finally { release.countDown(); writers.shutdownNow(); }
                memberships.addAgents(42L,List.of("proof-host"));

                // Failing the real synchronous audit INSERT rolls back decision, evidence, task and jobs.
                long revision=jdbc.queryForObject("SELECT membership_revision FROM cluster WHERE id=42",Long.class);
                var rollback=tasks.submitForConfirmation(request("rollback"),42L,"ai_team","192.0.2.1",origin,scope(revision));
                before=count(jdbc,"task"); long jobs=count(jdbc,"job"), snaps=count(jdbc,"task_target_snapshot");
                jdbc.update("UPDATE provenance_fault SET enabled=1");
                assertThatThrownBy(()->tasks.confirmExecution(rollback.getId(),42L)).isInstanceOf(RuntimeException.class);
                assertThat(count(jdbc,"task")).isEqualTo(before); assertThat(count(jdbc,"job")).isEqualTo(jobs);
                assertThat(count(jdbc,"task_target_snapshot")).isEqualTo(snaps); assertPending(jdbc,rollback.getId());
                jdbc.update("UPDATE provenance_fault SET enabled=0");
                assertThat(confirm(tasks,rollback.getId())).isEqualTo(200);
            }
        }
    }
    private static void fixture(JdbcTemplate jdbc) {
        jdbc.update("INSERT INTO sys_user(id,username,password,role,status) VALUES(42,'synthetic-resource-dispatch','synthetic-hash','USER',1)");
        jdbc.update("INSERT INTO agent(id,hostname,ip,status) VALUES('proof-host','synthetic','192.0.2.10',1)");
        jdbc.update("INSERT INTO host_identity(agent_id,generation,active) VALUES('proof-host',7,true)");
        jdbc.update("INSERT INTO cluster(id,name,membership_revision) VALUES(42,'synthetic-resource-dispatch',1)");
        jdbc.update("INSERT INTO cluster_agent(cluster_id,agent_id) VALUES(42,'proof-host')");
        jdbc.update("INSERT INTO resource_ai_agent(id,resource_type,resource_id,resource_generation,display_name,template_key,archived,created_at) "
                + "VALUES('proof-binding','CLUSTER','42',0,'synthetic','resource-cluster',false,CURRENT_TIMESTAMP)");
        jdbc.update("INSERT INTO ai_chat_session(id,user_id,title,message_count,resource_agent_id) VALUES('proof-session',42,'synthetic',0,'proof-binding')");
        jdbc.execute("CREATE TABLE provenance_fault(enabled INT NOT NULL) ENGINE=InnoDB"); jdbc.update("INSERT INTO provenance_fault VALUES(0)");
        jdbc.execute("CREATE TRIGGER provenance_audit_failure BEFORE INSERT ON audit_log FOR EACH ROW BEGIN "
                + "IF NEW.action='DISPATCH_CONFIRMATION_APPROVE' AND NEW.result='success' AND (SELECT enabled FROM provenance_fault LIMIT 1)=1 "
                + "THEN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='synthetic provenance audit failure'; END IF; END");
    }
    private static ResourceScope scope(long revision) { return new ResourceScope("proof-binding",ResourceType.CLUSTER,"42",0,42L,
            "192.0.2.1",List.of(new ResourceScope.HostTarget("proof-host",7)),revision); }
    private static TaskCreateRequest request(String name) { var r=new TaskCreateRequest(); r.setName(name); r.setScriptContent("echo synthetic");
        r.setAgentIds(List.of("proof-host")); r.setTimeoutSeconds(60); return r; }
    private static int confirm(TaskService service,String id) {
        try { service.confirmExecution(id,42L); return 200; } catch(BusinessException failure) { return failure.getCode(); }
    }
    private static long count(JdbcTemplate jdbc,String table) { return jdbc.queryForObject("SELECT COUNT(*) FROM "+table,Long.class); }
    private static void assertPending(JdbcTemplate jdbc,String id) { assertThat(jdbc.queryForObject(
            "SELECT COUNT(*) FROM dispatch_confirmation WHERE pending_task_id=? AND status='pending' AND consumed_at IS NULL AND dispatched_task_id IS NULL",Integer.class,id)).isOne(); }
    private static void await(CountDownLatch latch) {
        try { if(!latch.await(10,TimeUnit.SECONDS)) throw new IllegalStateException("Proof barrier timeout"); }
        catch(InterruptedException e) { Thread.currentThread().interrupt(); throw new IllegalStateException(e); }
    }
    private static List<Integer> race(Callable<Integer> a,Callable<Integer> b) throws Exception {
        var ready=new CountDownLatch(2); var start=new CountDownLatch(1); var pool=Executors.newFixedThreadPool(2);
        try { var one=pool.submit(()->{ready.countDown();await(start);return a.call();});
            var two=pool.submit(()->{ready.countDown();await(start);return b.call();}); await(ready); start.countDown();
            return List.of(one.get(20,TimeUnit.SECONDS),two.get(20,TimeUnit.SECONDS));
        } finally { start.countDown(); pool.shutdownNow(); }
    }
}

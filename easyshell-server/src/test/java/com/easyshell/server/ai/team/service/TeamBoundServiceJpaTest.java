package com.easyshell.server.ai.team.service;

import com.easyshell.server.ai.agent.AgentDefinition;
import com.easyshell.server.ai.agent.AgentDefinitionRepository;
import com.easyshell.server.ai.model.entity.*;
import com.easyshell.server.ai.repository.AiChatSessionRepository;
import com.easyshell.server.ai.resource.*;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.ai.team.dto.TeamRequests;
import com.easyshell.server.ai.team.entity.*;
import com.easyshell.server.ai.team.repository.AiTeamReceptionOperationRepository;
import com.easyshell.server.ai.team.runtime.ProfessionalRegistration;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.entity.Agent;
import com.easyshell.server.model.entity.User;
import com.easyshell.server.repository.*;
import com.easyshell.server.security.LiteUserAccess;
import com.easyshell.server.service.ClusterMembershipService;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.persistence.EntityManager;
import org.flywaydb.core.Flyway;
import org.hibernate.SessionFactory;
import org.hibernate.cfg.Configuration;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.data.jpa.repository.support.JpaRepositoryFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.orm.jpa.JpaTransactionManager;
import org.springframework.orm.jpa.SharedEntityManagerCreator;
import org.springframework.orm.jpa.vendor.HibernateJpaDialect;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;

import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.*;

import static com.easyshell.server.ai.team.entity.TeamTypes.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Full latest Flyway, real resource current reads and committed service transactions. No provider calls.
 * Bound success cases require the final V11 guards; never downgrade Flyway or disable a trigger here. */
class TeamBoundServiceJpaTest {
    private static final String IP = "192.0.2.8";
    @TempDir Path directory;
    SessionFactory factory;
    EntityManager em;
    JdbcTemplate jdbc;
    JpaTransactionManager manager;
    JpaRepositoryFactory repositories;
    LiteUserAccess users;
    TeamDigests digests;
    ResourceAgentService resources;
    DefaultTeamTranscriptAppender appender;
    DefaultListableBeanFactory beans;
    final Authentication actor = new UsernamePasswordAuthenticationToken(1L, null, List.of());
    final Authentication other = new UsernamePasswordAuthenticationToken(2L, null, List.of());
    String binding, secondBinding;
    final ObjectMapper json = new ObjectMapper().findAndRegisterModules();

    @BeforeEach void setup() throws Exception {
        var source = new DriverManagerDataSource("jdbc:h2:mem:bound_service_" + UUID.randomUUID()
                + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1", "sa", "");
        Flyway.configure().dataSource(source).load().migrate();
        jdbc = new JdbcTemplate(source);
        jdbc.update("INSERT INTO sys_user(id,username,password,role,status) VALUES(1,'bound-user','fixture','USER',1),(2,'other-user','fixture','USER',1)");
        for (String host : List.of("h1", "h2")) {
            jdbc.update("INSERT INTO host_identity(agent_id,generation,active) VALUES(?,1,true)", host);
            jdbc.update("INSERT INTO agent(id,hostname,ip,status) VALUES(?,?,'192.0.2.1',1)", host, host);
        }
        jdbc.update("INSERT INTO agent_definitions(name,mode,permissions,system_prompt,max_iterations,enabled) VALUES(?,'primary','[]','fixture',1,true)", ResourceAgentService.HOST_TEMPLATE_KEY);
        var configuration = new Configuration();
        for (var type : List.of(User.class, Agent.class, AgentDefinition.class, ResourceAgent.class,
                AiChatSession.class, AiChatMessage.class, AiTeamIdentity.class, AiTeamParticipant.class,
                AiTeamTopic.class, AiTeamReceptionOperation.class, AiTeamEvent.class, AiTeamMessageMention.class,
                AiTeamWorkItem.class, AiTeamRun.class, AiTeamCall.class, AiTeamModelInput.class)) configuration.addAnnotatedClass(type);
        configuration.getProperties().put("hibernate.connection.datasource", source);
        configuration.setProperty("hibernate.hbm2ddl.auto", "none");
        configuration.setProperty("hibernate.physical_naming_strategy", "org.hibernate.boot.model.naming.CamelCaseToUnderscoresNamingStrategy");
        configuration.setProperty("hibernate.connection.handling_mode", "DELAYED_ACQUISITION_AND_HOLD");
        factory = configuration.buildSessionFactory();
        manager = new JpaTransactionManager(factory); manager.setDataSource(source); manager.setJpaDialect(new HibernateJpaDialect());
        em = SharedEntityManagerCreator.createSharedEntityManager(factory);
        repositories = new JpaRepositoryFactory(em);
        users = new LiteUserAccess(repositories.getRepository(UserRepository.class));
        resources = spy(new ResourceAgentService(repositories.getRepository(ResourceAgentRepository.class), users,
                repositories.getRepository(AgentRepository.class), mock(ClusterRepository.class),
                repositories.getRepository(AgentDefinitionRepository.class), jdbc, manager, false, new ClusterMembershipService(jdbc)));
        binding = resources.resolveOrCreate(ResourceType.HOST, "h1", actor, IP).id();
        secondBinding = resources.resolveOrCreate(ResourceType.HOST, "h2", actor, IP).id();
        clearInvocations(resources);
        var key = directory.resolve("lookup-key"); Files.write(key, new byte[32]);
        Files.setPosixFilePermissions(key, PosixFilePermissions.fromString("rw-------"));
        digests = new TeamDigests(json, key.toString(), 1);
        beans = new DefaultListableBeanFactory();
        beans.registerSingleton("resource", resources);
        beans.registerSingleton("models", (ModelExecutionPolicy) () -> true);
        beans.registerSingleton("consultation", (ConsultationPolicy) () -> true);
        // Creation qualification only. Any accidental model acceptance is an explicit test failure.
        beans.registerSingleton("hook", (TeamMessageAcceptedHook) sourceMessage -> { throw new AssertionError("No runtime invocation expected"); });
        beans.registerSingleton("roster", new ModelTeamRegistrationProvider() {
            public CoordinatorRegistration requireCoordinator() { return descriptor(ProfessionalRegistration.coordinator()); }
            public Roster requireRoster(RuntimeMode mode) {
                assertEquals(RuntimeMode.CONSULTATION_V1, mode);
                return new Roster(mode, List.of(new RosterParticipant(descriptor(ProfessionalRegistration.coordinator()), RosterRole.COORDINATOR),
                        new RosterParticipant(descriptor(ProfessionalRegistration.operations()), RosterRole.OPERATIONS),
                        new RosterParticipant(descriptor(ProfessionalRegistration.security()), RosterRole.SECURITY)));
            }
        });
        appender = spy(new DefaultTeamTranscriptAppender(em, users, new SensitiveDataFilter(), json, new TeamFeaturePolicy(true, true)));
    }

    @AfterEach void close() { if (factory != null) factory.close(); }

    private static ModelTeamRegistrationProvider.CoordinatorRegistration descriptor(ProfessionalRegistration r) {
        return new ModelTeamRegistrationProvider.CoordinatorRegistration(r.identityId(), r.registrationKey(), r.templateRef(), r.templateVersion(), r.registrationKey());
    }

    private TeamService service(boolean boundEnabled, boolean includeDependencies) {
        var service = new TeamService(em, users, new TeamFeaturePolicy(true, boundEnabled), digests, new SensitiveDataFilter(), json,
                repositories.getRepository(AiTeamReceptionOperationRepository.class), repositories.getRepository(AiChatSessionRepository.class),
                new TeamCursor(json, digests), manager, appender, beans.getBeanProvider(ModelExecutionPolicy.class),
                beans.getBeanProvider(TeamMessageAcceptedHook.class), beans.getBeanProvider(ModelTeamRegistrationProvider.class));
        if (includeDependencies) {
            service.setResourceServices(beans.getBeanProvider(ResourceAgentService.class));
            service.setConsultationPolicies(beans.getBeanProvider(ConsultationPolicy.class));
        }
        return service;
    }

    private TeamRequests.CreateSession request(String resource) {
        var r = new TeamRequests.CreateSession(); r.setTitle("Bound office"); r.setMode(SessionMode.GROUP); r.setResourceAgentId(resource); return r;
    }

    private long count(String table) { return jdbc.queryForObject("SELECT count(*) FROM " + table, Long.class); }
    private void emptyOffice() {
        for (String table : List.of("ai_chat_session", "ai_team_participant", "ai_team_topic", "ai_team_reception_operation", "ai_team_event")) assertEquals(0L, count(table), table);
        assertEquals(0L, jdbc.queryForObject("SELECT count(*) FROM ai_team_identity WHERE kind='RESOURCE'", Long.class));
    }

    @Test void createsFourRealSeatsAndReusesResourceIdentityAcrossOffices() {
        var service = service(true, true); var created = service.create(request(binding), "one", actor, IP);
        assertEquals(ReceptionStatus.APPLIED, created.status());
        assertEquals("GROUP", jdbc.queryForObject("SELECT mode FROM ai_chat_session WHERE id=?", String.class, created.sessionId()));
        assertEquals("CONSULTATION_V1", jdbc.queryForObject("SELECT runtime_mode FROM ai_chat_session WHERE id=?", String.class, created.sessionId()));
        assertEquals(4, service.participants(created.sessionId(), other).size());
        assertEquals(1L, jdbc.queryForObject("SELECT count(*) FROM ai_team_participant p JOIN ai_team_identity i ON i.id=p.agent_identity_id JOIN resource_ai_agent r ON r.id=i.resource_agent_id WHERE p.session_id=? AND p.role='RESOURCE_REPRESENTATIVE' AND p.agent_identity_kind='RESOURCE' AND p.resource_agent_id=r.id AND r.id=?", Long.class, created.sessionId(), binding));
        for (var registration : List.of(ProfessionalRegistration.coordinator(), ProfessionalRegistration.operations(), ProfessionalRegistration.security())) {
            assertEquals(1L, jdbc.queryForObject("SELECT count(*) FROM ai_team_participant p JOIN ai_team_identity i ON i.id=p.agent_identity_id WHERE p.session_id=? AND i.id=? AND i.registration_key=? AND p.template_ref=? AND i.template_ref=p.template_ref", Long.class,
                    created.sessionId(), registration.identityId(), registration.registrationKey(), registration.templateRef()));
        }
        assertEquals(1L, jdbc.queryForObject("SELECT count(*) FROM ai_chat_session s JOIN ai_team_topic t ON t.session_id=s.id JOIN ai_team_participant p ON p.id=s.coordinator_participant_id WHERE s.id=? AND t.coordinator_participant_id=p.id AND p.role='COORDINATOR' AND p.agent_identity_kind='PROFESSIONAL'", Long.class, created.sessionId()));
        assertEquals(2, jdbc.queryForObject("SELECT request_digest_version FROM ai_team_reception_operation WHERE id=?", Integer.class, created.receptionOperationId()));
        service.create(request(binding), "two", other, IP);
        assertEquals(8L, count("ai_team_participant"));
        assertEquals(1L, jdbc.queryForObject("SELECT count(*) FROM ai_team_identity WHERE kind='RESOURCE'", Long.class));
        verify(resources, times(2)).resolveCurrentReadScopeInCurrentTransaction(eq(binding), anyLong(), eq(IP));
        verify(resources, times(2)).requireExactReadScopeInCurrentTransaction(any(ResourceScope.class));
        var captured = org.mockito.ArgumentCaptor.forClass(ResourceScope.class);
        verify(resources, times(2)).requireExactReadScopeInCurrentTransaction(captured.capture());
        for (var scope : captured.getAllValues()) {
            assertEquals(binding, scope.resourceAgentId()); assertEquals(0L, scope.membershipRevision());
            assertEquals(IP, scope.sourceIp());
            assertEquals(List.of(new ResourceScope.HostTarget("h1", 1)), scope.hosts());
        }
    }

    @Test void v2ReplayDoesNotRequeryResourcesAndBindingChangeConflicts() {
        var service = service(true, true); var created = service.create(request(binding), "same-key", actor, IP);
        assertEquals(0, created.createdAt().getNano() % 1_000);
        assertEquals(0, created.updatedAt().getNano() % 1_000);
        assertEquals(0, created.idempotencyExpiresAt().getNano() % 1_000);
        clearInvocations(resources);
        assertEquals(created, service.create(request(binding), "same-key", actor, IP));
        var failure = assertThrows(TeamFailure.class, () -> service.create(request(secondBinding), "same-key", actor, IP));
        assertEquals("IDEMPOTENCY_CONFLICT", failure.getMessage());
        assertEquals(1L, count("ai_chat_session")); assertEquals(4L, count("ai_team_participant"));
        verifyNoInteractions(resources);
    }

    @Test void transcriptFailureRollsBackWholeOfficeIncludingResourceTeamIdentity() {
        var events = new java.util.concurrent.atomic.AtomicInteger();
        doAnswer(invocation -> {
            if (events.incrementAndGet() == 4) throw new IllegalStateException("Injected fourth-seat transcript failure");
            return invocation.callRealMethod();
        }).when(appender).appendEvent(any());
        assertThrows(IllegalStateException.class, () -> service(true, true).create(request(binding), "rollback", actor, IP));
        emptyOffice();
        // Professional registry bootstrap may have committed; it cannot leave an office or resource representative.
        assertEquals(3L, jdbc.queryForObject("SELECT count(*) FROM ai_team_identity WHERE kind='PROFESSIONAL'", Long.class));
    }

    @Test void failureAfterRealFinalCurrentProofRollsBackAppliedReceptionAndAllSeats() {
        doAnswer(invocation -> {
            invocation.callRealMethod();
            throw new IllegalStateException("Injected final proof failure");
        }).when(resources).requireExactReadScopeInCurrentTransaction(any(ResourceScope.class));
        assertThrows(IllegalStateException.class, () -> service(true, true).create(request(binding), "final-proof", actor, IP));
        emptyOffice();
    }

    @Test void missingIpDependenciesAndClosedFlagRejectBeforeResourceQueries() {
        assertEquals("TRUSTED_SOURCE_IP_REQUIRED", assertThrows(TeamFailure.class,
                () -> service(true, true).create(request(binding), "no-ip", actor)).getMessage());
        assertEquals("BOUND_RUNTIME_UNAVAILABLE", assertThrows(TeamFailure.class,
                () -> service(true, false).create(request(binding), "no-deps", actor, IP)).getMessage());
        assertEquals("MESSAGE_STORE_UNAVAILABLE", assertThrows(TeamFailure.class,
                () -> service(false, true).create(request(binding), "off", actor, IP)).getMessage());
        beans.destroySingleton("resource");
        assertEquals("BOUND_RESOURCE_SERVICE_UNAVAILABLE", assertThrows(TeamFailure.class,
                () -> service(true, true).create(request(binding), "no-resource-service", actor, IP)).getMessage());
        verifyNoInteractions(resources, appender); emptyOffice();
    }

    @Test void anonymousDisabledAndAgentPrincipalsCannotCreateBoundOffice() {
        var service = service(true, true);
        assertThrows(BusinessException.class, () -> service.create(request(binding), "anonymous", null, IP));
        var agent = new UsernamePasswordAuthenticationToken("agent:h1", null, List.of());
        assertThrows(BusinessException.class, () -> service.create(request(binding), "agent", agent, IP));
        jdbc.update("UPDATE sys_user SET status=0 WHERE id=1");
        assertThrows(BusinessException.class, () -> service.create(request(binding), "disabled", actor, IP));
        verifyNoInteractions(resources, appender); emptyOffice();
    }
}

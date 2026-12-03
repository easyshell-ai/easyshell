package com.easyshell.server.controller;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.common.result.R;
import com.easyshell.server.model.dto.AgentRegisterRequest;
import com.easyshell.server.model.dto.JobResultRequest;
import com.easyshell.server.model.vo.AgentRegisterVO;
import com.easyshell.server.repository.*;
import com.easyshell.server.security.*;
import com.easyshell.server.service.*;
import com.easyshell.server.service.provision.RegistrationDetectionService;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class AgentControllerTest {
    private final JobRepository jobs = mock(JobRepository.class);
    private final TaskService taskService = mock(TaskService.class);
    private final JobSendLedger ledger = mock(JobSendLedger.class);
    private final AgentService agentService = mock(AgentService.class);
    private final JwtUtils jwtUtils = mock(JwtUtils.class);
    private final AgentBootstrapService bootstrap = mock(AgentBootstrapService.class);
    private final AgentController controller = new AgentController(agentService, taskService,
            jobs, mock(SystemConfigService.class), jwtUtils, mock(TaskRepository.class),
            mock(TaskTargetSnapshotRepository.class), mock(HostAclService.class),
            bootstrap, mock(AgentConfigService.class));
    private final UsernamePasswordAuthenticationToken auth = new UsernamePasswordAuthenticationToken(
            "host", null, List.of(new SimpleGrantedAuthority("ROLE_AGENT")));

    @Test void stringPrincipalWithoutAgentAuthorityCannotAccessAgentEndpoints() {
        var user = new UsernamePasswordAuthenticationToken("host", null, List.of(new SimpleGrantedAuthority("ROLE_USER")));
        assertThrows(BusinessException.class, () -> controller.getPendingJobs("host", user));
        assertThrows(BusinessException.class, () -> controller.getAgentConfig(user));
        assertThrows(BusinessException.class, () -> controller.reportJobLog(Map.of("jobId", "j", "log", "x"), user));
        verifyNoInteractions(jobs, ledger, taskService);
    }

    @Test void unauthenticatedAgentPrincipalCannotAccessAgentEndpoints() {
        var unauthenticated = new UsernamePasswordAuthenticationToken("host", null);
        assertThrows(BusinessException.class, () -> controller.getPendingJobs("host", unauthenticated));
        verifyNoInteractions(jobs);
    }

    @Test void boundCredentialCannotExchangeForLegacyTokenEvenWithRegistrationSecret() {
        var request = new MockHttpServletRequest();
        request.setAttribute(JwtAuthenticationFilter.ATTR_BOUND_AGENT_TOKEN, true);
        request.addHeader("X-Agent-Register-Secret", "secret");
        ReflectionTestUtils.setField(controller, "registerSecret", "secret");
        assertThrows(BusinessException.class, () -> controller.register(new AgentRegisterRequest(), null, auth, request));
        assertThrows(BusinessException.class, () -> controller.register(new AgentRegisterRequest(), null, null, request));
        request.removeAttribute(JwtAuthenticationFilter.ATTR_BOUND_AGENT_TOKEN);
        request.addHeader("Authorization", "Bearer expired-token");
        assertThrows(BusinessException.class, () -> controller.register(new AgentRegisterRequest(), null, null, request));
    }

    @Test void agentRegistrationUsesTheActivatedGenerationForTheIssuedToken() {
        var gate = mock(com.easyshell.server.service.AgentCredentialGate.class);
        ReflectionTestUtils.setField(controller, "agentCredentialGate", gate);
        var credential = new com.easyshell.server.security.AgentCredentialContext("host",
                com.easyshell.server.security.AgentCredentialContext.Kind.LEGACY, 3L,
                java.time.Instant.now().plusSeconds(60));
        auth.setDetails(credential);
        var agent = new com.easyshell.server.model.entity.Agent();
        agent.setId("host");
        when(agentService.register(any(), anyString(), any()))
                .thenReturn(new AgentService.Registration(agent, 3));
        when(jwtUtils.generateAgentToken("host", 3)).thenReturn("issued-token");

        var request = new AgentRegisterRequest();
        request.setAgentId("host");
        request.setHostname("host");
        request.setIp("192.0.2.10");
        var http = new MockHttpServletRequest();
        http.addHeader(AgentBootstrapService.REGISTRATION_TOKEN_HEADER, "b".repeat(43));
        R<AgentRegisterVO> response = controller.register(request, null, auth, http);

        assertEquals("issued-token", response.getData().getAgentToken());
        var authority = ArgumentCaptor.forClass(RegistrationAuthority.class);
        verify(agentService).register(eq(request), anyString(), authority.capture());
        assertEquals(RegistrationAuthority.Kind.LEGACY_TOKEN, authority.getValue().kind());
        var order = inOrder(gate, bootstrap);
        order.verify(gate).lockCurrent(credential);
        order.verify(bootstrap).tryConsumeForLegacyRegistration("b".repeat(43), "host");
    }

    @Test void userRegistrationCarriesTheActingAccountIntoTheService() {
        var agent = new com.easyshell.server.model.entity.Agent();
        agent.setId("host");
        when(agentService.register(any(), anyString(), any()))
                .thenReturn(new AgentService.Registration(agent, 2));
        when(jwtUtils.generateAgentToken("host", 2)).thenReturn("issued-token");
        var userAuth = new UsernamePasswordAuthenticationToken(7L, "alice",
                List.of(new SimpleGrantedAuthority("ROLE_USER")));

        var request = new AgentRegisterRequest();
        request.setAgentId("host");
        request.setHostname("host");
        request.setIp("192.0.2.10");
        request.setReactivate(true);
        controller.register(request, new ActiveUser(7L, "alice"), userAuth, new MockHttpServletRequest());

        var authority = ArgumentCaptor.forClass(RegistrationAuthority.class);
        verify(agentService).register(eq(request), anyString(), authority.capture());
        assertEquals(RegistrationAuthority.Kind.USER, authority.getValue().kind());
        assertEquals(7L, authority.getValue().userId());
        assertEquals("alice", authority.getValue().username());
    }

    @Test void bootstrapRegistrationHeaderIsConsumedAndUsesBootstrapAuthority() {
        var agent = new com.easyshell.server.model.entity.Agent();
        agent.setId("ag_new");
        when(agentService.register(any(), anyString(), any())).thenReturn(new AgentService.Registration(agent, 1));
        when(jwtUtils.generateAgentToken("ag_new", 1)).thenReturn("issued-token");
        var request = new AgentRegisterRequest();
        request.setAgentId("ag_new");
        request.setHostname("new-host");
        request.setIp("192.0.2.30");
        var http = new MockHttpServletRequest();
        http.addHeader(AgentBootstrapService.REGISTRATION_TOKEN_HEADER, "b".repeat(43));
        controller.register(request, null, null, http);
        verify(bootstrap).consumeForLegacyRegistration("b".repeat(43), "ag_new");
        var authority = ArgumentCaptor.forClass(RegistrationAuthority.class);
        verify(agentService).register(eq(request), anyString(), authority.capture());
        assertEquals(RegistrationAuthority.Kind.BOOTSTRAP, authority.getValue().kind());
    }

    @Test void forwardedHeadersAreOnlyAppliedByTheContainerValve() {
        var request = new MockHttpServletRequest();
        request.setRemoteAddr("192.0.2.5");
        request.addHeader("X-Forwarded-For", "1.2.3.4");
        request.addHeader("X-Real-IP", "1.2.3.4");
        assertEquals("192.0.2.5", ReflectionTestUtils.invokeMethod(controller, "extractClientIp", request));
    }

    @Test void pollingNeverReturnsUnclaimedJobsEvenForMatchingAuthenticatedAgent() {
        assertThrows(BusinessException.class, () -> controller.getPendingJobs("host", auth));
        assertThrows(BusinessException.class, () -> controller.getPendingJobs("other", auth));
        verifyNoInteractions(jobs, ledger, taskService);
    }

    @Test void httpResultCarriesPayloadToService() {
        var result = JobResultRequest.builder().jobId("j").agentId("host").status(2).exitCode(0)
                .output("output")
                .resultPayload("{\"schemaVersion\":1,\"resultCode\":1,\"result\":\"ISSUE_NOT_FOUND\",\"summary\":\"ok\",\"evidence\":{}}")
                .build();
        controller.reportJobResult(result, auth);
        ArgumentCaptor<JobResultRequest> captor = ArgumentCaptor.forClass(JobResultRequest.class);
        verify(taskService).reportJobResult(captor.capture(), eq("host"));
        assertNotNull(captor.getValue().getResultPayload());
        assertTrue(captor.getValue().getResultPayload().contains("\"resultCode\":1"));
    }

    @Test void rejectedLogEvidenceCannotReachLegacyWriter() {        ReflectionTestUtils.setField(controller, "jobSendLedger", ledger);
        assertThrows(BusinessException.class, () -> controller.reportJobLog(Map.of("jobId", "j", "log", "x"), auth));
        verify(ledger).logHttp(eq("j"), eq("host"), eq("x"), any());
        verifyNoInteractions(jobs, taskService);
    }

    @Test void onlyLedgerFilteredLogReachesExistingWriterAndBroadcastPath() {
        ReflectionTestUtils.setField(controller, "jobSendLedger", ledger);
        when(ledger.logHttp(eq("j"), eq("host"), eq("password=private"), any())).thenAnswer(inv -> {
            inv.<Consumer<String>>getArgument(3).accept("password=***"); return true;
        });
        controller.reportJobLog(Map.of("jobId", "j", "agentId", "forged", "log", "password=private"), auth);
        verify(taskService).appendJobLog("j", "password=***", "host");
        verifyNoInteractions(jobs);
    }
}

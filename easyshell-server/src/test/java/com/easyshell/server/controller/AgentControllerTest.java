package com.easyshell.server.controller;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.dto.AgentRegisterRequest;
import com.easyshell.server.repository.*;
import com.easyshell.server.security.*;
import com.easyshell.server.service.*;
import org.junit.jupiter.api.Test;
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
    private final AgentController controller = new AgentController(mock(AgentService.class), taskService,
            jobs, mock(SystemConfigService.class), mock(JwtUtils.class), mock(TaskRepository.class),
            mock(TaskTargetSnapshotRepository.class), mock(HostAclService.class));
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
        assertThrows(BusinessException.class, () -> controller.register(new AgentRegisterRequest(), auth, request));
        assertThrows(BusinessException.class, () -> controller.register(new AgentRegisterRequest(), null, request));
        request.removeAttribute(JwtAuthenticationFilter.ATTR_BOUND_AGENT_TOKEN);
        request.addHeader("Authorization", "Bearer expired-token");
        assertThrows(BusinessException.class, () -> controller.register(new AgentRegisterRequest(), null, request));
    }

    @Test void pollingNeverReturnsUnclaimedJobsEvenForMatchingAuthenticatedAgent() {
        assertThrows(BusinessException.class, () -> controller.getPendingJobs("host", auth));
        assertThrows(BusinessException.class, () -> controller.getPendingJobs("other", auth));
        verifyNoInteractions(jobs, ledger, taskService);
    }

    @Test void rejectedLogEvidenceCannotReachLegacyWriter() {
        ReflectionTestUtils.setField(controller, "jobSendLedger", ledger);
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

package com.easyshell.server.security;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.controller.AgentController;
import com.easyshell.server.model.dto.AgentHeartbeatRequest;
import com.easyshell.server.model.entity.Agent;
import com.easyshell.server.repository.*;
import com.easyshell.server.service.*;
import com.easyshell.server.service.impl.AgentServiceImpl;
import java.nio.charset.StandardCharsets;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.util.ReflectionTestUtils;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** The downstream filter-chain callback is a deterministic post-authentication barrier. */
class AgentHttpGenerationBarrierTest {
    private final HostIdentityService identities = mock(HostIdentityService.class);
    private final AgentCredentialGenerationValidator validator = mock(AgentCredentialGenerationValidator.class);
    private final AgentRepository agents = mock(AgentRepository.class);
    private final MetricSnapshotRepository metrics = mock(MetricSnapshotRepository.class);
    private final SystemConfigService configs = mock(SystemConfigService.class);
    private final AgentCredentialGate gate = new AgentCredentialGate(identities, validator, configs);
    private final AgentServiceImpl service = new AgentServiceImpl(agents, metrics, identities, validator, gate,
            mock(AuditLogService.class), mock(com.easyshell.server.service.AgentRuntimeService.class));
    private final AgentController controller = new AgentController(service, mock(TaskService.class), mock(JobRepository.class),
            configs, mock(JwtUtils.class), mock(TaskRepository.class), mock(TaskTargetSnapshotRepository.class), mock(HostAclService.class),
            mock(com.easyshell.server.service.AgentBootstrapService.class), mock(com.easyshell.server.service.AgentConfigService.class));

    @AfterEach void clear() { SecurityContextHolder.clearContext(); }

    private void afterBoundFilter(Runnable callback) throws Exception {
        var jwt = new JwtUtils();
        String secret = "unit-test-jwt-secret-value-with-enough-entropy-0123456789";
        ReflectionTestUtils.setField(jwt, "jwtSecret", secret);
        String token = io.jsonwebtoken.Jwts.builder().subject("host").claim("type", "bound-agent")
                .claim("host_generation", 3).expiration(new Date(System.currentTimeMillis() + 60_000))
                .signWith(io.jsonwebtoken.security.Keys.hmacShaKeyFor(secret.getBytes(StandardCharsets.UTF_8))).compact();
        when(validator.validate(token)).thenReturn(Optional.of(new AgentCredentialGenerationValidator.Identity("host", 3)));
        ReflectionTestUtils.setField(controller, "agentCredentialGate", gate);
        var request = new MockHttpServletRequest();
        request.addHeader("Authorization", "Bearer " + token);
        new JwtAuthenticationFilter(jwt, mock(UserSessionAccess.class), validator).doFilter(request,
                new MockHttpServletResponse(), (req, res) -> {
                    var context = AgentCredentialContext.require(SecurityContextHolder.getContext().getAuthentication());
                    assertEquals(3L, context.expectedGeneration());
                    assertEquals(jwt.parseToken(token).getExpiration().toInstant(), context.expiresAt());
                    callback.run();
                });
    }

    @Test void authenticatedOldTokenCannotHeartbeatOrReadConfigAfterRetireAndRebuild() throws Exception {
        afterBoundFilter(() -> {
            // Retirement/rebuild completes after filter validation, before either business lock.
            when(identities.lockExisting("host")).thenReturn(new HostIdentityService.Identity("host", 4, true));
            var heartbeat = new AgentHeartbeatRequest();
            heartbeat.setAgentId("host");
            var auth = SecurityContextHolder.getContext().getAuthentication();
            assertThrows(BusinessException.class, () -> controller.heartbeat(heartbeat, auth, new MockHttpServletRequest()));
            assertThrows(BusinessException.class, () -> controller.getAgentConfig(auth));
            verifyNoInteractions(agents, metrics, configs);
            verify(validator, never()).permitsLegacyLocked(anyString());
        });
    }

    @Test void sameGenerationWritesAndReadsOnlyAfterGate() throws Exception {
        afterBoundFilter(() -> {
            when(identities.lockExisting("host")).thenReturn(new HostIdentityService.Identity("host", 3, true));
            var agent = new Agent(); agent.setId("host");
            when(agents.findById("host")).thenReturn(Optional.of(agent));
            when(configs.getAgentConfig()).thenReturn(Map.of("interval", "10"));
            var heartbeat = new AgentHeartbeatRequest(); heartbeat.setAgentId("host");
            var auth = SecurityContextHolder.getContext().getAuthentication();
            controller.heartbeat(heartbeat, auth, new MockHttpServletRequest());
            controller.getAgentConfig(auth);
            var order = inOrder(identities, agents, metrics, configs);
            order.verify(identities).lockExisting("host");
            order.verify(agents).findById("host");
            order.verify(agents).save(agent);
            order.verify(metrics).save(any());
            order.verify(identities).lockExisting("host");
            order.verify(configs).getAgentConfig();
        });
    }

    @Test void missingTrustedDetailsCannotUseEitherHttpOperation() {
        var auth = new UsernamePasswordAuthenticationToken("host", null, List.of(new SimpleGrantedAuthority("ROLE_AGENT")));
        var heartbeat = new AgentHeartbeatRequest(); heartbeat.setAgentId("host");
        assertThrows(BusinessException.class, () -> controller.heartbeat(heartbeat, auth, new MockHttpServletRequest()));
        assertThrows(BusinessException.class, () -> controller.getAgentConfig(auth));
        verifyNoInteractions(identities, agents, metrics, configs);
    }
}

package com.easyshell.server.security;

import com.easyshell.server.model.entity.User;
import com.easyshell.server.repository.UserRepository;
import com.easyshell.server.service.TaskTrafficBudget;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.socket.WebSocketHandler;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.verifyNoInteractions;

class JwtAuthenticationFilterTest {

    private JwtUtils jwtUtils;
    private JwtAuthenticationFilter filter;
    private UserRepository userRepository;
    private AgentCredentialGenerationValidator generationValidator;
    private com.easyshell.server.repository.UserRefreshGenerationRepository generations;

    @BeforeEach
    void setUp() {
        jwtUtils = new JwtUtils();
        ReflectionTestUtils.setField(jwtUtils, "jwtSecret",
                "unit-test-jwt-secret-value-with-enough-entropy-0123456789");
        ReflectionTestUtils.setField(jwtUtils, "jwtExpire", 3_600_000L);
        ReflectionTestUtils.setField(jwtUtils, "refreshExpire", 604_800_000L);
        ReflectionTestUtils.setField(jwtUtils, "agentTokenExpire", 2_592_000_000L);
        userRepository = mock(UserRepository.class);
        when(userRepository.findById(7L)).thenReturn(Optional.of(user("alice", "admin", 1)));
        generationValidator = mock(AgentCredentialGenerationValidator.class);
        when(generationValidator.permitsLegacy(any())).thenReturn(true);
        when(generationValidator.acceptedLegacyGeneration(anyString(), any(), any()))
                .thenReturn(OptionalLong.of(1));
        generations = mock(com.easyshell.server.repository.UserRefreshGenerationRepository.class);
        when(generations.read(7L)).thenReturn(3L);
        filter = new JwtAuthenticationFilter(jwtUtils,
                new UserSessionAccess(new LiteUserAccess(userRepository), generations), generationValidator);
        SecurityContextHolder.clearContext();
    }

    @Test
    void legacyAgentRejectedAfterBindingOrLedgerFailure() throws Exception {
        String token = jwtUtils.generateAgentToken("host");
        when(generationValidator.permitsLegacy("host")).thenReturn(true, false)
                .thenThrow(new IllegalStateException("database unavailable"));
        invokeWithToken(token);
        assertThat(SecurityContextHolder.getContext().getAuthentication()).isNotNull();
        invokeWithToken(token);
        assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();
        invokeWithToken(token);
        assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();
    }

    @Test
    void accessToken_authenticatesUser() throws Exception {
        String token = jwtUtils.generateAccessToken(7L, "alice", 3L);

        invokeWithToken(token);

        var auth = SecurityContextHolder.getContext().getAuthentication();
        assertThat(auth).isNotNull();
        assertThat(auth.getPrincipal()).isEqualTo(7L);
        // the username lives in the credentials slot, which is why AuditUsers exists
        assertThat(auth.getCredentials()).isEqualTo("alice");
        assertThat(AuditUsers.name(auth)).isEqualTo("alice");
        assertThat(auth.getAuthorities())
                .extracting(a -> a.getAuthority())
                .containsExactly("ROLE_USER");
    }

    @Test
    void asyncRedispatchReauthenticatesAndRejectsRevokedGeneration() throws Exception {
        var request=new MockHttpServletRequest();
        request.setDispatcherType(jakarta.servlet.DispatcherType.ASYNC);
        request.addHeader("Authorization","Bearer "+jwtUtils.generateAccessToken(7L,"alice",3L));
        try {
            filter.doFilter(request,new MockHttpServletResponse(),(req,res)->
                    assertThat(SecurityContextHolder.getContext().getAuthentication().getPrincipal()).isEqualTo(7L));
            SecurityContextHolder.clearContext();
            when(generations.read(7L)).thenReturn(4L);
            filter.doFilter(request,new MockHttpServletResponse(),(req,res)->
                    assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull());
        } finally { SecurityContextHolder.clearContext(); }
    }

    @Test
    void refreshToken_isRejectedAsAccessToken() throws Exception {
        String token = jwtUtils.generateRefreshToken(7L);

        invokeWithToken(token);

        assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();
    }

    @Test
    void agentToken_authenticatesAgentSubject() throws Exception {
        String token = jwtUtils.generateAgentToken("ag_demo_host_01", 1);

        MockHttpServletRequest request = new MockHttpServletRequest();
        request.addHeader("Authorization", "Bearer " + token);
        filter.doFilter(request, new MockHttpServletResponse(), mock(FilterChain.class));

        var auth = SecurityContextHolder.getContext().getAuthentication();
        assertThat(auth).isNotNull();
        assertThat(auth.getPrincipal()).isEqualTo("ag_demo_host_01");
        var credential = AgentCredentialContext.require(auth);
        assertThat(credential.kind()).isEqualTo(AgentCredentialContext.Kind.LEGACY);
        assertThat(credential.expectedGeneration()).isEqualTo(1L);
        assertThat(credential.expiresAt()).isEqualTo(jwtUtils.parseToken(token).getExpiration().toInstant());
        assertThat(auth.getAuthorities())
                .extracting(a -> a.getAuthority())
                .containsExactly("ROLE_AGENT");
        assertThat(request.getAttribute(JwtAuthenticationFilter.ATTR_AGENT_ID))
                .isEqualTo("ag_demo_host_01");
        verifyNoInteractions(userRepository);
    }

    @Test
    void legacyTokenWithoutCurrentGenerationIsRejected() throws Exception {
        String token = jwtUtils.generateAgentToken("host", 2);
        when(generationValidator.acceptedLegacyGeneration(eq("host"), eq(2L), any()))
                .thenReturn(OptionalLong.empty());
        invokeWithToken(token);
        assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();
    }

    @Test
    void legacyTokenGenerationIsCarriedIntoTheCredentialContext() throws Exception {
        String token = jwtUtils.generateAgentToken("host", 3);
        when(generationValidator.acceptedLegacyGeneration(eq("host"), eq(3L), any()))
                .thenReturn(OptionalLong.of(3));
        invokeWithToken(token);
        var credential = AgentCredentialContext.require(SecurityContextHolder.getContext().getAuthentication());
        assertThat(credential.expectedGeneration()).isEqualTo(3L);
    }

    @Test
    void numericAgentSubject_isNotAuthenticatedAsUser() throws Exception {
        invokeWithToken(jwtUtils.generateAgentToken("7", 1));
        var auth = SecurityContextHolder.getContext().getAuthentication();
        assertThat(auth.getPrincipal()).isEqualTo("7");
        assertThat(auth.getAuthorities()).extracting(a -> a.getAuthority()).containsExactly("ROLE_AGENT");
        verifyNoInteractions(userRepository);
    }

    @Test
    void boundAgentRequiresCurrentGenerationAndNeverBecomesUser() throws Exception {
        String token = boundToken("7");
        when(generationValidator.validate(token)).thenReturn(
                Optional.of(new AgentCredentialGenerationValidator.Identity("7", 3)), Optional.empty())
                .thenThrow(new IllegalStateException("database unavailable"));
        invokeWithToken(token);
        var auth = SecurityContextHolder.getContext().getAuthentication();
        assertThat(auth.getPrincipal()).isEqualTo("7");
        assertThat(auth.getAuthorities()).extracting(a -> a.getAuthority()).containsExactly("ROLE_AGENT");
        for (int i = 0; i < 2; i++) {
            invokeWithToken(token);
            assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();
        }
        verifyNoInteractions(userRepository);
    }

    private String boundToken(String subject) {
        return io.jsonwebtoken.Jwts.builder().subject(subject)
                .claim("type", AgentCredentialGenerationValidator.TOKEN_TYPE_BOUND_AGENT)
                .claim(AgentCredentialGenerationValidator.GENERATION_CLAIM, 3)
                .expiration(new java.util.Date(System.currentTimeMillis() + 60_000))
                .signWith(io.jsonwebtoken.security.Keys.hmacShaKeyFor(
                        "unit-test-jwt-secret-value-with-enough-entropy-0123456789".getBytes(java.nio.charset.StandardCharsets.UTF_8)))
                .compact();
    }

    @Test
    void oldToken_usesCurrentRoleAndUsernameOnEveryRequest() throws Exception {
        String token = jwtUtils.generateAccessToken(7L, "old", 3L);
        when(userRepository.findById(7L)).thenReturn(
                Optional.of(user("alice", "viewer", 1)), Optional.of(user("renamed", "admin", 1)));
        invokeWithToken(token);
        assertThat(SecurityContextHolder.getContext().getAuthentication().getAuthorities())
                .extracting(a -> a.getAuthority()).containsExactly("ROLE_USER");
        SecurityContextHolder.clearContext();
        invokeWithToken(token);
        var auth = SecurityContextHolder.getContext().getAuthentication();
        assertThat(auth.getCredentials()).isEqualTo("renamed");
        assertThat(auth.getAuthorities()).extracting(a -> a.getAuthority()).containsExactly("ROLE_USER");
    }

    @Test
    void disabledDeletedAndDatabaseFailure_areAnonymous() throws Exception {
        String token = jwtUtils.generateAccessToken(7L, "alice", 3L);
        when(userRepository.findById(7L)).thenReturn(Optional.of(user("alice", "superadmin", 0)))
                .thenReturn(Optional.empty()).thenThrow(new IllegalStateException("database unavailable"));
        for (int i = 0; i < 3; i++) {
            invokeWithToken(token);
            assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();
        }
    }

    @Test
    void databaseFailure_returns503WithoutAuthentication() throws Exception {
        String token = jwtUtils.generateAccessToken(7L, "alice", 3L);
        when(userRepository.findById(7L))
                .thenThrow(new org.springframework.dao.DataAccessResourceFailureException("database unavailable"));
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.addHeader("Authorization", "Bearer " + token);
        MockHttpServletResponse response = new MockHttpServletResponse();
        FilterChain chain = mock(FilterChain.class);

        filter.doFilter(request, response, chain);

        assertThat(response.getStatus()).isEqualTo(503);
        assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();
        verifyNoInteractions(chain);
    }

    @Test
    void resultAdmissionPrecedesBoundCredentialJdbcAndEnclosesDownstreamRequest() throws Exception {
        var budget = mock(TaskTrafficBudget.class);
        var admission = mock(TaskTrafficBudget.Admission.class);
        ReflectionTestUtils.setField(filter, "taskTrafficBudget", budget);
        when(budget.admitResult()).thenReturn(admission);
        String token = boundToken("host");
        when(generationValidator.validate(token))
                .thenReturn(Optional.of(new AgentCredentialGenerationValidator.Identity("host", 3)));
        var request = new MockHttpServletRequest("POST", "/shell/api/v1/agent/jobs/result");
        request.setContextPath("/shell");
        request.addHeader("Authorization", "Bearer " + token);
        var response = new MockHttpServletResponse();
        var chain = mock(FilterChain.class);

        filter.doFilter(request, response, chain);

        var order = inOrder(budget, generationValidator, chain, admission);
        order.verify(budget).admitResult();
        order.verify(generationValidator).validate(token);
        order.verify(chain).doFilter(request, response);
        order.verify(admission).close();
        assertThat(SecurityContextHolder.getContext().getAuthentication().getName()).isEqualTo("host");
    }

    @Test
    void logAdmissionPrecedesLegacyCredentialJdbcAndClosesIfTheControllerFails() throws Exception {
        var budget = mock(TaskTrafficBudget.class);
        var admission = mock(TaskTrafficBudget.Admission.class);
        ReflectionTestUtils.setField(filter, "taskTrafficBudget", budget);
        when(budget.admitLog()).thenReturn(admission);
        var request = new MockHttpServletRequest("POST", "/api/v1/agent/jobs/log");
        request.addHeader("Authorization", "Bearer " + jwtUtils.generateAgentToken("host", 1));
        var response = new MockHttpServletResponse();
        var chain = mock(FilterChain.class);
        doThrow(new ServletException("downstream failure")).when(chain).doFilter(request, response);

        assertThatThrownBy(() -> filter.doFilter(request, response, chain)).isInstanceOf(ServletException.class);

        var order = inOrder(budget, generationValidator, chain, admission);
        order.verify(budget).admitLog();
        order.verify(generationValidator).acceptedLegacyGeneration(eq("host"), eq(1L), any());
        order.verify(generationValidator).permitsLegacy("host");
        order.verify(chain).doFilter(request, response);
        order.verify(admission).close();
    }

    @Test
    void jobTrafficWithoutASignedAgentTokenUsesNeitherAdmissionNorAuthenticationJdbc() throws Exception {
        var budget = mock(TaskTrafficBudget.class);
        ReflectionTestUtils.setField(filter, "taskTrafficBudget", budget);
        for (String token : List.of("invalid", jwtUtils.generateAccessToken(7L, "alice", 3L))) {
            var request = new MockHttpServletRequest("POST", "/api/v1/agent/jobs/result");
            request.addHeader("Authorization", "Bearer " + token);
            filter.doFilter(request, new MockHttpServletResponse(), mock(FilterChain.class));
            assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();
        }
        verifyNoInteractions(budget, userRepository, generationValidator);
    }

    private User user(String username, String role, int status) {
        User user = new User();
        user.setUsername(username);
        user.setRole(role);
        user.setStatus(status);
        return user;
    }

    @Test
    void legacyMissingStaleAndUnavailableGenerationsAreRejected() throws Exception {
        invokeWithToken(jwtUtils.generateAccessToken(7L, "alice", "super_admin"));
        assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();
        invokeWithToken(jwtUtils.generateAccessToken(7L, "alice", 2L));
        assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();
        when(generations.read(7L)).thenThrow(new IllegalStateException("missing generation"));
        invokeWithToken(jwtUtils.generateAccessToken(7L, "alice", 3L));
        assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();
    }

    @Test
    void garbageToken_isIgnored() throws Exception {
        invokeWithToken("not-a-jwt");
        assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();
    }

    @Test
    void missingToken_isAnonymous() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest();
        filter.doFilter(request, new MockHttpServletResponse(), mock(FilterChain.class));
        assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();
    }

    @Test
    void agentTokenSubject_isNotNumeric() {
        String token = jwtUtils.generateAgentToken("ag_x");
        assertThat(jwtUtils.getTokenType(token)).isEqualTo(JwtUtils.TOKEN_TYPE_AGENT);
        assertThat(jwtUtils.parseToken(token).getSubject()).isEqualTo("ag_x");
        assertThatThrownBy(() -> jwtUtils.getUserIdFromToken(token))
                .isInstanceOf(NumberFormatException.class);
    }

    @Test
    void shortSecret_isRejected() {
        JwtUtils weak = new JwtUtils();
        ReflectionTestUtils.setField(weak, "jwtSecret", "too-short");
        assertThatThrownBy(weak::validateSecret).isInstanceOf(IllegalStateException.class);
    }

    private void invokeWithToken(String token) throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.addHeader("Authorization", "Bearer " + token);
        filter.doFilter(request, new MockHttpServletResponse(), mock(FilterChain.class));
    }
}

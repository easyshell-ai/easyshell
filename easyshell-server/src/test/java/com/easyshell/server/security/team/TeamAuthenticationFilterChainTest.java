package com.easyshell.server.security.team;

import com.easyshell.server.config.SecurityConfig;
import com.easyshell.server.model.entity.User;
import com.easyshell.server.repository.UserRefreshGenerationRepository;
import com.easyshell.server.repository.UserRepository;
import com.easyshell.server.security.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.jsonwebtoken.Jwts;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.security.core.Authentication;
import org.springframework.test.context.junit.jupiter.SpringJUnitConfig;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.web.WebAppConfiguration;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.context.WebApplicationContext;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;

import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Date;
import java.util.Optional;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** Real SecurityConfig + JWT parsing + account validation, with no database or business controller. */
@SpringJUnitConfig(TeamAuthenticationFilterChainTest.TestConfig.class)
@WebAppConfiguration
class TeamAuthenticationFilterChainTest {
    private static final String SIGNING_SECRET = newSigningSecret();
    private static final String TEAM = "/api/v1/ai/team/authentication-probe";
    private static final String OTHER = "/api/v1/ai/teams/authentication-probe";
    private static final String EXPECTED_401 = """
            {"code":401,"message":"AUTH_REQUIRED","data":{"error":{"reason":"AUTH_REQUIRED","retryable":false}}}
            """;
    @Autowired WebApplicationContext context;
    @Autowired JwtUtils jwt;
    @Autowired UserRepository users;
    @Autowired UserRefreshGenerationRepository generations;
    @Autowired AgentCredentialGenerationValidator agents;
    private MockMvc mvc;

    @DynamicPropertySource
    static void jwtProperties(DynamicPropertyRegistry properties) {
        properties.add("easyshell.auth.jwt-secret", () -> SIGNING_SECRET);
        properties.add("easyshell.auth.jwt-expire", () -> 3_600_000L);
        properties.add("easyshell.auth.refresh-expire", () -> 3_600_000L);
        properties.add("easyshell.auth.agent-token-expire", () -> 3_600_000L);
    }

    private static String newSigningSecret() {
        byte[] bytes = new byte[48];
        new SecureRandom().nextBytes(bytes);
        return Base64.getEncoder().encodeToString(bytes);
    }

    @BeforeEach
    void setUp() {
        reset(users, generations, agents);
        User user = new User();
        user.setUsername("synthetic-user");
        user.setRole("viewer"); // Lite derives ROLE_USER from a valid account, not this legacy field.
        user.setStatus(1);
        when(users.findById(7L)).thenReturn(Optional.of(user));
        when(generations.read(7L)).thenReturn(3L);
        when(agents.permitsLegacy(any())).thenReturn(true);
        when(agents.acceptedLegacyGeneration(any(), any(), any())).thenReturn(java.util.OptionalLong.of(1));
        mvc = MockMvcBuilders.webAppContextSetup(context).apply(springSecurity()).build();
    }

    @Test
    void missingMalformedExpiredAndRefreshTokensHaveTheSameFixedResponse() throws Exception {
        unauthorized(get(TEAM));
        unauthorized(get(TEAM).header(HttpHeaders.AUTHORIZATION, "Bearer synthetic-invalid"));
        unauthorized(get(TEAM).header(HttpHeaders.AUTHORIZATION, "Bearer " + expiredToken()));
        unauthorized(get(TEAM).header(HttpHeaders.AUTHORIZATION, "Bearer " + jwt.generateRefreshToken(7L, 3L)));
        unauthorized(get(TEAM).header(HttpHeaders.AUTHORIZATION, "Basic synthetic-invalid"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"disabled", "deleted", "stale", "unavailable"})
    void invalidCurrentUserIsClearedAndBecomesUnauthorized(String scenario) throws Exception {
        switch (scenario) {
            case "disabled" -> {
                User disabled = new User();
                disabled.setUsername("synthetic-disabled");
                disabled.setStatus(0);
                when(users.findById(7L)).thenReturn(Optional.of(disabled));
            }
            case "deleted" -> when(users.findById(7L)).thenReturn(Optional.empty());
            case "stale" -> when(generations.read(7L)).thenReturn(4L);
            case "unavailable" -> when(users.findById(7L))
                    .thenThrow(new IllegalStateException("synthetic-private-diagnostic"));
            default -> throw new AssertionError(scenario);
        }
        unauthorized(get(TEAM).header(HttpHeaders.AUTHORIZATION, "Bearer " + jwt.generateAccessToken(7L, "old", 3L)));
    }

    @Test
    void agentIsAuthenticatedButForbiddenWithFixedEnvelope() throws Exception {
        mvc.perform(get(TEAM).header(HttpHeaders.AUTHORIZATION, "Bearer " + jwt.generateAgentToken("synthetic-agent")))
                .andExpect(status().isForbidden())
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
                .andExpect(content().contentTypeCompatibleWith("application/json"))
                .andExpect(content().json("""
                    {"code":403,"message":"ACCESS_DENIED","data":{"error":{"reason":"ACCESS_DENIED","retryable":false}}}
                    """, true));
        verifyNoInteractions(users, generations);
    }

    @Test
    void activeLiteUserReachesController() throws Exception {
        mvc.perform(get(TEAM).header(HttpHeaders.AUTHORIZATION, "Bearer " + jwt.generateAccessToken(7L, "old", 3L)))
                .andExpect(status().isOk()).andExpect(content().string("ROLE_USER"));
    }

    @Test
    void allTeamMethodsAndUnknownPathsAreProtectedBeforeMvc() throws Exception {
        unauthorized(post("/api/v1/ai/team/sessions").contentType("application/json").content("{"));
        unauthorized(get("/api/v1/ai/team"));
        unauthorized(get("/api/v1/ai/team/unknown/deep/path"));
    }

    @Test
    void otherApisKeepOriginalForbiddenResponseAndUserRequirement() throws Exception {
        mvc.perform(get(OTHER)).andExpect(status().isForbidden()).andExpect(content().string(""));
        mvc.perform(get(OTHER).header(HttpHeaders.AUTHORIZATION, "Bearer synthetic-invalid"))
                .andExpect(status().isForbidden()).andExpect(content().string(""));
        mvc.perform(get(OTHER).header(HttpHeaders.AUTHORIZATION, "Bearer " + jwt.generateAgentToken("synthetic-agent")))
                .andExpect(status().isForbidden()).andExpect(content().string(""));
        mvc.perform(get(OTHER).header(HttpHeaders.AUTHORIZATION, "Bearer " + jwt.generateAccessToken(7L, "old", 3L)))
                .andExpect(status().isOk());
        mvc.perform(get("/api/health")).andExpect(status().isOk());
    }

    private ResultActions unauthorized(MockHttpServletRequestBuilder request) throws Exception {
        return mvc.perform(request).andExpect(status().isUnauthorized())
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
                .andExpect(content().contentTypeCompatibleWith("application/json"))
                .andExpect(content().json(EXPECTED_401, true));
    }

    private String expiredToken() {
        return Jwts.builder().subject("7").claim("type", JwtUtils.TOKEN_TYPE_ACCESS)
                .claim(JwtUtils.SESSION_GENERATION_CLAIM, 3L).expiration(new Date(1))
                .signWith(io.jsonwebtoken.security.Keys.hmacShaKeyFor(SIGNING_SECRET.getBytes(StandardCharsets.UTF_8)))
                .compact();
    }

    @Configuration
    @EnableWebMvc
    @Import(SecurityConfig.class)
    static class TestConfig {
        @Bean ObjectMapper objectMapper() { return new ObjectMapper(); }
        @Bean UserRepository users() { return mock(UserRepository.class); }
        @Bean UserRefreshGenerationRepository generations() { return mock(UserRefreshGenerationRepository.class); }
        @Bean AgentCredentialGenerationValidator agents() { return mock(AgentCredentialGenerationValidator.class); }
        @Bean JwtUtils jwtUtils() { return new JwtUtils(); }
        @Bean JwtAuthenticationFilter jwtFilter(JwtUtils jwt, UserRepository users,
                UserRefreshGenerationRepository generations, AgentCredentialGenerationValidator agents) {
            return new JwtAuthenticationFilter(jwt, new UserSessionAccess(new LiteUserAccess(users), generations), agents);
        }
        @Bean ProbeController probeController() { return new ProbeController(); }
    }

    @RestController
    static class ProbeController {
        @GetMapping({TEAM, OTHER})
        String probe(Authentication auth) { return auth.getAuthorities().iterator().next().getAuthority(); }
        @GetMapping("/api/health")
        String health() { return "ok"; }
    }
}

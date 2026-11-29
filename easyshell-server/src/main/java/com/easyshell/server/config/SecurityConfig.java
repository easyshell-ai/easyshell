package com.easyshell.server.config;

import com.easyshell.server.security.JwtAuthenticationFilter;
import com.easyshell.server.security.team.TeamAuthenticationResponses;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.annotation.web.configurers.HeadersConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.http.HttpMethod;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.security.web.authentication.Http403ForbiddenEntryPoint;
import org.springframework.security.web.access.AccessDeniedHandlerImpl;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;
import org.springframework.security.web.util.matcher.AnyRequestMatcher;

@Configuration
@EnableWebSecurity
@EnableMethodSecurity
@RequiredArgsConstructor
public class SecurityConfig {

    private final JwtAuthenticationFilter jwtAuthenticationFilter;

    @Bean
    public PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder();
    }

    @Bean
    public SecurityFilterChain securityFilterChain(HttpSecurity http, ObjectMapper objectMapper) throws Exception {
        var team = PathPatternRequestMatcher.withDefaults().matcher("/api/v1/ai/team/**");
        var teamResponses = new TeamAuthenticationResponses(objectMapper);
        http
            .csrf(AbstractHttpConfigurer::disable)
            .headers(headers -> headers.frameOptions(HeadersConfigurer.FrameOptionsConfig::deny))
            .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
            .exceptionHandling(errors -> errors
                // A single default mapping becomes global in Spring Security; keep explicit fallbacks.
                .defaultAuthenticationEntryPointFor(teamResponses, team)
                .defaultAuthenticationEntryPointFor(new Http403ForbiddenEntryPoint(), AnyRequestMatcher.INSTANCE)
                .defaultAccessDeniedHandlerFor(teamResponses, team)
                .defaultAccessDeniedHandlerFor(new AccessDeniedHandlerImpl(), AnyRequestMatcher.INSTANCE))
            .authorizeHttpRequests(auth -> auth
                .requestMatchers(HttpMethod.GET, "/api/v1/setup/status").permitAll()
                .requestMatchers(HttpMethod.POST, "/api/v1/setup/complete").permitAll()
                .requestMatchers(
                    "/api/v1/auth/login",
                    "/api/v1/auth/refresh",
                    "/api/health",
                    "/error"
                ).permitAll()
                // Registration is the bootstrap endpoint: the controller itself requires an
                // agent token for the same id, an administrator token, or the registration
                // secret, so it cannot be used to register an arbitrary ghost host.
                .requestMatchers("/api/v1/agent/register").permitAll()
                .requestMatchers("/api/v1/agent/bootstrap/**").permitAll()
                .requestMatchers(HttpMethod.POST, "/api/v1/agent/identity/bind",
                    "/api/v1/agent/identity/challenge", "/api/v1/agent/identity/authenticate").permitAll()
                // Agent credentials: token subject must match the agentId used by the endpoint.
                .requestMatchers("/api/v1/agent/**").hasRole("AGENT")
                // Health probes stay reachable; other actuator endpoints require a user account.
                .requestMatchers("/actuator/health", "/actuator/health/**").permitAll()
                .requestMatchers("/actuator/**").hasRole("USER")
                // WebSocket handshakes are authenticated in WebSocketAuthInterceptor
                // (browsers cannot send an Authorization header, so the filter chain
                // cannot do it; the interceptor rejects before any handler runs).
                .requestMatchers("/ws/**").permitAll()
                // Webhooks are authenticated by provider signature verification in code.
                .requestMatchers("/api/v1/webhook/**").permitAll()
                .anyRequest().hasRole("USER")
            )
            .addFilterBefore(jwtAuthenticationFilter, UsernamePasswordAuthenticationFilter.class);
        return http.build();
    }
}

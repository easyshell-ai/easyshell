package com.easyshell.server.security;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataAccessException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.List;

/**
 * Authenticates both user tokens (Authorization: Bearer &lt;access token&gt;) and
 * agent tokens (subject = agentId, type = "agent").
 *
 * <p>Refresh tokens are deliberately rejected here: they must only ever be used
 * against {@code /api/v1/auth/refresh}.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class JwtAuthenticationFilter extends OncePerRequestFilter {

    public static final String ATTR_AGENT_ID = "AGENT_ID";
    public static final String ATTR_BOUND_AGENT_TOKEN = "BOUND_AGENT_TOKEN";
    public static final String ATTR_SESSION_GENERATION = "AUTH_SESSION_GENERATION";
    public static final String ATTR_SESSION_EXPIRES_AT = "AUTH_SESSION_EXPIRES_AT";

    private final JwtUtils jwtUtils;
    private final UserSessionAccess userSessions;
    private final AgentCredentialGenerationValidator generationValidator;

    /** MVC reactive/SSE completion redispatches on another thread. In STATELESS mode
     * authenticate that dispatch again instead of relying on the initial thread context.
     * Route authorization and current account/token generation checks still apply. */
    @Override
    protected boolean shouldNotFilterAsyncDispatch() {
        return false;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        String token = extractToken(request);

        if (StringUtils.hasText(token) && jwtUtils.validateToken(token)) {
            try {
                String type = jwtUtils.getTokenType(token);
                if (AgentCredentialGenerationValidator.TOKEN_TYPE_BOUND_AGENT.equals(type)) {
                    request.setAttribute(ATTR_BOUND_AGENT_TOKEN, Boolean.TRUE);
                    var identity = generationValidator.validate(token).orElse(null);
                    if (identity == null) {
                        SecurityContextHolder.clearContext();
                    } else {
                        var authorities = List.of(new SimpleGrantedAuthority("ROLE_AGENT"));
                        var claims = jwtUtils.parseToken(token);
                        Object generation = claims.get(AgentCredentialGenerationValidator.GENERATION_CLAIM);
                        if (!(generation instanceof Integer || generation instanceof Long)
                                || ((Number) generation).longValue() != identity.generation()
                                || !identity.agentId().equals(claims.getSubject())) {
                            throw new IllegalArgumentException("Bound credential identity mismatch");
                        }
                        var authentication = new UsernamePasswordAuthenticationToken(identity.agentId(), null, authorities);
                        authentication.setDetails(new AgentCredentialContext(identity.agentId(), AgentCredentialContext.Kind.BOUND,
                                ((Number) generation).longValue(), claims.getExpiration().toInstant()));
                        SecurityContextHolder.getContext().setAuthentication(authentication);
                        request.setAttribute(ATTR_AGENT_ID, identity.agentId());
                    }
                } else if (JwtUtils.TOKEN_TYPE_AGENT.equals(type)) {
                    var claims = jwtUtils.parseToken(token);
                    String agentId = claims.getSubject();
                    Object generationClaim = claims.get(AgentCredentialGenerationValidator.GENERATION_CLAIM);
                    Long claimedGeneration = null;
                    if (generationClaim != null) {
                        if (!(generationClaim instanceof Integer || generationClaim instanceof Long)) {
                            throw new IllegalArgumentException("Invalid agent generation claim");
                        }
                        claimedGeneration = ((Number) generationClaim).longValue();
                        if (claimedGeneration <= 0) {
                            throw new IllegalArgumentException("Invalid agent generation claim");
                        }
                    }
                    var acceptedGeneration = generationValidator.acceptedLegacyGeneration(agentId, claimedGeneration,
                            claims.getIssuedAt() == null ? null : claims.getIssuedAt().toInstant());
                    if (acceptedGeneration.isEmpty() || !generationValidator.permitsLegacy(agentId)
                            || claims.getExpiration() == null) {
                        SecurityContextHolder.clearContext();
                    } else {
                        var authorities = List.of(new SimpleGrantedAuthority("ROLE_AGENT"));
                        var authentication = new UsernamePasswordAuthenticationToken(agentId, null, authorities);
                        authentication.setDetails(new AgentCredentialContext(agentId, AgentCredentialContext.Kind.LEGACY,
                                acceptedGeneration.getAsLong(), claims.getExpiration().toInstant()));
                        SecurityContextHolder.getContext().setAuthentication(authentication);
                        request.setAttribute(ATTR_AGENT_ID, agentId);
                    }
                } else if (JwtUtils.TOKEN_TYPE_ACCESS.equals(type)) {
                    Long userId = jwtUtils.getUserIdFromToken(token);
                    Long sessionGeneration = jwtUtils.getSessionGeneration(token);
                    var user = userSessions.requireCurrent(userId, sessionGeneration);
                    if (StringUtils.hasText(user.getUsername())) {
                        var authorities = List.of(new SimpleGrantedAuthority("ROLE_USER"));
                        var authentication = new UsernamePasswordAuthenticationToken(userId, user.getUsername(), authorities);
                        SecurityContextHolder.getContext().setAuthentication(authentication);
                        // Ticket issuance binds to the same session identity as this access token.
                        request.setAttribute(ATTR_SESSION_GENERATION, sessionGeneration);
                        request.setAttribute(ATTR_SESSION_EXPIRES_AT,
                                jwtUtils.parseToken(token).getExpiration().toInstant());
                    } else {
                        SecurityContextHolder.clearContext();
                    }
                }
                // refresh tokens fall through unauthenticated
            } catch (DataAccessException databaseFailure) {
                // An unavailable database is an infrastructure failure, not an invalid credential.
                // Falling back to anonymous would turn an outage into a misleading 401/login loop.
                SecurityContextHolder.clearContext();
                log.warn("Authentication database unavailable: {}", databaseFailure.getClass().getSimpleName());
                if (!response.isCommitted()) {
                    response.sendError(HttpServletResponse.SC_SERVICE_UNAVAILABLE);
                }
                return;
            } catch (Exception rejected) {
                // Malformed subject/claims: treat as anonymous rather than 500. Log only the
                // category so token material never reaches the logs.
                SecurityContextHolder.clearContext();
                log.debug("Authentication rejected: {}", rejected.getClass().getSimpleName());
            }
        }

        filterChain.doFilter(request, response);
    }

    private String extractToken(HttpServletRequest request) {
        String bearerToken = request.getHeader("Authorization");
        if (StringUtils.hasText(bearerToken) && bearerToken.startsWith("Bearer ")) {
            return bearerToken.substring(7);
        }
        return null;
    }
}

package com.easyshell.server.security;

import io.jsonwebtoken.Claims;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import jakarta.annotation.PostConstruct;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import javax.crypto.SecretKey;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Date;
import java.util.UUID;

@Component
public class JwtUtils {

    public static final String TOKEN_TYPE_ACCESS = "access";
    public static final String TOKEN_TYPE_REFRESH = "refresh";
    public static final String TOKEN_TYPE_AGENT = "agent";
    public static final String SESSION_GENERATION_CLAIM = "sessionGeneration";

    private static final int MIN_SECRET_BYTES = 32;
    private static final SecureRandom RANDOM = new SecureRandom();

    @Value("${easyshell.auth.jwt-secret}")
    private String jwtSecret;

    @Value("${easyshell.auth.jwt-expire}")
    private long jwtExpire;

    @Value("${easyshell.auth.refresh-expire}")
    private long refreshExpire;

    @Value("${easyshell.auth.agent-token-expire:2592000000}")
    private long agentTokenExpire;

    @PostConstruct
    void validateSecret() {
        if (jwtSecret == null || jwtSecret.getBytes(StandardCharsets.UTF_8).length < MIN_SECRET_BYTES) {
            throw new IllegalStateException(
                    "easyshell.auth.jwt-secret must be set (env JWT_SECRET) and contain at least "
                            + MIN_SECRET_BYTES + " bytes; refusing to start with a weak or default secret");
        }
    }

    private SecretKey getSigningKey() {
        byte[] keyBytes = jwtSecret.getBytes(StandardCharsets.UTF_8);
        return Keys.hmacShaKeyFor(keyBytes);
    }

    /** Legacy fixture support only: tokens without a session generation cannot authenticate. */
    @Deprecated
    public String generateAccessToken(Long userId, String username, String role) {
        return accessToken(userId, username, null);
    }

    public String generateAccessToken(Long userId, String username, long generation) {
        if (generation < 0) throw new IllegalArgumentException("Invalid session generation");
        return accessToken(userId, username, generation);
    }

    private String accessToken(Long userId, String username, Long generation) {
        return Jwts.builder()
                .subject(userId.toString())
                .claim("username", username)
                .claim(SESSION_GENERATION_CLAIM, generation)
                .claim("type", TOKEN_TYPE_ACCESS)
                .id(UUID.randomUUID().toString())
                .issuedAt(new Date())
                .expiration(new Date(System.currentTimeMillis() + jwtExpire))
                .signWith(getSigningKey())
                .compact();
    }

    /** Legacy fixture support only: these refresh tokens cannot be exchanged. */
    @Deprecated
    public String generateRefreshToken(Long userId) {
        return refreshToken(userId, null);
    }

    public String generateRefreshToken(Long userId, long generation) {
        if (generation < 0) throw new IllegalArgumentException("Invalid session generation");
        return refreshToken(userId, generation);
    }

    private String refreshToken(Long userId, Long generation) {
        return Jwts.builder()
                .subject(userId.toString())
                .claim(SESSION_GENERATION_CLAIM, generation)
                .claim("type", TOKEN_TYPE_REFRESH)
                .id(UUID.randomUUID().toString())
                .issuedAt(new Date())
                .expiration(new Date(System.currentTimeMillis() + refreshExpire))
                .signWith(getSigningKey())
                .compact();
    }

    /**
     * Legacy token fixture helper: no {@code host_generation} claim, accepted only while the
     * identity is still at generation 1 and the token predates the compatibility cutoff.
     * Production issuance uses {@link #generateAgentToken(String, long)}.
     */
    @Deprecated
    public String generateAgentToken(String agentId) {
        return agentToken(agentId, null);
    }

    /**
     * Agent credentials carry the host generation they were issued for. A token signed
     * before a retirement can no longer authenticate after the identity is reactivated with
     * a higher generation.
     */
    public String generateAgentToken(String agentId, long generation) {
        if (agentId == null || agentId.isBlank() || agentId.length() > 64 || generation <= 0) {
            throw new IllegalArgumentException("Invalid agent token identity");
        }
        return agentToken(agentId, generation);
    }

    private String agentToken(String agentId, Long generation) {
        var builder = Jwts.builder()
                .subject(agentId)
                .claim("type", TOKEN_TYPE_AGENT)
                .id(UUID.randomUUID().toString())
                .issuedAt(new Date())
                .expiration(new Date(System.currentTimeMillis() + agentTokenExpire))
                .signWith(getSigningKey());
        if (generation != null) {
            builder.claim(AgentCredentialGenerationValidator.GENERATION_CLAIM, generation);
        }
        return builder.compact();
    }

    /** Only trusted issuance services should call this after verifying the agent's proof. */
    public String generateBoundAgentToken(String agentId, long generation) {
        if (agentId == null || agentId.isBlank() || agentId.length() > 64 || generation <= 0) {
            throw new IllegalArgumentException("Invalid bound agent identity");
        }
        return Jwts.builder()
                .subject(agentId)
                .claim("type", AgentCredentialGenerationValidator.TOKEN_TYPE_BOUND_AGENT)
                .claim(AgentCredentialGenerationValidator.GENERATION_CLAIM, generation)
                .id(UUID.randomUUID().toString())
                .issuedAt(new Date())
                .expiration(new Date(System.currentTimeMillis() + agentTokenExpire))
                .signWith(getSigningKey())
                .compact();
    }

    public Claims parseToken(String token) {
        return Jwts.parser()
                .verifyWith(getSigningKey())
                .build()
                .parseSignedClaims(token)
                .getPayload();
    }

    public boolean validateToken(String token) {
        try {
            parseToken(token);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    public String getTokenType(String token) {
        return parseToken(token).get("type", String.class);
    }

    public String getTokenId(String token) {
        return parseToken(token).getId();
    }

    public Long getSessionGeneration(String token) {
        Object value = parseToken(token).get(SESSION_GENERATION_CLAIM);
        if (!(value instanceof Integer || value instanceof Long)) return null;
        long generation = ((Number) value).longValue();
        return generation >= 0 ? generation : null;
    }

    public Long getUserIdFromToken(String token) {
        return Long.parseLong(parseToken(token).getSubject());
    }

    public String getRoleFromToken(String token) {
        return parseToken(token).get("role", String.class);
    }

    public long getJwtExpire() {
        return jwtExpire;
    }

    public long getRefreshExpire() {
        return refreshExpire;
    }
}

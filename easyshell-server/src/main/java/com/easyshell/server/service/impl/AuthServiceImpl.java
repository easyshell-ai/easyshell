package com.easyshell.server.service.impl;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.dto.LoginRequest;
import com.easyshell.server.model.dto.LoginResponse;
import com.easyshell.server.model.entity.User;
import com.easyshell.server.model.vo.UserVO;
import com.easyshell.server.repository.UserRepository;
import com.easyshell.server.repository.UserRefreshGenerationRepository;
import com.easyshell.server.security.LiteUserAccess;
import com.easyshell.server.service.AuditLogService;
import com.easyshell.server.service.LoginFailureAudit;
import com.easyshell.server.security.JwtUtils;
import com.easyshell.server.security.LoginThrottle;
import com.easyshell.server.security.RefreshTokenStore;
import com.easyshell.server.service.AuthService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.LocalDateTime;

@Slf4j
@Service
@RequiredArgsConstructor
public class AuthServiceImpl implements AuthService {

    private static final int MAX_USERNAME_LENGTH = 64;
    private static final int MAX_PASSWORD_LENGTH = 128;

    private final UserRepository userRepository;
    private final PasswordEncoder passwordEncoder;
    private final JwtUtils jwtUtils;
    private final RefreshTokenStore refreshTokenStore;
    private final UserRefreshGenerationRepository generations;
    private final LiteUserAccess userAccess;
    private final AuditLogService audit;
    private final LoginFailureAudit failureAudit;
    private final LoginThrottle loginThrottle;

    @Override
    @Transactional
    public LoginResponse login(LoginRequest request, String sourceIp) {
        String username = request == null ? null : request.getUsername();
        String password = request == null ? null : request.getPassword();
        if (username == null || password == null
                || username.length() > MAX_USERNAME_LENGTH || password.length() > MAX_PASSWORD_LENGTH) {
            throw new BusinessException(400, "Invalid username or password");
        }
        String source = sourceIp == null || sourceIp.isBlank() ? "unknown" : sourceIp;

        String throttledLayer = loginThrottle.blockedLayer(username, source);
        if (throttledLayer != null) {
            failureAudit.record(source, "Login throttled");
            throw new BusinessException(429, "Too many failed login attempts, please try again later");
        }
        if (!loginThrottle.tryAcquirePasswordCheck()) {
            loginThrottle.recordThrottled("bcrypt");
            failureAudit.record(source, "Login throttled");
            throw new BusinessException(429, "Too many concurrent login attempts, please try again later");
        }

        try {
            // Read credentials and status only after acquiring the same row lock used by
            // account mutations. Do not load the entity before locking it: an existing
            // persistence-context instance need not be refreshed by a lock query.
            User user = userRepository.findByUsernameForUpdate(username).orElse(null);

            // Always run a BCrypt comparison so that a missing user costs the same as a wrong
            // password; otherwise response timing reveals which usernames exist.
            boolean matches = passwordEncoder.matches(password,
                    user != null ? user.getPassword() : dummyHash());
            if (user == null || !matches) {
                loginThrottle.recordFailure(username, source);
                failureAudit.record(source, "Invalid credentials");
                throw new BusinessException(401, "Invalid username or password");
            }
            if (!Integer.valueOf(1).equals(user.getStatus())) {
                loginThrottle.recordFailure(username, source);
                failureAudit.record(source, "Account unavailable");
                throw new BusinessException(403, "Account is disabled");
            }
            loginThrottle.recordSuccess(username, source);
            user.setLastLoginAt(LocalDateTime.now());
            userRepository.save(user);

            LoginResponse response = issueTokens(user);
            audit.logSync(user.getId(), user.getUsername(), "LOGIN", "USER", user.getId().toString(),
                    "Login successful", source, "SUCCESS");
            return response;
        } finally {
            loginThrottle.releasePasswordCheck();
        }
    }

    private volatile String dummyPasswordHash;

    /** BCrypt hash of a throwaway password, used to equalise login timing. */
    private String dummyHash() {
        if (dummyPasswordHash == null) {
            dummyPasswordHash = passwordEncoder.encode("timing-equalisation-placeholder");
        }
        return dummyPasswordHash;
    }

    private LoginResponse issueTokens(User user) {
        long generation;
        try {
            generation = generations.read(user.getId());
        } catch (IllegalStateException invalidState) {
            throw new BusinessException(401, "User session state unavailable; sign in again after account recovery");
        }
        String accessToken = jwtUtils.generateAccessToken(user.getId(), user.getUsername(), generation);
        String refreshToken = jwtUtils.generateRefreshToken(user.getId(), generation);
        refreshTokenStore.store(user.getId(), jwtUtils.getTokenId(refreshToken),
                Duration.ofMillis(jwtUtils.getRefreshExpire()));
        return LoginResponse.builder()
                .accessToken(accessToken)
                .refreshToken(refreshToken)
                .expiresIn(jwtUtils.getJwtExpire() / 1000)
                .build();
    }

    @Override
    @Transactional
    public LoginResponse refresh(String refreshToken) {
        if (refreshToken == null || refreshToken.isBlank()) {
            throw new BusinessException(401, "Invalid refresh token");
        }
        if (!jwtUtils.validateToken(refreshToken)) {
            throw new BusinessException(401, "Invalid refresh token");
        }

        String type;
        Long userId;
        String tokenId;
        Long generation;
        try {
            type = jwtUtils.getTokenType(refreshToken);
            userId = jwtUtils.getUserIdFromToken(refreshToken);
            tokenId = jwtUtils.getTokenId(refreshToken);
            generation = jwtUtils.getSessionGeneration(refreshToken);
        } catch (Exception e) {
            throw new BusinessException(401, "Invalid refresh token");
        }

        // Only dedicated refresh tokens may be used here - an access token must never work.
        if (!JwtUtils.TOKEN_TYPE_REFRESH.equals(type) || userId == null || userId <= 0
                || tokenId == null || tokenId.isBlank() || generation == null) {
            throw new BusinessException(401, "Invalid refresh token");
        }

        User user = userRepository.findByIdForUpdate(userId)
                .orElseThrow(() -> new BusinessException(401, "User not found"));

        if (!Integer.valueOf(1).equals(user.getStatus())) {
            throw new BusinessException(403, "Account is disabled");
        }

        try {
            if (generations.read(userId) != generation) {
                throw new BusinessException(401, "User session is no longer valid");
            }
        } catch (IllegalStateException invalidState) {
            throw new BusinessException(401, "User session is no longer valid");
        }

        // Rotation + replay detection: the presented token must still be registered.
        if (!refreshTokenStore.consume(userId, tokenId)) {
            log.warn("Refresh token replay or revocation detected for user {}", userId);
            throw new BusinessException(401, "Refresh token is no longer valid");
        }

        return issueTokens(user);
    }

    @Override
    public UserVO getCurrentUser(Long userId) {
        User user = userAccess.requireActive(userId);

        return UserVO.builder()
                .id(user.getId())
                .username(user.getUsername())
                .email(user.getEmail())
                .role(UserVO.LITE_ROLE)
                .status(user.getStatus())
                .lastLoginAt(user.getLastLoginAt())
                .createdAt(user.getCreatedAt())
                .build();
    }
}

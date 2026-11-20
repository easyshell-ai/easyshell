package com.easyshell.server.service.impl;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.dto.PasswordResetRequest;
import com.easyshell.server.model.dto.UserCreateRequest;
import com.easyshell.server.model.dto.UserUpdateRequest;
import com.easyshell.server.model.entity.User;
import com.easyshell.server.model.vo.UserVO;
import com.easyshell.server.repository.UserRepository;
import com.easyshell.server.repository.SetupStateRepository;
import com.easyshell.server.repository.UserRefreshGenerationRepository;
import com.easyshell.server.security.AuditUsers;
import com.easyshell.server.security.LiteUserAccess;
import com.easyshell.server.service.AuditLogService;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import com.easyshell.server.security.RefreshTokenStore;
import com.easyshell.server.service.UserService;
import com.easyshell.server.service.UserSessionsRevokedEvent;
import lombok.RequiredArgsConstructor;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

@Service
@RequiredArgsConstructor
public class UserServiceImpl implements UserService {

    private final UserRepository userRepository;
    private final PasswordEncoder passwordEncoder;
    private final RefreshTokenStore refreshTokenStore;
    private final SetupStateRepository setupState;
    private final UserRefreshGenerationRepository generations;
    private final AuditLogService auditLogService;
    private final LiteUserAccess userAccess;
    private final ApplicationEventPublisher events;

    @Override
    public List<UserVO> findAll() {
        return userRepository.findAll().stream()
                .map(this::toVO)
                .toList();
    }

    @Override
    public UserVO findById(Long id) {
        User user = userRepository.findById(id)
                .orElseThrow(() -> new BusinessException(404, "用户不存在"));
        return toVO(user);
    }

    @Override
    @Transactional
    public UserVO create(UserCreateRequest request) {
        requireActor();
        if (!setupState.lock()) throw new BusinessException(409, "请先完成系统初始化");
        userAccess.requireActive(requireActor());
        if (userRepository.existsByUsername(request.getUsername())) {
            throw new BusinessException(400, "用户名已存在");
        }

        User user = new User();
        user.setUsername(request.getUsername());
        user.setPassword(passwordEncoder.encode(request.getPassword()));
        user.setEmail(request.getEmail());
        user.setRole("viewer");
        user.setStatus(1);

        user = userRepository.saveAndFlush(user);
        generations.initialize(user.getId());
        audit("CREATE_USER", user.getId());
        return toVO(user);
    }

    @Override
    @Transactional
    public UserVO update(Long id, UserUpdateRequest request) {
        requireActor();
        setupState.lock();
        userAccess.requireActive(requireActor());
        User user = userRepository.findByIdForUpdate(id)
                .orElseThrow(() -> new BusinessException(404, "用户不存在"));

        if (request.getEmail() != null) {
            user.setEmail(request.getEmail());
        }
        if (request.getStatus() != null && request.getStatus() != 0 && request.getStatus() != 1)
            throw new BusinessException(400, "账号状态只能为启用或停用");
        if (request.getStatus() != null && !request.getStatus().equals(user.getStatus())) {
            if (request.getStatus() == 0) requireCanDisable(user);
            generations.increment(id);
            events.publishEvent(new UserSessionsRevokedEvent(id));
            user.setStatus(request.getStatus());
            // A disabled account must not keep working refresh tokens
            refreshTokenStore.revokeAllForUser(id);
        }

        user = userRepository.save(user);
        audit("UPDATE_USER", id);
        return toVO(user);
    }

    @Override
    @Transactional
    public void delete(Long id) {
        requireActor();
        setupState.lock();
        userAccess.requireActive(requireActor());
        User user = userRepository.findByIdForUpdate(id)
                .orElseThrow(() -> new BusinessException(404, "用户不存在"));

        // Retain the immutable identity and all historical references.
        requireCanDisable(user);
        generations.increment(id);
        events.publishEvent(new UserSessionsRevokedEvent(id));
        user.setStatus(0);
        userRepository.save(user);
        refreshTokenStore.revokeAllForUser(id);
        audit("DELETE_USER", id);
    }

    @Override
    @Transactional
    public void resetPassword(Long id, PasswordResetRequest request) {
        requireActor();
        setupState.lock();
        userAccess.requireActive(requireActor());
        User user = userRepository.findByIdForUpdate(id)
                .orElseThrow(() -> new BusinessException(404, "用户不存在"));
        user.setPassword(passwordEncoder.encode(request.getNewPassword()));
        generations.increment(id);
        events.publishEvent(new UserSessionsRevokedEvent(id));
        userRepository.save(user);
        // Password change invalidates every previously issued refresh token
        refreshTokenStore.revokeAllForUser(id);
        audit("RESET_PASSWORD", id);
    }

    private void requireCanDisable(User user) {
        if (user.getId().equals(requireActor()))
            throw new BusinessException(400, "不能停用或删除当前登录账号");
        if (Integer.valueOf(1).equals(user.getStatus()) && setupState.lockEnabledUserIds().size() <= 1)
            throw new BusinessException(400, "必须保留至少一个有效账号");
    }

    private Long requireActor() {
        Long id = AuditUsers.id(SecurityContextHolder.getContext().getAuthentication());
        if (id == null) throw new BusinessException(401, "请使用有效账号登录");
        return id;
    }

    private void audit(String action, Long target) {
        var auth = SecurityContextHolder.getContext().getAuthentication();
        String ip = RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attrs
                ? attrs.getRequest().getRemoteAddr() : null;
        auditLogService.logSync(requireActor(), AuditUsers.name(auth), action, "user",
                target.toString(), null, ip, "success");
    }

    private UserVO toVO(User user) {
        return UserVO.builder()
                .id(user.getId())
                .username(user.getUsername())
                .email(user.getEmail())
                .role(user.getRole())
                .status(user.getStatus())
                .lastLoginAt(user.getLastLoginAt())
                .createdAt(user.getCreatedAt())
                .build();
    }
}

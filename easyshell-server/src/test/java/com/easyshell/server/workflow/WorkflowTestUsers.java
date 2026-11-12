package com.easyshell.server.workflow;

import com.easyshell.server.model.entity.User;
import com.easyshell.server.security.LiteUserAccess;
import org.springframework.test.util.ReflectionTestUtils;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/** Explicit active execution account fixture for manually assembled workflow services. */
public final class WorkflowTestUsers {
    private WorkflowTestUsers() {}
    public static String sha256(String value) {
        try {
            return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException impossible) { throw new AssertionError(impossible); }
    }
    public static <T> T active(T service) {
        LiteUserAccess users = mock(LiteUserAccess.class);
        lenient().when(users.requireActive(org.mockito.ArgumentMatchers.<Long>any())).thenAnswer(call -> {
            Long id = call.getArgument(0);
            if (id == null || id <= 0) throw new IllegalArgumentException("invalid test execution account");
            User user = new User(); user.setId(id); user.setUsername("user-" + id); user.setStatus(1);
            return user;
        });
        ReflectionTestUtils.setField(service,
                service instanceof com.easyshell.server.workflow.engine.WorkflowEngine ? "executionUsers"
                        : service instanceof com.easyshell.server.service.impl.TaskServiceImpl ? "liteUsers" : "users", users);
        return service;
    }
}

package com.easyshell.server.controller;

import com.easyshell.server.common.exception.GlobalExceptionHandler;
import com.easyshell.server.model.vo.UserDirectoryVO;
import com.easyshell.server.security.AccountAdminGuard;
import com.easyshell.server.security.SetupTokenVerifier;
import com.easyshell.server.service.AuditLogService;
import com.easyshell.server.service.UserService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class UserDirectoryTest {

    private final UserService users = mock(UserService.class);
    private final AuditLogService audit = mock(AuditLogService.class);

    @AfterEach
    void clear() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void anyAuthenticatedAccountReadsOnlyActiveIdsAndUsernames() throws Exception {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(42L, "ordinary-account"));
        when(users.findDirectory()).thenReturn(List.of(
                UserDirectoryVO.builder().id(3L).username("active-user").status(1).build(),
                UserDirectoryVO.builder().id(4L).username("another-active").status(1).build()));

        mvc().perform(get("/api/v1/user/directory"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(2))
                .andExpect(jsonPath("$.data[0].id").value(3))
                .andExpect(jsonPath("$.data[0].username").value("active-user"))
                .andExpect(jsonPath("$.data[0].status").value(1))
                .andExpect(jsonPath("$.data[0].email").doesNotExist())
                .andExpect(jsonPath("$.data[0].role").doesNotExist())
                .andExpect(jsonPath("$.data[0].lastLoginAt").doesNotExist());

        verify(users).findDirectory();
        verify(users, never()).findById(anyLong());
        verify(users, never()).findAll();
        verifyNoInteractions(audit);
    }

    private MockMvc mvc() {
        var guard = new AccountAdminGuard(new SetupTokenVerifier("synthetic-installation-token"),
                audit, new AtomicLong(0)::get);
        return MockMvcBuilders.standaloneSetup(new UserController(users, guard))
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();
    }
}

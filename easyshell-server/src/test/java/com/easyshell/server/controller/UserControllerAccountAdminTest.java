package com.easyshell.server.controller;

import com.easyshell.server.common.exception.GlobalExceptionHandler;
import com.easyshell.server.model.vo.UserDirectoryVO;
import com.easyshell.server.model.vo.UserVO;
import com.easyshell.server.security.AccountAdminGuard;
import com.easyshell.server.security.SetupTokenVerifier;
import com.easyshell.server.service.AuditLogService;
import com.easyshell.server.service.UserService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class UserControllerAccountAdminTest {

    private static final String TOKEN = "synthetic-installation-token";

    private final UserService users = mock(UserService.class);
    private final AuditLogService audit = mock(AuditLogService.class);

    @AfterEach
    void clear() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void everyAccountAdministrationEndpointRequiresTheSetupToken() throws Exception {
        authenticate();
        var mvc = mvc(TOKEN);

        for (var request : List.of(
                get("/api/v1/user/list"),
                get("/api/v1/user/7"),
                post("/api/v1/user").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"new-user\",\"password\":\"synthetic-password\"}"),
                put("/api/v1/user/7").contentType(MediaType.APPLICATION_JSON).content("{\"email\":\"a@example.test\"}"),
                delete("/api/v1/user/7"),
                put("/api/v1/user/7/password").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"newPassword\":\"synthetic-password\"}"))) {
            mvc.perform(request).andExpect(status().isForbidden());
        }
        verifyNoInteractions(users);
    }

    @Test
    void validTokenAllowsEveryAccountAdministrationEndpoint() throws Exception {
        authenticate();
        UserVO user = UserVO.builder().id(7L).username("target").role("user").status(1).build();
        when(users.findAll()).thenReturn(List.of(user));
        when(users.findById(7L)).thenReturn(user);
        when(users.create(any())).thenReturn(user);
        when(users.update(eq(7L), any())).thenReturn(user);
        var mvc = mvc(TOKEN);

        mvc.perform(get("/api/v1/user/list").header(AccountAdminGuard.HEADER, TOKEN))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data[0].role").value("user"));
        mvc.perform(get("/api/v1/user/7").header(AccountAdminGuard.HEADER, TOKEN))
                .andExpect(status().isOk());
        mvc.perform(post("/api/v1/user").header(AccountAdminGuard.HEADER, TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"new-user\",\"password\":\"synthetic-password\"}"))
                .andExpect(status().isOk());
        mvc.perform(put("/api/v1/user/7").header(AccountAdminGuard.HEADER, TOKEN)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"email\":\"a@example.test\"}"))
                .andExpect(status().isOk());
        mvc.perform(delete("/api/v1/user/7").header(AccountAdminGuard.HEADER, TOKEN))
                .andExpect(status().isOk());
        mvc.perform(put("/api/v1/user/7/password").header(AccountAdminGuard.HEADER, TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"newPassword\":\"synthetic-password\"}"))
                .andExpect(status().isOk());

        verify(users).findAll();
        verify(users).findById(7L);
        verify(users).create(any());
        verify(users).update(eq(7L), any());
        verify(users).delete(7L);
        verify(users).resetPassword(eq(7L), any());
    }

    @Test
    void missingDeploymentTokenReturns503() throws Exception {
        authenticate();
        mvc("").perform(get("/api/v1/user/list")
                        .header(AccountAdminGuard.HEADER, TOKEN))
                .andExpect(status().isServiceUnavailable());
        verifyNoInteractions(users);
    }

    @Test
    void wrongTokenReturns403AndWritesDeniedAuditWithoutTheToken() throws Exception {
        authenticate();
        mvc(TOKEN).perform(get("/api/v1/user/list")
                        .header(AccountAdminGuard.HEADER, "wrong-value"))
                .andExpect(status().isForbidden());

        ArgumentCaptor<String> detail = ArgumentCaptor.forClass(String.class);
        verify(audit).logSync(eq(9L), eq("actor"), eq("ACCOUNT_ADMIN_DENIED"), eq("user"),
                isNull(), detail.capture(), any(), eq("denied"));
        assertFalse(detail.getValue().contains("wrong-value"));
        assertFalse(detail.getValue().contains(TOKEN));
        verifyNoInteractions(users);
    }

    @Test
    void anonymousControllerCallIs401EvenWithTheToken() throws Exception {
        mvc(TOKEN).perform(get("/api/v1/user/list")
                        .header(AccountAdminGuard.HEADER, TOKEN))
                .andExpect(status().isUnauthorized());
        verifyNoInteractions(users, audit);
    }

    @Test
    void directoryIsReadableWithoutAdministrationTokenAndWinsOverTheIdMapping() throws Exception {
        authenticate();
        when(users.findDirectory()).thenReturn(List.of(
                UserDirectoryVO.builder().id(3L).username("active-user").status(1).build()));
        var mvc = mvc(TOKEN);

        mvc.perform(get("/api/v1/user/directory"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].id").value(3))
                .andExpect(jsonPath("$.data[0].username").value("active-user"))
                .andExpect(jsonPath("$.data[0].status").value(1))
                .andExpect(jsonPath("$.data[0].email").doesNotExist())
                .andExpect(jsonPath("$.data[0].role").doesNotExist());

        verify(users).findDirectory();
        verify(users, never()).findById(anyLong());
        verifyNoInteractions(audit);
    }

    private MockMvc mvc(String token) {
        var guard = new AccountAdminGuard(new SetupTokenVerifier(token), audit, new AtomicLong(0)::get);
        return MockMvcBuilders.standaloneSetup(new UserController(users, guard))
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();
    }

    private static void authenticate() {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(9L, "actor"));
    }
}

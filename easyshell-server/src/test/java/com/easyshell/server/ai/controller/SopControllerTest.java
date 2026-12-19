package com.easyshell.server.ai.controller;

import com.easyshell.server.ai.model.entity.AiSopTemplate;
import com.easyshell.server.ai.repository.AiSopTemplateRepository;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.common.exception.GlobalExceptionHandler;
import com.easyshell.server.model.entity.User;
import com.easyshell.server.repository.UserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.List;
import java.util.Optional;
import java.util.Map;
import com.easyshell.server.ai.repository.KnowledgePages;
import org.springframework.data.domain.PageRequest;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@ExtendWith(MockitoExtension.class)
class SopControllerTest {
    @Mock AiSopTemplateRepository repository;
    @Mock UserRepository users;
    @Mock KnowledgePages pages;
    SopController controller;
    Authentication auth;
    User user;

    @BeforeEach
    void setUp() {
        controller = new SopController(repository, users, pages);
        auth = new UsernamePasswordAuthenticationToken(1L, "", List.of(new SimpleGrantedAuthority("ROLE_super_admin")));
        user = new User();
        user.setId(1L);
        user.setRole("viewer");
    }

    void validUser() { when(users.findById(1L)).thenReturn(Optional.of(user)); }
    AiSopTemplate sop(Long owner) { return AiSopTemplate.builder().id(7L).userId(owner).title("old").confidence(0.5).build(); }

    @Test
    void listFiltersBeforePaginationAndCategory() {
        validUser();
        controller.list("ops", 1, 500, "confidence", auth, Map.of());
        verify(pages).procedures(1L, "ops", false, PageRequest.of(1, 100), Map.of());
        controller.list(null, 0, 30, "recent", auth, Map.of());
        verify(pages).procedures(1L, null, true, PageRequest.of(0, 30), Map.of());
        verifyNoInteractions(repository);
    }

    @Test
    void ownerCanReadUpdateAndDeleteButCannotTransferOwnership() {
        validUser();
        AiSopTemplate own = sop(1L);
        when(repository.findById(7L)).thenReturn(Optional.of(own));
        when(repository.save(any())).thenAnswer(inv -> inv.getArgument(0));
        assertThat(controller.getById(7L, auth).getData()).isSameAs(own);
        AiSopTemplate request = sop(2L); request.setStepsJson("new steps");
        controller.update(7L, request, auth);
        assertThat(own.getUserId()).isEqualTo(1L);
        assertThat(own.getStepsJson()).isEqualTo("new steps");
        controller.delete(7L, auth);
        verify(repository).deleteById(7L);
    }

    @Test
    void otherUsersPrivateSopDeniedEvenToCurrentSuperAdmin() {
        user.setRole("super_admin"); validUser();
        AiSopTemplate other = sop(2L);
        when(repository.findById(7L)).thenReturn(Optional.of(other));
        assertThatThrownBy(() -> controller.getById(7L,auth)).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> controller.update(7L,sop(1L),auth)).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> controller.delete(7L,auth)).isInstanceOf(BusinessException.class);
        verify(repository, never()).save(any());
        verify(repository, never()).deleteById(anyLong());
    }

    @Test
    void globalReadableButWritesRequireCurrentDatabaseSuperAdmin() {
        validUser();
        AiSopTemplate global = sop(null);
        when(repository.findById(7L)).thenReturn(Optional.of(global));
        assertThat(controller.getById(7L, auth).getData()).isSameAs(global);
        assertThatThrownBy(() -> controller.update(7L, sop(1L), auth)).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> controller.delete(7L, auth)).isInstanceOf(BusinessException.class);
        verify(repository, never()).deleteById(7L);
    }

    @Test
    void retiredExtractionChecksCurrentUserBeforeReturningGoneWithoutAccessingTemplates() throws Exception {
        var mvc = MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(new GlobalExceptionHandler()).build();
        mvc.perform(post("/api/sop/extract")).andExpect(status().isForbidden());
        validUser();
        user.setStatus(0);
        mvc.perform(post("/api/sop/extract").principal(auth)).andExpect(status().isForbidden());
        user.setStatus(1);
        mvc.perform(post("/api/sop/extract").principal(auth))
                .andExpect(status().isGone())
                .andExpect(jsonPath("$.code").value(410))
                .andExpect(jsonPath("$.errorCode").value("SOP_EXTRACTION_RETIRED"));
        verifyNoInteractions(repository);
    }

    @Test
    void disabledMissingAndUntrustedPrincipalsFailClosed() {
        assertThatThrownBy(() -> controller.list(null, 0, 20, "confidence", null, Map.of())).isInstanceOf(BusinessException.class);
        Authentication unauthenticated = new UsernamePasswordAuthenticationToken(1L, "");
        assertThatThrownBy(() -> controller.list(null, 0, 20, "confidence", unauthenticated, Map.of())).isInstanceOf(BusinessException.class);
        Authentication stringPrincipal = new UsernamePasswordAuthenticationToken("1", "", List.of());
        assertThatThrownBy(() -> controller.list(null, 0, 20, "confidence", stringPrincipal, Map.of())).isInstanceOf(BusinessException.class);
        when(users.findById(1L)).thenReturn(Optional.empty(), Optional.of(user));
        assertThatThrownBy(() -> controller.getById(7L, auth)).isInstanceOf(BusinessException.class);
        user.setStatus(0);
        assertThatThrownBy(() -> controller.delete(7L, auth)).isInstanceOf(BusinessException.class);
        verifyNoInteractions(repository);
    }

    @Test
    void missingSopReturnsFailure() {
        validUser();
        when(repository.findById(7L)).thenReturn(Optional.empty());
        assertThat(controller.getById(7L, auth).getCode()).isNotEqualTo(200);
        assertThat(controller.update(7L, sop(1L), auth).getCode()).isNotEqualTo(200);
        assertThat(controller.delete(7L, auth).getCode()).isNotEqualTo(200);
    }
}

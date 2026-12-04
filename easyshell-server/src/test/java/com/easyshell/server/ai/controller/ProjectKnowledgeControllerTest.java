package com.easyshell.server.ai.controller;

import com.easyshell.server.ai.service.ProjectKnowledgeService;
import com.easyshell.server.model.entity.User;
import com.easyshell.server.security.LiteUserAccess;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.List;

import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class ProjectKnowledgeControllerTest {
    private static final String ROOT = "/api/v1/ai/knowledge";
    private static final String SESSION = ROOT + "/session/s1";
    private final ProjectKnowledgeService knowledge = mock(ProjectKnowledgeService.class);
    private final LiteUserAccess users = mock(LiteUserAccess.class);
    private final UsernamePasswordAuthenticationToken auth =
            UsernamePasswordAuthenticationToken.authenticated(2L, null, List.of());
    private final org.springframework.test.web.servlet.MockMvc mvc =
            MockMvcBuilders.standaloneSetup(new ProjectKnowledgeController(knowledge, users)).build();

    @Test void entriesAreReadOnlyAndHaveNoClusterOnlyEndpoint() throws Exception {
        mvc.perform(get(ROOT).param("workspaceClusterId", "7").principal(auth)).andExpect(status().isNotFound());
        mvc.perform(post(ROOT).principal(auth)).andExpect(status().isNotFound());
        mvc.perform(patch(ROOT + "/note").principal(auth)).andExpect(status().isNotFound());
        mvc.perform(delete(ROOT + "/note").principal(auth)).andExpect(status().isNotFound());
        mvc.perform(post(SESSION + "/entries").principal(auth)).andExpect(status().isMethodNotAllowed());
        mvc.perform(patch(SESSION + "/entries/note").principal(auth)).andExpect(status().isNotFound());
        mvc.perform(delete(SESSION + "/entries/note").principal(auth)).andExpect(status().isNotFound());
        verifyNoInteractions(knowledge);

        var user = new User();
        user.setId(2L);
        when(users.requireActive(auth)).thenReturn(user);
        when(knowledge.listForSession("s1", 2L)).thenReturn(List.of());
        mvc.perform(get(SESSION + "/entries").param("workspaceClusterId", "99").principal(auth))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data").isEmpty());
        verify(knowledge).listForSession("s1", 2L);
    }
}

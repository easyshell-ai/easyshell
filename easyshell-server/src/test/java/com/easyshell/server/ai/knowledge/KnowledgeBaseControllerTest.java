package com.easyshell.server.ai.knowledge;

import com.easyshell.server.model.entity.User;
import com.easyshell.server.security.LiteUserAccess;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.List;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class KnowledgeBaseControllerTest {
    private final KnowledgeBaseService knowledge = mock(KnowledgeBaseService.class);
    private final LiteUserAccess users = mock(LiteUserAccess.class);
    private final UsernamePasswordAuthenticationToken actor =
            new UsernamePasswordAuthenticationToken(7L, null, List.of());
    private MockMvc mvc;

    @BeforeEach
    void setup() {
        User user = new User();
        user.setId(7L);
        when(users.requireActive(actor)).thenReturn(user);
        mvc = MockMvcBuilders.standaloneSetup(new KnowledgeBaseController(knowledge, users)).build();
    }

    @Test
    void patchBindsExplicitNullAndMissingFieldsDifferently() throws Exception {
        when(knowledge.updateBase(eq(7L), eq("base"), any())).thenAnswer(call -> {
            var patch = call.getArgument(2, KnowledgeBaseService.BasePatch.class);
            return new KnowledgeBaseService.BaseView("base", "USER", 7L,
                    field(patch, "name", String.class),
                    field(patch, "descriptionPresent", Boolean.class) ? null : "Existing description",
                    false, false, List.of("expert"), 0, 1, null, null);
        });
        mvc.perform(patch("/api/v1/knowledge/bases/base").principal(actor)
                        .contentType("application/json").content("{\"name\":\"Renamed\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.name").value("Renamed"))
                .andExpect(jsonPath("$.data.description").value("Existing description"));
        mvc.perform(patch("/api/v1/knowledge/bases/base").principal(actor)
                        .contentType("application/json").content("{\"description\":null}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.description").doesNotExist());
    }

    private static <T> T field(Object target, String name, Class<T> type) {
        return type.cast(org.springframework.test.util.ReflectionTestUtils.getField(target, name));
    }

    @Test
    void listingPassesTheOptionalQueryWithTheAuthenticatedOwner() throws Exception {
        when(knowledge.listEntriesPage(7L, "base", 1, 2, "match")).thenReturn(
                new KnowledgeBaseService.EntryPage(List.of(), 1, 2, 3, 2));
        mvc.perform(get("/api/v1/knowledge/bases/base/entries").principal(actor)
                        .param("page", "1").param("size", "2").param("query", "match"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.total").value(3));
    }

    @Test
    void searchUsesTheAuthenticatedOwnerWithoutAnAgentContext() throws Exception {
        when(knowledge.search(7L, null, "policy", "kb_personal", 5)).thenReturn(List.of(
                new KnowledgeBaseService.SearchHit("kb_personal", "Runbook", "entry", "Policy", null, "Match here", 5)));
        mvc.perform(get("/api/v1/knowledge/search").principal(actor)
                        .param("query", "policy").param("knowledgeBaseId", "kb_personal")
                        .param("userId", "8").param("agentKey", "operations"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].entryId").value("entry"))
                .andExpect(jsonPath("$.data[0].snippet").value("Match here"));
    }
}

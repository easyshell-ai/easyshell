package com.easyshell.server.ai.controller;

import com.easyshell.server.ai.service.AiChatQuestionService;
import com.easyshell.server.security.LiteUserAccess;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class AiChatQuestionControllerTest {
    @Test
    void historyRemainsAListAndForwardsTheExactEarlierCursorAndActor() throws Exception {
        var questions = mock(AiChatQuestionService.class);
        var mvc = MockMvcBuilders.standaloneSetup(new AiChatQuestionController(questions, mock(LiteUserAccess.class)))
                .build();
        var auth = new UsernamePasswordAuthenticationToken(7L, null);
        var path = "/api/v1/ai/chat/questions/history";
        var timestamp = "2026-10-25T01:30:02.123456Z";

        mvc.perform(get(path).principal(auth).param("sessionId", "root"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data").isArray());
        verify(questions).history("root", 7L, true, null, null);
        mvc.perform(get(path).principal(auth).param("sessionId", "root").param("includeDescendants", "false")
                        .param("beforeCreatedAt", timestamp).param("beforeId", "q1"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data").isArray());
        verify(questions).history("root", 7L, false, timestamp, "q1");
    }
}

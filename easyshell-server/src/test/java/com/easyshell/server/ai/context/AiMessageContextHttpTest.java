package com.easyshell.server.ai.context;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.common.exception.GlobalExceptionHandler;
import com.easyshell.server.model.entity.User;
import com.easyshell.server.repository.UserRepository;
import com.easyshell.server.security.LiteUserAccess;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import java.util.List;
import java.util.Optional;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** Real MVC routing/JSON/authentication boundary; service/DB lifecycle is tested separately. */
class AiMessageContextHttpTest {
    final AiMessageContextService service = mock(AiMessageContextService.class);
    final UserRepository accounts = mock(UserRepository.class);
    MockMvc mvc;

    @BeforeEach void setup() {
        var user = new User(); user.setId(2L); user.setStatus(1);
        when(accounts.findById(2L)).thenReturn(Optional.of(user));
        mvc = MockMvcBuilders.standaloneSetup(new AiMessageContextController(service, new LiteUserAccess(accounts)))
                .setControllerAdvice(new GlobalExceptionHandler()).build();
    }

    @Test void endpointsExposeFixedJsonContractAndForwardForkKey() throws Exception {
        var auth = new UsernamePasswordAuthenticationToken(2L, "unused", List.of());
        when(service.read("source", 2L, null)).thenReturn(new AiMessageContextService.ContextView(
                "source", 4, null, null, null, true, List.of(), List.of(), false, false, null, null, null, 4L));
        mvc.perform(get("/api/v1/ai/chat/context/source").principal(auth))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.revision").value(4))
                .andExpect(jsonPath("$.data.externalOperationsReverted").value(false))
                .andExpect(jsonPath("$.data.activeMessages").isArray());
        when(service.fork(eq("source"), any(), eq("fork-idempotency-123"), eq(2L), anyString()))
                .thenReturn(new AiMessageContextService.ForkView("fork", 0, "source", 8L, "THROUGH", false));
        mvc.perform(post("/api/v1/ai/chat/context/source/fork").principal(auth)
                .header("Idempotency-Key", "fork-idempotency-123").contentType("application/json")
                .content("{\"messageId\":8,\"boundary\":\"THROUGH\",\"expectedRevision\":4}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.sessionId").value("fork"))
                .andExpect(jsonPath("$.data.branchSourceSessionId").value("source"));
        verify(service).fork(eq("source"), eq(new AiMessageContextRequests.ForkRequest(
                8, AiMessageContextRequests.Boundary.THROUGH, 4)), eq("fork-idempotency-123"), eq(2L), anyString());
    }

    @Test void anonymousAndAgentRequestsReturn401AndBusyReturns409() throws Exception {
        mvc.perform(get("/api/v1/ai/chat/context/source")).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/v1/ai/chat/context/source").principal(
                new UsernamePasswordAuthenticationToken("agent:identity", "unused", List.of())))
                .andExpect(status().isUnauthorized());
        when(service.restore(eq("source"), any(), eq(2L), anyString()))
                .thenThrow(new BusinessException(409, "Session has an unfinished run"));
        mvc.perform(post("/api/v1/ai/chat/context/source/restore")
                .principal(new UsernamePasswordAuthenticationToken(2L, "unused", List.of()))
                .contentType("application/json").content("{\"expectedRevision\":4}"))
                .andExpect(status().isConflict());
    }

    @Test void unknownBoundaryReturns400InsteadOfGlobal500() throws Exception {
        mvc.perform(post("/api/v1/ai/chat/context/source/fork")
                .principal(new UsernamePasswordAuthenticationToken(2L, "unused", List.of()))
                .contentType("application/json")
                .content("{\"messageId\":8,\"boundary\":\"INVALID\",\"expectedRevision\":4}"))
                .andExpect(status().isBadRequest());
        verifyNoInteractions(service);
    }
}

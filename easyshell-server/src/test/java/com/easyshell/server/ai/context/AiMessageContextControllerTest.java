package com.easyshell.server.ai.context;

import com.easyshell.server.ai.security.AiSessionAccess;
import com.easyshell.server.ai.repository.AiChatSessionRepository;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.entity.User;
import com.easyshell.server.repository.UserRepository;
import com.easyshell.server.security.LiteUserAccess;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import java.util.List;
import java.util.Optional;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class AiMessageContextControllerTest {
    final AiMessageContextService service = mock(AiMessageContextService.class);
    final UserRepository accounts = mock(UserRepository.class);
    final LiteUserAccess users = new LiteUserAccess(accounts);
    final AiMessageContextController controller = new AiMessageContextController(service, users);

    @Test void allEndpointsRejectAnonymousDisabledAndAgentPrincipals() {
        var disabled = new User(); disabled.setId(3L); disabled.setStatus(0);
        when(accounts.findById(3L)).thenReturn(Optional.of(disabled));
        for (Authentication auth : new Authentication[]{null, auth(3L), auth("agent:identity")}) {
            assertThrows(BusinessException.class, () -> controller.read("s", null, auth));
            assertThrows(BusinessException.class, () -> controller.revert("s",
                    new AiMessageContextRequests.RevertRequest(1, 0), auth, new MockHttpServletRequest()));
            assertThrows(BusinessException.class, () -> controller.restore("s",
                    new AiMessageContextRequests.RevisionRequest(0), auth, new MockHttpServletRequest()));
            assertThrows(BusinessException.class, () -> controller.fork("s",
                    new AiMessageContextRequests.ForkRequest(1, AiMessageContextRequests.Boundary.BEFORE, 0),
                    "idempotency-key-123", auth, new MockHttpServletRequest()));
        }
        verifyNoInteractions(service);
    }

    @Test void activeUserActorIsPassedToEveryEndpointWithoutOwnerOrRoleRestriction() {
        var user = new User(); user.setId(2L); user.setStatus(1);
        when(accounts.findById(2L)).thenReturn(Optional.of(user));
        var auth = auth(2L);
        var http = new MockHttpServletRequest(); http.setRemoteAddr("127.0.0.2");
        controller.read("source", 8L, auth);
        controller.revert("source", new AiMessageContextRequests.RevertRequest(1, 0), auth, http);
        controller.restore("source", new AiMessageContextRequests.RevisionRequest(0), auth, http);
        controller.fork("source", new AiMessageContextRequests.ForkRequest(1,
                AiMessageContextRequests.Boundary.BEFORE, 0), "idempotency-key-123", auth, http);
        verify(service).read("source", 2L, 8L);
        verify(service).revert(eq("source"), any(), eq(2L), eq("127.0.0.2"));
        verify(service).restore(eq("source"), any(), eq(2L), eq("127.0.0.2"));
        verify(service).fork(eq("source"), any(), eq("idempotency-key-123"), eq(2L), eq("127.0.0.2"));
    }

    private Authentication auth(Object principal) {
        return new UsernamePasswordAuthenticationToken(principal, "unused", List.of());
    }
}

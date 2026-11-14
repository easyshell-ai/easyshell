package com.easyshell.server.ai.security;

import com.easyshell.server.ai.repository.AiChatSessionRepository;
import com.easyshell.server.ai.resource.ResourceAgentService;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.security.LiteUserAccess;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Optional;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class AiLegacySessionFenceTest {
    @ParameterizedTest @ValueSource(strings = {"group", "schema", "enabled", "archived", "unknown"})
    void allLegacyGuardsRejectButHistoricalReadAllowsOtherActiveUser(String kind) {
        var sessions = mock(AiChatSessionRepository.class);
        var users = mock(LiteUserAccess.class);
        var resources = mock(ResourceAgentService.class);
        var access = new AiSessionAccess(sessions, users, resources);
        var direct = new com.easyshell.server.ai.model.entity.AiChatSession(); direct.setId("s");
        var global = new ChatAdmission.GlobalChat(direct);
        var fenced = AiLegacySessionWriterTest.fenced(kind);
        when(sessions.findById("s")).thenReturn(Optional.of(fenced));
        assertThat(access.requireReadable("s", 2L)).isSameAs(fenced);
        assertThatThrownBy(() -> access.requireChatContext("s", null, null, 2L, "ip"))
                .isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> access.requireRunnable("s", 2L)).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> access.requireChat("s", null, 2L)).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> access.requireBackgroundRunnable("s")).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> access.revalidateChatContext(global, 2L, "ip")).isInstanceOf(BusinessException.class);
        verifyNoInteractions(resources);
    }
}

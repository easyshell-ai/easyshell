package com.easyshell.server.ai.controller;

import com.easyshell.server.ai.context.ChatContextCompactionService;
import com.easyshell.server.ai.model.vo.AiChatCompactionVO;
import com.easyshell.server.ai.model.vo.AiChatMessagePageVO;
import com.easyshell.server.ai.repository.AiIterationMessageRepository;
import com.easyshell.server.ai.service.AiChatService;
import com.easyshell.server.ai.service.AiChatSnapshotService;
import com.easyshell.server.ai.service.AiChatSubmissionService;
import com.easyshell.server.ai.service.AiExecutionService;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.common.result.R;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.core.Authentication;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class AiChatControllerCompactionTest {

    private final AiChatService chat = mock(AiChatService.class);
    private final ChatContextCompactionService compaction = mock(ChatContextCompactionService.class);
    private final AiChatController controller = new AiChatController(chat,
            mock(AiExecutionService.class), mock(com.easyshell.server.ai.orchestrator.PlanConfirmationManager.class),
            mock(com.easyshell.server.ai.orchestrator.PlatformOperationConfirmationManager.class),
            mock(AiIterationMessageRepository.class), mock(AiChatSubmissionService.class),
            mock(AiChatSnapshotService.class));
    private final Authentication auth = new UsernamePasswordAuthenticationToken(1L, "n");

    @BeforeEach
    void setUp() {
        ReflectionTestUtils.setField(controller, "contextCompaction", compaction);
    }

    @Test
    void pageEndpointForwardsCursorAndLimit() {
        var page = AiChatMessagePageVO.builder().items(List.of()).hasMore(true).nextBeforeId(9L).build();
        when(chat.getSessionMessagesPage("s", 10L, 50, 1L)).thenReturn(page);

        R<AiChatMessagePageVO> result = controller.getSessionMessagesPage("s", 10L, 50, auth);

        assertThat(result.getCode()).isEqualTo(200);
        assertThat(result.getData().isHasMore()).isTrue();
        assertThat(result.getData().getNextBeforeId()).isEqualTo(9L);
    }

    @Test
    void recoveryEndpointForwardsBoundedMessageLimit() {
        var recovery = new AiChatService.RecoverySnapshot("s", "UNKNOWN", "UNKNOWN", null,
                List.of(), null, "NONE", true);
        when(chat.recoverySnapshot("s", 1L, 42)).thenReturn(recovery);

        var result = controller.recoverySnapshot("s", 42, auth);

        assertThat(result.getData().hasMoreMessages()).isTrue();
        verify(chat).recoverySnapshot("s", 1L, 42);
    }

    @Test
    void statusEndpointReturnsNullWhenNoCompactionExists() {
        when(compaction.latest("s", 1L)).thenReturn(null);

        R<AiChatCompactionVO> result = controller.getCompaction("s", auth);

        assertThat(result.getCode()).isEqualTo(200);
        assertThat(result.getData()).isNull();
    }

    @Test
    void statusEndpointReportsUnavailableWhenTheOptionalServiceIsMissing() {
        var bare = new AiChatController(chat, mock(AiExecutionService.class),
                mock(com.easyshell.server.ai.orchestrator.PlanConfirmationManager.class),
                mock(com.easyshell.server.ai.orchestrator.PlatformOperationConfirmationManager.class),
                mock(AiIterationMessageRepository.class), mock(AiChatSubmissionService.class),
                mock(AiChatSnapshotService.class));

        assertThatThrownBy(() -> bare.getCompaction("s", auth))
                .isInstanceOfSatisfying(BusinessException.class,
                        error -> assertThat(error.getCode()).isEqualTo(503));
    }
}

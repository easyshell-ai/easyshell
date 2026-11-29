package com.easyshell.server.workflow.service;

import com.easyshell.server.ai.security.AiSessionAccess;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.ai.tool.scope.AiToolContext;
import com.easyshell.server.model.entity.User;
import com.easyshell.server.model.vo.WorkflowValidateResultVO;
import com.easyshell.server.security.LiteUserAccess;
import com.easyshell.server.workflow.controller.WorkflowAccess;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.validation.Validator;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

class WorkflowDraftApplicationServiceTest {
    private final WorkflowDefinitionService definitions = mock(WorkflowDefinitionService.class);
    private final WorkflowAccess access = mock(WorkflowAccess.class);
    private final LiteUserAccess users = mock(LiteUserAccess.class);
    private final AiSessionAccess sessions = mock(AiSessionAccess.class);
    private final WorkflowDraftApplicationService application = new WorkflowDraftApplicationService(
            definitions, access, users, sessions, mock(Validator.class), new ObjectMapper(),
            new SensitiveDataFilter(), mock(PlatformTransactionManager.class));
    private final AiToolContext context = new AiToolContext(7L, "127.0.0.1", "stored-session",
            new AiToolContext.Global());

    @Test
    void authenticationUsesActiveAccountIdentityWithoutInventingAuthorities() {
        User user = new User();
        user.setId(7L);
        user.setUsername("actual-name");
        when(users.requireActive(7L)).thenReturn(user);
        var actor = application.requireGlobalContext(context);
        var authentication = actor.authentication();
        assertThat(authentication.getPrincipal()).isEqualTo(7L);
        assertThat(authentication.getCredentials()).isEqualTo("actual-name");
        assertThat(authentication.getAuthorities()).isEmpty();
        assertThat(authentication.isAuthenticated()).isTrue();
        assertThat(actor.user().id()).isEqualTo(7L);
        assertThat(actor.user().username()).isEqualTo("actual-name");
        verify(sessions).requireRunnable("stored-session", 7L);
        verifyNoInteractions(access);
    }

    @Test
    void validationUsesOriginalParserAndInvalidDefinitionIsStillASuccessfulValidationCall() {
        User user = new User();
        user.setId(7L);
        user.setUsername("active");
        when(users.requireActive(7L)).thenReturn(user);
        var definition = new ObjectMapper().createObjectNode();
        when(definitions.validate(definition)).thenReturn(WorkflowValidateResultVO.builder().valid(false).build());
        var result = application.validate(context, definition);
        assertThat(result.status()).isEqualTo(WorkflowDraftApplicationService.Status.SUCCEEDED);
        assertThat(result.resourceRef()).isNull();
        assertThat(result.data().path("valid").asBoolean()).isFalse();
        verify(definitions).validate(definition);
        verifyNoMoreInteractions(definitions);
    }

    @Test
    void missingTrustedContextFailsBeforeAnyResourceLookup() {
        assertThatThrownBy(() -> application.read(null, 1L, null))
                .isInstanceOf(com.easyshell.server.common.exception.BusinessException.class);
        verifyNoInteractions(users, sessions, access, definitions);
    }
}

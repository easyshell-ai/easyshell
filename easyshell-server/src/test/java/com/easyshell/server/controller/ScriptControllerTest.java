package com.easyshell.server.controller;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.entity.Script;
import com.easyshell.server.security.ActiveUser;
import com.easyshell.server.service.AuditLogService;
import com.easyshell.server.service.ScriptService;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

class ScriptControllerTest {
    private final ScriptService service = mock(ScriptService.class);
    private final com.easyshell.server.repository.ScriptRepository scripts = mock(com.easyshell.server.repository.ScriptRepository.class);
    private final com.easyshell.server.repository.UserRepository users = mock(com.easyshell.server.repository.UserRepository.class);
    private final ScriptController controller = new ScriptController(service, scripts,
            mock(AuditLogService.class), new com.easyshell.server.security.ScriptAccess(scripts, users));

    private ActiveUser user(long userId) {
        var user = new com.easyshell.server.model.entity.User();
        user.setId(userId);
        user.setUsername("user-" + userId);
        user.setStatus(1);
        lenient().when(users.findById(userId)).thenReturn(Optional.of(user));
        return new ActiveUser(userId, "user-" + userId);
    }

    private Script script(long id, Long owner, Boolean isPublic) {
        Script script = new Script();
        script.setId(id);
        script.setCreatedBy(owner);
        script.setIsPublic(isPublic);
        script.setContent("echo {{secret}}");
        return script;
    }

    @Test
    void collectionListsReturnSummariesWithoutTheirContent() {
        var summaries = List.of(
                new com.easyshell.server.model.vo.ScriptSummaryVO(1L, "one", null, "shell", false, false, 1, null),
                new com.easyshell.server.model.vo.ScriptSummaryVO(2L, "two", null, "shell", true, true, 1, null));
        when(scripts.findAllSummaries()).thenReturn(summaries);
        when(scripts.findTemplateSummaries()).thenReturn(summaries);
        when(scripts.findUserSummaries()).thenReturn(summaries);
        ActiveUser user = user(1);

        assertThat(controller.list(user).getData()).containsExactlyElementsOf(summaries);
        assertThat(controller.templates(user).getData()).containsExactlyElementsOf(summaries);
        assertThat(controller.userScripts(user).getData()).containsExactlyElementsOf(summaries);
    }

    @Test
    void detailAndParametersHideOtherUsersPrivateScripts() {
        Script privateScript = script(1, 1L, false);
        Script publicScript = script(2, 1L, true);
        when(scripts.findById(1L)).thenReturn(Optional.of(privateScript));
        when(scripts.findById(2L)).thenReturn(Optional.of(publicScript));
        ActiveUser other = user(2);

        assertThat(controller.detail(1L,other).getData()).isSameAs(privateScript);
        assertThat(controller.getScriptParameters(1L,other).getData()).contains("secret");
        assertThat(controller.detail(1L, user(1)).getData()).isSameAs(privateScript);
        assertThat(controller.detail(1L, user(2)).getData()).isSameAs(privateScript);
        assertThat(controller.detail(2L, other).getData()).isSameAs(publicScript);
        assertThat(controller.getScriptParameters(2L, other).getData()).contains("secret");
    }

}

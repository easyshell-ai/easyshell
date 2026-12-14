package com.easyshell.server.ai.controller;

import com.easyshell.server.ai.model.dto.AiScheduledTaskRequest;
import com.easyshell.server.ai.model.entity.AiScheduledTask;
import com.easyshell.server.ai.repository.AiScheduledTaskRepository;
import com.easyshell.server.ai.service.AiAlertResponder;
import com.easyshell.server.ai.service.AiSchedulerService;
import com.easyshell.server.ai.service.AiScheduleOccurrenceService;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.service.AuditLogService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class AiScheduledTaskControllerTest {
    @Mock AiScheduledTaskRepository repository;
    @Mock AiSchedulerService scheduler;
    @Mock AiScheduleOccurrenceService occurrences;
    @Mock AiAlertResponder responder;
    @Mock AuditLogService audit;
    @Mock com.easyshell.server.security.LiteUserAccess users;
    AiScheduledTaskController controller;
    MockHttpServletRequest request;

    @BeforeEach
    void setup() {
        controller = new AiScheduledTaskController(repository, scheduler, occurrences, responder, audit);
        org.springframework.test.util.ReflectionTestUtils.setField(controller,"users",users);
        request = new MockHttpServletRequest();
    }

    private Authentication auth(long id) {
        return new UsernamePasswordAuthenticationToken(id, "user", List.of(new SimpleGrantedAuthority("ROLE_USER")));
    }

    private AiScheduledTask task(Long creator) {
        AiScheduledTask task = new AiScheduledTask();
        task.setId(7L);
        task.setCreatedBy(creator);
        task.setName("original");
        return task;
    }

    private void invoke(String action, Authentication auth) {
        switch (action) {
            case "view" -> controller.getById(7L, auth, request);
            case "update" -> {
                AiScheduledTaskRequest body = new AiScheduledTaskRequest();
                body.setName("updated");
                body.setTaskType("SCRIPT");
                body.setCronExpression("0 0 4 * * *");
                body.setTargetType("agent");
                body.setTargetIds("agent-1");
                controller.update(7L, body, auth, request);
            }
            case "delete" -> controller.delete(7L, auth, request);
            case "enable" -> controller.enable(7L, auth, request);
            case "disable" -> controller.disable(7L, auth, request);
            case "run" -> controller.runNow(7L, auth, request);
            default -> throw new IllegalArgumentException(action);
        }
    }

    @ParameterizedTest
    @CsvSource({"view", "delete", "disable"})
    void keepsSharedReadAndStopActions(String action) {
        AiScheduledTask task = task(1L);
        when(repository.findById(7L)).thenReturn(Optional.of(task));
        invoke(action, auth(2L));
        verify(users, atLeastOnce()).requireActive(2L);
        if (action.equals("disable") || action.equals("delete")) verify(scheduler).cancelTask(7L);
        assertThat(task.getCreatedBy()).isEqualTo(1L);
    }

    @ParameterizedTest
    @CsvSource({"update", "enable", "run"})
    void onlyCreatorCanChangeOrStartExecution(String action) {
        when(repository.findById(7L)).thenReturn(Optional.of(task(1L)));
        assertThatThrownBy(() -> invoke(action, auth(2L)))
                .isInstanceOfSatisfying(BusinessException.class, failure -> assertThat(failure.getCode()).isEqualTo(403));
        verify(repository, never()).save(any());
        verifyNoInteractions(scheduler);
    }

    @Test
    void listReturnsAllSchedulesForAnyActiveAccount() {
        when(repository.findAllByOrderByCreatedAtDesc()).thenReturn(List.of(task(1L), task(2L)));
        assertThat(controller.list(auth(1L)).getData()).hasSize(2);
        verify(repository, never()).findByCreatedByOrderByCreatedAtDesc(anyLong());
        assertThat(controller.list(auth(2L)).getData()).hasSize(2);
    }

    @Test
    void missingTaskFailsClosed() {
        when(repository.findById(7L)).thenReturn(Optional.empty());
        assertThatThrownBy(() -> controller.getById(7L, auth(1L), request))
                .isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.getCode()).isEqualTo(404));
        verifyNoInteractions(scheduler);
    }

    @Test void missingAuthenticationIsUnauthorizedAndDisabledAccountIsForbidden() {
        assertThatThrownBy(() -> controller.list(null))
                .isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.getCode()).isEqualTo(401));
        doThrow(new BusinessException(403, "Active user account required"))
                .when(users).requireActive(2L);
        assertThatThrownBy(() -> controller.list(auth(2L)))
                .isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.getCode()).isEqualTo(403));
    }

    @Test void disabledActorCannotTriggerAnySchedule() {
        doThrow(new BusinessException(401,"Active user required")).when(users).requireActive(2L);
        assertThatThrownBy(()->controller.runNow(7L,auth(2L),request)).isInstanceOf(BusinessException.class);
        verifyNoInteractions(repository,scheduler);
    }

    @Test
    void createUsesAuthenticatedPrincipal() {
        when(repository.save(any())).thenAnswer(i -> i.getArgument(0));
        AiScheduledTaskRequest body = new AiScheduledTaskRequest();
        body.setName("valid schedule");
        body.setTaskType("SCRIPT");
        body.setCronExpression("0 0 4 * * *");
        body.setTargetType("agent");
        body.setTargetIds("agent-1");
        body.setEnabled(false);
        var created = controller.create(body, auth(5L), request).getData();
        assertThat(created.getCreatedBy()).isEqualTo(5L);
        assertThat(created.getExecutionUserId()).isEqualTo(5L);
    }

    @Test
    void createRejectsFiveFieldCronBeforePersisting() {
        var user = new com.easyshell.server.model.entity.User();
        user.setId(5L);
        user.setUsername("tester");
        user.setStatus(1);
        when(users.requireActive(5L)).thenReturn(user);
        AiScheduledTaskRequest body = new AiScheduledTaskRequest();
        body.setName("invalid cron");
        body.setTaskType("SCRIPT");
        body.setCronExpression("0 0 1 1 *");
        body.setTargetType("agent");
        body.setTargetIds("agent-1");

        assertThatThrownBy(() -> controller.create(body, auth(5L), request))
                .isInstanceOfSatisfying(BusinessException.class,
                        failure -> assertThat(failure.getCode()).isEqualTo(400));
        verify(repository, never()).save(any());
        verifyNoInteractions(scheduler);
    }

    @Test
    void createNormalizesSupportedQuestionMarkCron() {
        var user = new com.easyshell.server.model.entity.User();
        user.setId(5L);
        user.setUsername("tester");
        user.setStatus(1);
        when(users.requireActive(5L)).thenReturn(user);
        when(repository.save(any())).thenAnswer(invocation -> invocation.getArgument(0));
        AiScheduledTaskRequest body = new AiScheduledTaskRequest();
        body.setName("valid cron");
        body.setTaskType("SCRIPT");
        body.setCronExpression("0 0 1 ? * MON");
        body.setTargetType("agent");
        body.setTargetIds("agent-1");
        body.setEnabled(false);

        var created = controller.create(body, auth(5L), request).getData();

        assertThat(created.getCronExpression()).isEqualTo("0 0 1 * * MON");
        verify(repository).save(any());
    }

    @Test
    void updateRejectsInvalidCronWithoutChangingStoredDefinition() {
        AiScheduledTask task = task(1L);
        task.setCronExpression("0 0 4 * * *");
        task.setTargetType("agent");
        task.setTargetIds("agent-1");
        when(repository.findById(7L)).thenReturn(Optional.of(task));
        AiScheduledTaskRequest body = new AiScheduledTaskRequest();
        body.setName("updated");
        body.setTaskType("SCRIPT");
        body.setCronExpression("0 0 1 1 *");
        body.setTargetType("agent");
        body.setTargetIds("agent-1");

        assertThatThrownBy(() -> controller.update(7L, body, auth(1L), request))
                .isInstanceOfSatisfying(BusinessException.class,
                        failure -> assertThat(failure.getCode()).isEqualTo(400));
        assertThat(task.getCronExpression()).isEqualTo("0 0 4 * * *");
        verify(repository, never()).save(any());
        verifyNoInteractions(scheduler);
    }

    @Test
    void updateBumpsDefinitionVersionForStableOccurrenceKeys() {
        AiScheduledTask task = task(1L);
        task.setDefinitionVersion(3);
        when(repository.findById(7L)).thenReturn(Optional.of(task));
        when(repository.save(any())).thenAnswer(i -> i.getArgument(0));
        AiScheduledTaskRequest body = new AiScheduledTaskRequest();
        body.setName("updated");
        body.setCronExpression("0 0 4 * * *");
        body.setTargetType("agent");
        body.setTargetIds("host-1");

        controller.update(7L, body, auth(1L), request);

        assertThat(task.getDefinitionVersion()).isEqualTo(4);
    }

    @Test void legacyExecutorRequiresCreatorReviewAndCannotBeSelectedAgain() {
        var task = task(1L);
        task.setExecutionUserId(2L);
        when(repository.findById(7L)).thenReturn(Optional.of(task));
        var view = controller.getById(7L, auth(1L), request).getData();
        assertThat(view.isCreatorReviewRequired()).isTrue();
        assertThat(view.getExecutionUserId()).isEqualTo(1L);
        assertThatThrownBy(() -> controller.enable(7L, auth(1L), request))
                .isInstanceOfSatisfying(BusinessException.class, failure -> assertThat(failure.getCode()).isEqualTo(409));
        var body = new AiScheduledTaskRequest();
        body.setCronExpression("0 0 4 * * *");
        body.setExecutionUserId(2L);
        assertThatThrownBy(() -> controller.update(7L, body, auth(1L), request))
                .isInstanceOfSatisfying(BusinessException.class, failure -> assertThat(failure.getCode()).isEqualTo(400));
        assertThat(task.requiresCreatorReview()).isTrue();
        verify(repository, never()).save(any());
        when(repository.save(any())).thenAnswer(i -> i.getArgument(0));
        body.setExecutionUserId(null);
        assertThat(controller.update(7L, body, auth(1L), request).getData().isCreatorReviewRequired()).isFalse();
        assertThat(task.getExecutionUserId()).isEqualTo(1L);
    }

    @Test void auditFailureCannotChangeLiveSchedulerBeforeCommit() {
        var task=task(1L);when(repository.findById(7L)).thenReturn(Optional.of(task));
        doThrow(new IllegalStateException("audit unavailable")).when(audit).logSync(any(),any(),any(),any(),any(),any(),any(),any());
        org.springframework.transaction.support.TransactionSynchronizationManager.initSynchronization();
        try {
            assertThatThrownBy(()->controller.disable(7L,auth(2L),request)).isInstanceOf(IllegalStateException.class);
            verifyNoInteractions(scheduler);
            for(var callback:org.springframework.transaction.support.TransactionSynchronizationManager.getSynchronizations())
                callback.afterCompletion(org.springframework.transaction.support.TransactionSynchronization.STATUS_ROLLED_BACK);
            verifyNoInteractions(scheduler);
        } finally { org.springframework.transaction.support.TransactionSynchronizationManager.clearSynchronization(); }
    }
}

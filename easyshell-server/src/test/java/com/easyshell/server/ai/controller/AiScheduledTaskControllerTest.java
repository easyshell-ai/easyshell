package com.easyshell.server.ai.controller;

import com.easyshell.server.ai.model.dto.AiScheduledTaskRequest;
import com.easyshell.server.ai.model.entity.AiScheduledTask;
import com.easyshell.server.ai.repository.AiScheduledTaskRepository;
import com.easyshell.server.ai.service.AiSchedulerService;
import com.easyshell.server.ai.service.AiScheduleOccurrenceService;
import com.easyshell.server.ai.service.ScheduledConfirmationTracker;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.common.exception.GlobalExceptionHandler;
import com.easyshell.server.config.WebMvcConfig;
import com.easyshell.server.service.AuditLogService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.MediaType;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@ExtendWith(MockitoExtension.class)
class AiScheduledTaskControllerTest {
    @Mock AiScheduledTaskRepository repository;
    @Mock AiSchedulerService scheduler;
    @Mock AiScheduleOccurrenceService occurrences;
    @Mock ScheduledConfirmationTracker confirmations;
    @Mock AuditLogService audit;
    @Mock com.easyshell.server.security.LiteUserAccess users;
    AiScheduledTaskController controller;
    MockHttpServletRequest request;

    @BeforeEach
    void setup() {
        controller = new AiScheduledTaskController(repository, scheduler, occurrences, audit,
                new com.fasterxml.jackson.databind.ObjectMapper(), users, confirmations);
        request = new MockHttpServletRequest();
    }

    private Authentication auth(long id) {
        return new UsernamePasswordAuthenticationToken(id, "user", List.of(new SimpleGrantedAuthority("ROLE_USER")));
    }

    private MockMvc scheduleApi() {
        // Standalone MockMvc otherwise bypasses the application's Jackson 2 wire converter.
        var converters = new ArrayList<HttpMessageConverter<?>>();
        new WebMvcConfig(null).extendMessageConverters(converters);
        return MockMvcBuilders.standaloneSetup(controller).setControllerAdvice(new GlobalExceptionHandler())
                .setMessageConverters(converters.toArray(HttpMessageConverter[]::new)).build();
    }

    @Test
    void rejectsAnUnresolvedScriptBeforeSavingOrInstallingATimer() {
        var body = new AiScheduledTaskRequest();
        body.setTaskType("custom");
        body.setCronExpression("0 0 4 * * *");
        body.setScriptTemplate("echo {{environment}}");
        assertThatThrownBy(() -> controller.create(body, auth(1L), request))
                .isInstanceOf(BusinessException.class).hasMessage("SCHEDULE_PARAMETERS_REQUIRED");
        verifyNoInteractions(repository, scheduler, confirmations);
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
            case "run" -> controller.runNow(7L, null, auth, request);
            default -> throw new IllegalArgumentException(action);
        }
    }

    @ParameterizedTest
    @CsvSource({"view", "delete", "disable"})
    void keepsSharedReadAndStopActions(String action) {
        AiScheduledTask task = task(1L);
        if (action.equals("view")) when(repository.findById(7L)).thenReturn(Optional.of(task));
        else when(repository.lockById(7L)).thenReturn(Optional.of(task));
        invoke(action, auth(2L));
        verify(users, atLeastOnce()).requireActive(2L);
        if (action.equals("disable") || action.equals("delete")) verify(scheduler).cancelTask(7L);
        assertThat(task.getCreatedBy()).isEqualTo(1L);
    }

    @ParameterizedTest
    @CsvSource({"update", "enable", "run"})
    void onlyCreatorCanChangeOrStartExecution(String action) {
        if (action.equals("run")) when(repository.findById(7L)).thenReturn(Optional.of(task(1L)));
        else when(repository.lockById(7L)).thenReturn(Optional.of(task(1L)));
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
        assertThatThrownBy(()->controller.runNow(7L, null, auth(2L), request)).isInstanceOf(BusinessException.class);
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
        assertThat(created.getTimeZone()).isEqualTo("UTC");
        assertThat(created.getOverlapPolicy()).hasToString("FIRST");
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
        when(repository.lockById(7L)).thenReturn(Optional.of(task));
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
    void staleEditorCannotReverseAPeerDisableOrChangeTheStoredDefinition() throws Exception {
        var stored = task(1L);
        stored.setTaskType("inspect");
        stored.setTargetIds("host-1");
        stored.setEnabled(false);
        stored.setDefinitionVersion(4);
        when(repository.lockById(7L)).thenReturn(Optional.of(stored));
        var mvc = scheduleApi();
        mvc.perform(put("/api/v1/ai/scheduled-tasks/7").principal(auth(1L))
                        .contentType(MediaType.APPLICATION_JSON).content("""
                            {"definitionVersion":3,"name":"old edit","enabled":true,"taskType":"custom",
                             "cronExpression":"0 0 4 * * *","targetType":"agent","targetIds":"host-2"}
                            """))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("SCHEDULE_DEFINITION_CHANGED"));
        assertThat(stored.getEnabled()).isFalse();
        assertThat(stored.getName()).isEqualTo("original");
        assertThat(stored.getTargetIds()).isEqualTo("host-1");
        assertThat(stored.getDefinitionVersion()).isEqualTo(4);
        verify(repository, never()).save(any());
        verifyNoInteractions(scheduler, audit);
    }

    @Test
    void updateBumpsDefinitionVersionForStableOccurrenceKeys() {
        AiScheduledTask task = task(1L);
        task.setTimeZone("America/New_York");
        task.setOverlapPolicy(com.easyshell.server.common.time.ScheduleCalendar.Overlap.BOTH);
        task.setDefinitionVersion(3);
        when(repository.lockById(7L)).thenReturn(Optional.of(task));
        when(repository.save(any())).thenAnswer(i -> i.getArgument(0));
        AiScheduledTaskRequest body = new AiScheduledTaskRequest();
        body.setDefinitionVersion(3);
        body.setName("updated");
        body.setCronExpression("0 0 4 * * *");
        body.setTargetType("agent");
        body.setTargetIds("host-1");

        controller.update(7L, body, auth(1L), request);

        assertThat(task.getDefinitionVersion()).isEqualTo(4);
        assertThat(task.getTimeZone()).isEqualTo("America/New_York");
        assertThat(task.getOverlapPolicy()).hasToString("BOTH");
        assertThat(task.getScriptDueEpoch()).isNotNull();

        task.setEnabled(false);
        body.setDefinitionVersion(null);
        body.setTimeZone("Asia/Kathmandu");
        controller.update(7L, body, auth(1L), request);
        assertThat(task.getEnabled()).isFalse();
        assertThat(task.getScriptDueEpoch()).isNull();
        assertThat(task.getTimeZone()).isEqualTo("Asia/Kathmandu");
        assertThat(task.getOverlapPolicy()).hasToString("BOTH");
    }

    @Test void invalidSecurityEffortIsRejectedAtSaveRatherThanAtTheNextRun() {
        var body = new AiScheduledTaskRequest();
        body.setTaskType(AiScheduledTask.SECURITY_SCAN);
        body.setCronExpression("0 0 9 * * *");
        body.setSecurityPolicyJson("{\"objective\":\"test\",\"reasoningEffort\":\"unknown\"}");
        assertThatThrownBy(() -> controller.create(body, auth(1L), request))
                .isInstanceOf(BusinessException.class).hasMessage("REASONING_EFFORT_INVALID");
        verify(repository, never()).save(any());
        verifyNoInteractions(scheduler);
    }

    @ParameterizedTest
    @ValueSource(strings = {"+05:45", "UTC+05:45", "GMT+05:45"})
    void editingAnExistingOffsetSchedulePreservesItsWallClock(String zone) {
        var stored = task(1L);
        stored.setTaskType(AiScheduledTask.SECURITY_SCAN);
        stored.setTimeZone(zone);
        when(repository.lockById(7L)).thenReturn(Optional.of(stored));
        when(repository.save(any())).thenAnswer(i -> i.getArgument(0));
        var body = new AiScheduledTaskRequest();
        body.setTaskType(AiScheduledTask.SECURITY_SCAN);
        body.setCronExpression("0 0 9 * * *");
        for (String submitted : new String[]{null, zone}) {
            body.setTimeZone(submitted);
            var result = controller.update(7L, body, auth(1L), request).getData();
            assertThat(result.getTimeZone()).isEqualTo(zone);
            assertThat(result.getNextRunAt().toString()).endsWith("T03:15:00Z");
        }
        assertThatThrownBy(() -> controller.create(body, auth(1L), request))
                .isInstanceOf(BusinessException.class).hasMessage("SCHEDULE_TIME_ZONE_INVALID");
        body.setTimeZone("+03:00");
        assertThatThrownBy(() -> controller.update(7L, body, auth(1L), request))
                .isInstanceOf(BusinessException.class).hasMessage("SCHEDULE_TIME_ZONE_INVALID");
    }

    @Test void editsPreserveModelOverridesUnlessExplicitlyCleared() {
        var stored = task(1L);
        when(repository.lockById(7L)).thenReturn(Optional.of(stored));
        when(repository.save(any())).thenAnswer(i -> i.getArgument(0));
        var body = new AiScheduledTaskRequest();
        body.setTaskType("inspect");
        body.setCronExpression("0 0 4 * * *");
        body.setProvider("connection");
        body.setModel("selected");
        body.setReasoningEffort("low");
        controller.update(7L, body, auth(1L), request);
        body.setProvider(null);
        body.setModel(null);
        body.setReasoningEffort(null);
        var result = controller.update(7L, body, auth(1L), request).getData();
        assertThat(result.getProvider()).isEqualTo("connection");
        assertThat(result.getModel()).isEqualTo("selected");
        assertThat(result.getReasoningEffort()).isEqualTo("low");
        body.setProvider("");
        body.setModel("");
        body.setReasoningEffort("");
        controller.update(7L, body, auth(1L), request);
        assertThat(stored.getAiProvider()).isNull();
        assertThat(stored.getAiModel()).isNull();
        assertThat(stored.getReasoningEffort()).isNull();
    }

    @Test void togglingFencesOldClaimsAndResetsOnlyScriptCursors() {
        var task = task(1L);
        task.setTaskType("inspect");
        task.setCronExpression("0 0 4 * * *");
        task.setScriptDueEpoch(1L);
        when(repository.lockById(7L)).thenReturn(Optional.of(task));
        controller.disable(7L, auth(2L), request);
        assertThat(task.getScriptDueEpoch()).isNull();
        assertThat(task.getDefinitionVersion()).isEqualTo(2);
        controller.enable(7L, auth(1L), request);
        assertThat(task.getDefinitionVersion()).isEqualTo(3);
        assertThat(task.getScriptDueEpoch()).isGreaterThan(1L);
        verify(scheduler, never()).scheduleTask(any());

        task.setTaskType(AiScheduledTask.SECURITY_SCAN);
        controller.disable(7L, auth(2L), request);
        controller.enable(7L, auth(1L), request);
        assertThat(task.getDefinitionVersion()).isEqualTo(5);
        assertThat(task.getScriptDueEpoch()).isNull();
        verify(scheduler).scheduleTask(task);
    }

    @ParameterizedTest
    @ValueSource(strings = {"inspect", AiScheduledTask.SECURITY_SCAN})
    void unkeyedManualRequestsRemainCompatible(String type) {
        var task = task(1L);
        task.setTaskType(type);
        task.setEnabled(false);
        when(repository.findById(7L)).thenReturn(Optional.of(task));
        controller.runNow(7L, null, auth(1L), request);
        verify(scheduler).executeScheduledTaskAsync(task, 1L, null);
    }

    @ParameterizedTest
    @ValueSource(strings = {"custom", AiScheduledTask.SECURITY_SCAN})
    void jsonRunPinsBothKindsToTheReviewedDefinition(String type) throws Exception {
        var stored = task(1L);
        stored.setTaskType(type);
        stored.setDefinitionVersion(4);
        when(repository.findById(7L)).thenReturn(Optional.of(stored));
        var mvc = scheduleApi();
        String path = "/api/v1/ai/scheduled-tasks/7/run";
        mvc.perform(post(path).principal(auth(1L)).header("Idempotency-Key", "intent")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"definitionVersion\":3}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("SCHEDULE_DEFINITION_CHANGED"));
        verifyNoInteractions(scheduler, audit);
        mvc.perform(post(path).principal(auth(1L)).header("Idempotency-Key", "intent")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"definitionVersion\":4}"))
                .andExpect(status().isOk());
        verify(scheduler).executeScheduledTaskAsync(stored, 1L, "intent");
    }

    @Test void invalidJsonVersionsNeverBecomeAnUnguardedOrRoundedRequest() throws Exception {
        var mvc = scheduleApi();
        String path = "/api/v1/ai/scheduled-tasks/7";
        for (String invalid : List.of("1.5", "null", "\"\"", "\"1\"", "2147483648")) {
            String body = "{\"definitionVersion\":" + invalid + "}";
            mvc.perform(post(path + "/run").principal(auth(1L)).contentType(MediaType.APPLICATION_JSON).content(body))
                    .andExpect(status().isBadRequest());
            String edit = """
                    {"definitionVersion":%s,"name":"test","taskType":"custom","scriptTemplate":"uname",
                     "cronExpression":"0 0 4 * * *","targetType":"agent","targetIds":"host-1"}
                    """.formatted(invalid);
            mvc.perform(put(path).principal(auth(1L)).contentType(MediaType.APPLICATION_JSON).content(edit))
                    .andExpect(status().isBadRequest());
        }
        verifyNoInteractions(repository, scheduler, audit);
    }

    @Test void historicalLookupUsesTheOriginalVersionAndNeverSubmitsAnotherRun() throws Exception {
        var task = task(1L);
        task.setDefinitionVersion(4);
        when(repository.findById(7L)).thenReturn(Optional.of(task));
        var receipt = new AiScheduleOccurrenceService.ManualReceipt(7, 3, "RECORDED", "original", "SENT");
        when(occurrences.manualReceipt(7, 1, 3, "intent")).thenReturn(receipt);
        var mvc = scheduleApi();
        String path = "/api/v1/ai/scheduled-tasks/7/run";
        mvc.perform(get(path).principal(auth(1L)).header("Idempotency-Key", "intent").param("definitionVersion", "3"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.occurrenceId").value("original"))
                .andExpect(jsonPath("$.data.definitionVersion").value(3)).andExpect(jsonPath("$.data.state").value("SENT"));
        mvc.perform(get(path).principal(auth(2L)).header("Idempotency-Key", "intent").param("definitionVersion", "3"))
                .andExpect(status().isForbidden());
        verifyNoInteractions(scheduler, audit);
    }

    @Test void replayOfAnExistingOccurrenceReturnsTheReceiptWithoutSchedulingOrAuditingAgain() throws Exception {
        var task = task(1L);
        task.setDefinitionVersion(4);
        when(repository.findById(7L)).thenReturn(Optional.of(task));
        var receipt = new AiScheduleOccurrenceService.ManualReceipt(7, 4, "RECORDED", "original", "SKIPPED_OVERLAP");
        when(occurrences.manualReceipt(7, 1, 4, "intent")).thenReturn(receipt);
        request.addHeader("Idempotency-Key", "intent");
        var result = controller.runNow(7L, new AiScheduledTaskRequest.Run(4), auth(1L), request);
        assertThat(result.getData()).isEqualTo(receipt);
        verifyNoInteractions(scheduler, audit);
    }

    @Test void conflictingVersionSourcesAndMultipleIntentKeysAreRejected() {
        when(repository.findById(7L)).thenReturn(Optional.of(task(1L)));
        var body = new AiScheduledTaskRequest.Run(1);
        request.addHeader("Idempotency-Key", "first");
        request.addHeader("X-Schedule-Definition-Version", "2");
        assertThatThrownBy(() -> controller.runNow(7L, body, auth(1L), request))
                .isInstanceOf(BusinessException.class).hasMessage("SCHEDULE_DEFINITION_VERSION_INVALID");
        request.removeHeader("X-Schedule-Definition-Version");
        request.addHeader("Idempotency-Key", "second");
        assertThatThrownBy(() -> controller.runNow(7L, body, auth(1L), request))
                .isInstanceOf(BusinessException.class).hasMessage("SCHEDULE_RUN_KEY_INVALID");
        verifyNoInteractions(scheduler, audit);
    }

    @Test void keyedRetriesAreForwardedOnlyForTheOriginalScriptDefinition() {
        var original = task(1L);
        original.setTaskType("inspect");
        original.setDefinitionVersion(3);
        var edited = task(1L);
        edited.setTaskType("custom");
        edited.setDefinitionVersion(4);
        when(repository.findById(7L)).thenReturn(Optional.of(original)).thenReturn(Optional.of(original))
                .thenReturn(Optional.of(edited));
        request.addHeader("Idempotency-Key", "single-action");
        request.addHeader("X-Schedule-Definition-Version", "3");

        controller.runNow(7L, null, auth(1L), request);
        controller.runNow(7L, null, auth(1L), request);
        assertThatThrownBy(() -> controller.runNow(7L, null, auth(1L), request))
                .isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.getCode()).isEqualTo(409))
                .hasMessage("SCHEDULE_DEFINITION_CHANGED");
        verify(scheduler, times(2)).executeScheduledTaskAsync(original, 1L, "single-action");
        verifyNoMoreInteractions(scheduler);
    }

    @ParameterizedTest
    @ValueSource(strings = {"3", "4"})
    void aScriptKeyCannotStartAConvertedSecurityScanEvenWithTheNewVersion(String version) {
        var converted = task(1L);
        converted.setTaskType(AiScheduledTask.SECURITY_SCAN);
        converted.setDefinitionVersion(4);
        when(repository.findById(7L)).thenReturn(Optional.of(converted));
        request.addHeader("Idempotency-Key", "original-script");
        request.addHeader("X-Schedule-Definition-Version", version);

        assertThatThrownBy(() -> controller.runNow(7L, null, auth(1L), request))
                .isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.getCode()).isEqualTo(409))
                .hasMessage("SCHEDULE_DEFINITION_CHANGED");
        verifyNoInteractions(scheduler, audit);
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"", "0", "-1", "1.0", "1,2", "2147483648", "not-a-number"})
    void keyedRequestsRequireAPositiveIntegerVersion(String version) {
        when(repository.findById(7L)).thenReturn(Optional.of(task(1L)));
        request.addHeader("Idempotency-Key", "single-action");
        if (version != null) request.addHeader("X-Schedule-Definition-Version", version);

        assertThatThrownBy(() -> controller.runNow(7L, null, auth(1L), request))
                .isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.getCode()).isEqualTo(400))
                .hasMessage("SCHEDULE_DEFINITION_VERSION_INVALID");
        verifyNoInteractions(scheduler, audit);
    }

    @Test void ambiguousVersionHeadersCannotSelectTheFirstMatchingValue() {
        when(repository.findById(7L)).thenReturn(Optional.of(task(1L)));
        request.addHeader("Idempotency-Key", "single-action");
        request.addHeader("X-Schedule-Definition-Version", "1");
        request.addHeader("X-Schedule-Definition-Version", "2");
        assertThatThrownBy(() -> controller.runNow(7L, null, auth(1L), request))
                .isInstanceOf(BusinessException.class).hasMessage("SCHEDULE_DEFINITION_VERSION_INVALID");
        verifyNoInteractions(scheduler, audit);
    }

    @Test void directSelectorsAllowLongListsUpTo4096Characters() {
        try (var factory = jakarta.validation.Validation.buildDefaultValidatorFactory()) {
            var validator = factory.getValidator();
            var body = new AiScheduledTaskRequest();
            body.setTargetIds("a".repeat(4096));
            assertThat(validator.validateProperty(body, "targetIds")).isEmpty();
            body.setTargetIds("a".repeat(4097));
            assertThat(validator.validateProperty(body, "targetIds")).isNotEmpty();
        }
    }

    @Test void legacyExecutorRequiresCreatorReviewAndCannotBeSelectedAgain() {
        var task = task(1L);
        task.setExecutionUserId(2L);
        when(repository.findById(7L)).thenReturn(Optional.of(task));
        when(repository.lockById(7L)).thenReturn(Optional.of(task));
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
        var task=task(1L);when(repository.lockById(7L)).thenReturn(Optional.of(task));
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

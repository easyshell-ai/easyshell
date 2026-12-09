package com.easyshell.server.ai.memory;

import com.easyshell.server.ai.config.AgenticConfigService;
import com.easyshell.server.ai.context.SessionMutationLease;
import com.easyshell.server.ai.repository.AiChatSessionRepository;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.ai.service.AiChatRuns;
import com.easyshell.server.ai.service.ChatNotificationService;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.support.TemplateH2Database;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static com.easyshell.server.ai.memory.ExperienceGeneration.State.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

class ExperienceGenerationServiceTest {
    @Test
    void emptySelectionDoesNotQueueOrNotify() {
        var config = mock(AgenticConfigService.class);
        var sessions = mock(AiChatSessionRepository.class);
        var notifications = mock(ChatNotificationService.class);
        var tasks = mock(AiBackgroundTasks.class);
        when(config.getBoolean("ai.memory.enabled", true)).thenReturn(true);
        when(config.getInt("ai.memory.min-messages-for-summary", 3)).thenReturn(3);
        var service = new ExperienceGenerationService(config, sessions, mock(SessionMutationLease.class),
                mock(AiChatRuns.class), mock(SessionSummarizer.class), tasks, notifications);
        assertThat(service.start(9L).state()).isEqualTo(NO_ELIGIBLE);
        verify(sessions).findExperienceCandidates(9L, 3);
        verifyNoInteractions(tasks, notifications);
    }

    @Test
    void oneDurableBellEntryTracksRealOutcomesAndIsPrivate() {
        var jdbc = new JdbcTemplate(new DriverManagerDataSource(
                TemplateH2Database.newUrl(";MODE=MySQL;DATABASE_TO_LOWER=TRUE"), "sa", ""));
        var notifications = new ChatNotificationService(jdbc, new SensitiveDataFilter());
        var config = mock(AgenticConfigService.class);
        var sessions = mock(AiChatSessionRepository.class);
        var summaries = mock(SessionSummarizer.class);
        var tasks = mock(AiBackgroundTasks.class);
        when(config.getBoolean("ai.memory.enabled", true)).thenReturn(true);
        when(config.getInt("ai.memory.min-messages-for-summary", 3)).thenReturn(3);
        when(sessions.findExperienceCandidates(9L, 3)).thenReturn(List.of("saved", "skipped", "failed", "active"));
        var job = new AtomicReference<Runnable>();
        when(tasks.submit(eq("experience-generation"), anyString(), any())).thenAnswer(call -> {
            job.set(call.getArgument(2)); return true;
        });
        var leases = mock(SessionMutationLease.class);
        when(leases.isHeld("active")).thenReturn(true);
        var service = new ExperienceGenerationService(config, sessions, leases,
                mock(AiChatRuns.class), summaries, tasks, notifications);
        var queued = service.start(9L);
        assertThat(queued.state()).isEqualTo(QUEUED);
        assertThat(service.start(9L)).isEqualTo(queued);
        assertThat(service.latest(8L)).isNull();
        var notice = notifications.list(9L, "open-chat", 8).get(0);
        assertThat(notice.title()).isEqualTo("QUEUED");
        notifications.markRead(9L, List.of(notice.id()));

        when(summaries.summarizeInBackground("saved", 9L)).thenAnswer(call -> {
            assertThat(service.latest(9L).state()).isEqualTo(RUNNING);
            return SessionSummarizer.Outcome.SAVED;
        });
        when(summaries.summarizeInBackground("skipped", 9L)).thenReturn(SessionSummarizer.Outcome.SKIPPED);
        when(summaries.summarizeInBackground("failed", 9L)).thenReturn(SessionSummarizer.Outcome.FAILED);
        job.get().run();

        assertThat(service.latest(9L)).isEqualTo(new ExperienceGeneration(queued.id(), COMPLETED, 3, 1, 1, 1));
        assertThat(notifications.list(9L, "open-chat", 8)).singleElement().satisfies(item -> {
            assertThat(item.id()).isEqualTo(notice.id());
            assertThat(item.state()).isEqualTo("UNREAD");
            assertThat(item.body()).isEqualTo("3,1,1,1");
        });
        assertThat(notifications.list(8L, null, 8)).isEmpty();
        verify(tasks, times(1)).submit(anyString(), anyString(), any());
        verify(summaries, never()).summarizeInBackground(eq("active"), anyLong());

        var interrupted = new ExperienceGeneration("previous-process", RUNNING, 3, 1, 0, 0);
        notifications.experienceGeneration(8L, interrupted);
        service.interruptPreviousProcessJobs();
        assertThat(service.latest(8L)).isEqualTo(new ExperienceGeneration(interrupted.id(), INTERRUPTED, 3, 1, 0, 0));
    }

    @Test
    void onlyQueuesPersistedJobsAndRetriesAnUnwrittenCompletion() {
        var config = mock(AgenticConfigService.class);
        var sessions = mock(AiChatSessionRepository.class);
        var summaries = mock(SessionSummarizer.class);
        var tasks = mock(AiBackgroundTasks.class);
        var notifications = mock(ChatNotificationService.class);
        when(config.getBoolean("ai.memory.enabled", true)).thenReturn(true);
        when(config.getInt("ai.memory.min-messages-for-summary", 3)).thenReturn(3);
        when(sessions.findExperienceCandidates(9L, 3)).thenReturn(List.of("ready"));
        when(notifications.experienceGeneration(eq(9L), argThat(p -> p.state() == QUEUED))).thenReturn(false, true);
        var service = new ExperienceGenerationService(config, sessions, mock(SessionMutationLease.class),
                mock(AiChatRuns.class), summaries, tasks, notifications);

        assertThatThrownBy(() -> service.start(9L)).isInstanceOfSatisfying(BusinessException.class,
                failure -> assertThat(failure.getCode()).isEqualTo(503));
        verifyNoInteractions(tasks, summaries);

        when(tasks.submit(eq("experience-generation"), anyString(), any())).thenAnswer(call -> {
            call.<Runnable>getArgument(2).run();
            return true;
        });
        when(summaries.summarizeInBackground("ready", 9L)).thenReturn(SessionSummarizer.Outcome.SAVED);
        var completion = service.start(9L);
        assertThat(completion.state()).isEqualTo(COMPLETED);
        assertThat(completion.saved()).isEqualTo(1);
        assertThat(service.latest(9L)).isEqualTo(completion);

        doReturn(true).when(notifications).experienceGeneration(9L, completion);
        when(notifications.latestExperienceGeneration(9L)).thenReturn(completion);
        service.retryUnwrittenCompletions();
        assertThat(service.latest(9L)).isEqualTo(completion);
        verify(notifications, times(2)).experienceGeneration(9L, completion);
        verify(notifications).latestExperienceGeneration(9L);
    }
}

package com.easyshell.server.ai.memory;

import com.easyshell.server.ai.config.AgenticConfigService;
import com.easyshell.server.ai.context.SessionMutationLease;
import com.easyshell.server.ai.repository.AiChatSessionRepository;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.ai.service.AiChatRuns;
import com.easyshell.server.ai.service.ChatNotificationService;
import com.easyshell.server.ai.service.stream.ChatRunStore;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.support.TemplateH2Database;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.PageRequest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import reactor.core.publisher.Flux;

import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.IntStream;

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
        verify(sessions).findExperienceCandidatesAfter(9L, 3, "", PageRequest.of(0, 1));
        verifyNoInteractions(tasks, notifications);
    }

    @Test
    void aSlowCandidateQueryDoesNotBlockAnotherUsersStart() throws Exception {
        var config = mock(AgenticConfigService.class);
        var sessions = mock(AiChatSessionRepository.class);
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        when(config.getBoolean("ai.memory.enabled", true)).thenReturn(true);
        when(config.getInt("ai.memory.min-messages-for-summary", 3)).thenReturn(3);
        when(sessions.findExperienceCandidatesAfter(9L, 3, "", PageRequest.of(0, 1))).thenAnswer(call -> {
            entered.countDown();
            assertThat(release.await(5, TimeUnit.SECONDS)).isTrue();
            return List.of();
        });
        var service = new ExperienceGenerationService(config, sessions, mock(SessionMutationLease.class),
                mock(AiChatRuns.class), mock(SessionSummarizer.class), mock(AiBackgroundTasks.class),
                mock(ChatNotificationService.class));
        var requests = Executors.newFixedThreadPool(2);
        try {
            var first = requests.submit(() -> service.start(9L));
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            var other = requests.submit(() -> service.start(8L));
            assertThat(other.get(2, TimeUnit.SECONDS).state()).isEqualTo(NO_ELIGIBLE);
            release.countDown();
            assertThat(first.get(5, TimeUnit.SECONDS).state()).isEqualTo(NO_ELIGIBLE);
        } finally {
            release.countDown();
            requests.shutdownNow();
        }
    }

    @Test
    void aStalledQueuedReceiptIsExclusiveOnlyForItsOwner() throws Exception {
        var config = mock(AgenticConfigService.class);
        var sessions = mock(AiChatSessionRepository.class);
        var notifications = mock(ChatNotificationService.class);
        var tasks = mock(AiBackgroundTasks.class);
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        when(config.getBoolean("ai.memory.enabled", true)).thenReturn(true);
        when(sessions.findExperienceCandidatesAfter(anyLong(), anyInt(), eq(""), eq(PageRequest.of(0, 1))))
                .thenReturn(List.of("candidate"));
        when(tasks.submit(anyString(), anyString(), any())).thenReturn(true);
        when(notifications.experienceGeneration(eq(9L), any())).thenAnswer(call -> {
            entered.countDown();
            assertThat(release.await(5, TimeUnit.SECONDS)).isTrue();
            return true;
        });
        when(notifications.experienceGeneration(eq(8L), any())).thenReturn(true);
        var service = new ExperienceGenerationService(config, sessions, new SessionMutationLease(),
                mock(AiChatRuns.class), mock(SessionSummarizer.class), tasks, notifications);
        var requests = Executors.newFixedThreadPool(3);
        try {
            var first = requests.submit(() -> service.start(9L));
            assertThat(entered.await(3, TimeUnit.SECONDS)).isTrue();
            var same = requests.submit(() -> service.start(9L));
            var other = requests.submit(() -> service.start(8L));
            assertThat(other.get(2, TimeUnit.SECONDS).state()).isEqualTo(QUEUED);
            release.countDown();
            assertThat(same.get(3, TimeUnit.SECONDS)).isEqualTo(first.get(3, TimeUnit.SECONDS));
            verify(tasks, times(2)).submit(anyString(), anyString(), any());
            verify(notifications).experienceGeneration(eq(9L), any());
        } finally {
            release.countDown();
            requests.shutdownNow();
        }
    }

    @Test
    void batchesBothCandidateSourcesThenRechecksLeasesNewRunsAndChangedTerminalState() throws Exception {
        var config = mock(AgenticConfigService.class);
        var sessions = mock(AiChatSessionRepository.class);
        var notifications = mock(ChatNotificationService.class);
        var tasks = mock(AiBackgroundTasks.class);
        var summaries = mock(SessionSummarizer.class);
        var leases = new SessionMutationLease();
        var store = mock(ChatRunStore.class);
        var runs = new AiChatRuns(store);
        var service = new ExperienceGenerationService(config, sessions, leases, runs, summaries, tasks, notifications);
        var page = IntStream.range(0, 100).mapToObj(i -> "s%03d".formatted(i)).toList();
        var job = new AtomicReference<Runnable>();
        var firstSummary = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        when(config.getBoolean("ai.memory.enabled", true)).thenReturn(true);
        when(config.getInt("ai.memory.min-messages-for-summary", 3)).thenReturn(3);
        when(notifications.experienceGeneration(anyLong(), any())).thenReturn(true);
        when(tasks.submit(anyString(), anyString(), any())).thenAnswer(call -> {
            job.set(call.getArgument(2));
            return true;
        });
        when(sessions.findExperienceCandidatesAfter(9L, 3, "", PageRequest.of(0, 1))).thenReturn(List.of("s000"));
        when(sessions.findExperienceCandidatesAfter(9L, 3, "", PageRequest.of(0, 100))).thenReturn(page);
        when(summaries.changedAfter(9L, "", 100)).thenReturn(List.of("s000", "changed", "waiting"));
        when(store.nonIdleSessions(List.of("changed", "waiting"))).thenReturn(Set.of("waiting"));
        when(store.nonIdleSessions(List.of("s003"))).thenReturn(Set.of("s003"));
        when(summaries.summarizeInBackground(anyString(), eq(9L))).thenAnswer(call -> {
            if ("s000".equals(call.getArgument(0))) {
                firstSummary.countDown();
                assertThat(resume.await(5, TimeUnit.SECONDS)).isTrue();
            }
            return SessionSummarizer.Outcome.SAVED;
        });
        var queued = service.start(9L);
        var worker = Executors.newSingleThreadExecutor();
        var done = new CompletableFuture<Void>();
        try {
            var running = worker.submit(job.get());
            assertThat(firstSummary.await(3, TimeUnit.SECONDS)).isTrue();
            verify(store).nonIdleSessions(page);
            verify(store).nonIdleSessions(List.of("changed", "waiting"));
            verify(store, times(3)).nonIdleSessions(anyList()); // Two pages and the first fresh check.
            try (var ignored = leases.acquire("s001")) {
                runs.start("s002", Flux.empty(), done, () -> null);
                resume.countDown();
                running.get(3, TimeUnit.SECONDS);
            }
            verify(store, never()).latest(anyString());
            verify(summaries, never()).summarizeInBackground(
                    argThat(Set.of("s001", "s002", "s003", "waiting")::contains), anyLong());
            verify(summaries).summarizeInBackground("changed", 9L);
            verify(notifications).experienceGeneration(9L,
                    new ExperienceGeneration(queued.id(), COMPLETED, 101, 98, 3, 0));
        } finally {
            resume.countDown();
            done.complete(null);
            worker.shutdownNow();
        }
    }

    @Test
    void scansCandidatePagesOnlyInTheWorker() {
        var config = mock(AgenticConfigService.class);
        var sessions = mock(AiChatSessionRepository.class);
        var notifications = mock(ChatNotificationService.class);
        var tasks = mock(AiBackgroundTasks.class);
        var leases = mock(SessionMutationLease.class);
        var runs = mock(AiChatRuns.class);
        var summaries = mock(SessionSummarizer.class);
        var job = new AtomicReference<Runnable>();
        when(config.getBoolean("ai.memory.enabled", true)).thenReturn(true);
        when(config.getInt("ai.memory.min-messages-for-summary", 3)).thenReturn(3);
        when(tasks.submit(eq("experience-generation"), anyString(), any())).thenAnswer(call -> {
            job.set(call.getArgument(2));
            return true;
        });
        when(notifications.experienceGeneration(anyLong(), any())).thenReturn(true);
        var page = IntStream.range(0, 100).mapToObj(i -> "busy-%03d".formatted(i)).toList();
        when(sessions.findExperienceCandidatesAfter(9L, 3, "", PageRequest.of(0, 1))).thenReturn(List.of("busy-000"));
        when(sessions.findExperienceCandidatesAfter(9L, 3, "", PageRequest.of(0, 100))).thenReturn(page);
        when(sessions.findExperienceCandidatesAfter(9L, 3, "busy-099", PageRequest.of(0, 100))).thenReturn(List.of("ready"));
        when(leases.isHeld(startsWith("busy-"))).thenReturn(true);
        when(summaries.summarizeInBackground("ready", 9L)).thenReturn(SessionSummarizer.Outcome.SAVED);
        var service = new ExperienceGenerationService(config, sessions, leases, runs, summaries, tasks, notifications);

        var queued = service.start(9L);
        assertThat(queued.state()).isEqualTo(QUEUED);
        verify(sessions).findExperienceCandidatesAfter(9L, 3, "", PageRequest.of(0, 1));
        verifyNoMoreInteractions(sessions);
        verifyNoInteractions(leases, runs, summaries);
        job.get().run();
        verify(sessions).findExperienceCandidatesAfter(9L, 3, "busy-099", PageRequest.of(0, 100));
        verify(runs, times(2)).nonIdleSessions(List.of("ready"));
        verifyNoMoreInteractions(runs);
        verify(notifications).experienceGeneration(9L, new ExperienceGeneration(queued.id(), COMPLETED, 1, 1, 0, 0));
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
        when(sessions.findExperienceCandidatesAfter(9L, 3, "", PageRequest.of(0, 1))).thenReturn(List.of("saved"));
        when(sessions.findExperienceCandidatesAfter(9L, 3, "", PageRequest.of(0, 100)))
                .thenReturn(List.of("saved", "skipped", "failed", "active"));
        var job = new AtomicReference<Runnable>();
        when(tasks.submit(eq("experience-generation"), anyString(), any())).thenAnswer(call -> {
            job.set(call.getArgument(2)); return true;
        });
        var leases = mock(SessionMutationLease.class);
        var runs = mock(AiChatRuns.class);
        when(leases.isHeld("active")).thenReturn(true);
        var service = new ExperienceGenerationService(config, sessions, leases,
                runs, summaries, tasks, notifications);
        var queued = service.start(9L);
        assertThat(queued.state()).isEqualTo(QUEUED);
        assertThat(service.start(9L)).isEqualTo(queued);
        verifyNoInteractions(leases, runs, summaries);
        verify(sessions, never()).findExperienceCandidatesAfter(9L, 3, "", PageRequest.of(0, 100));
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
        when(sessions.findExperienceCandidatesAfter(9L, 3, "", PageRequest.of(0, 1))).thenReturn(List.of("ready"));
        when(sessions.findExperienceCandidatesAfter(9L, 3, "", PageRequest.of(0, 100))).thenReturn(List.of("ready"));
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

package com.easyshell.server.ai.controller;

import com.easyshell.server.ai.model.dto.AiChatRequest;
import com.easyshell.server.ai.orchestrator.AgentEvent;
import com.easyshell.server.ai.orchestrator.PlanConfirmationManager;
import com.easyshell.server.ai.repository.AiIterationMessageRepository;
import com.easyshell.server.ai.service.AiChatService;
import com.easyshell.server.ai.service.AiExecutionService;
import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.Test;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.security.core.Authentication;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Sinks;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class AiChatControllerHeartbeatTest {
    @Test void initialAndMidstreamCursorGapsUseResetWithoutAnEventId() {
        AiChatService service = mock(AiChatService.class);
        AiChatController controller = new AiChatController(service, mock(AiExecutionService.class),
                mock(PlanConfirmationManager.class), mock(AiIterationMessageRepository.class),
                mock(com.easyshell.server.ai.service.AiChatSubmissionService.class));
        Authentication auth = mock(Authentication.class);
        when(auth.getPrincipal()).thenReturn(1L);
        for (boolean synchronous : new boolean[] {true, false}) {
            reset(service);
            if (synchronous) when(service.runEvents("run", 1L, 1L))
                    .thenThrow(new com.easyshell.server.common.exception.BusinessException(409, "gap"));
            else when(service.runEvents("run", 1L, 1L))
                    .thenReturn(Flux.error(new com.easyshell.server.common.exception.BusinessException(409, "gap")));
            var result = controller.runEvents("run", 1, null, auth).getBody()
                    .collectList().block(Duration.ofSeconds(2));
            assertThat(result).singleElement().satisfies(event -> {
                assertThat(event.event()).isEqualTo("reset");
                assertThat(event.id()).isNull();
                assertThat(event.data().toString()).contains("\"code\":\"EVENT_GAP\"");
            });
            verify(service, times(1)).runEvents("run", 1L, 1L);
        }
    }
    @Test
    void slowStreamEmitsCommentsAndPreservesEventsAndCompletion() {
        AgentEvent content = AgentEvent.builder().type(AgentEvent.Type.CONTENT).content("hello").build();
        AgentEvent done = AgentEvent.builder().type(AgentEvent.Type.DONE).build();
        AtomicInteger subscriptions = new AtomicInteger();
        Flux<AgentEvent> source = Flux.concat(Flux.just(content),
                Flux.just(done).delayElements(Duration.ofMillis(180)))
                .doOnSubscribe(ignored -> subscriptions.incrementAndGet());

        List<ServerSentEvent<AgentEvent>> result = AiChatController.withHeartbeats(source, Duration.ofMillis(25))
                .collectList().block(Duration.ofSeconds(3));

        assertThat(result).isNotNull();
        assertThat(result.stream().filter(event -> event.data() != null).map(ServerSentEvent::data))
                .containsExactly(content, done);
        assertThat(result.stream().filter(event -> event.comment() != null))
                .isNotEmpty().allSatisfy(event -> {
                    assertThat(event.comment()).isEqualTo("heartbeat");
                    assertThat(event.data()).isNull();
                });
        assertThat(subscriptions).hasValue(1);
    }

    @Test
    void synchronousCompletionAndErrorTerminateWithoutRetry() {
        AgentEvent done = AgentEvent.builder().type(AgentEvent.Type.DONE).build();
        assertThat(AiChatController.withHeartbeats(Flux.just(done), Duration.ofMillis(25))
                .collectList().block(Duration.ofSeconds(2)))
                .singleElement().satisfies(event -> assertThat(event.data()).isSameAs(done));

        AtomicInteger subscriptions = new AtomicInteger();
        RuntimeException failure = new RuntimeException("upstream failure");
        Flux<AgentEvent> source = Flux.<AgentEvent>error(failure)
                .doOnSubscribe(ignored -> subscriptions.incrementAndGet());
        assertThatThrownBy(() -> AiChatController.withHeartbeats(source, Duration.ofMillis(25))
                .collectList().block(Duration.ofSeconds(2))).isSameAs(failure);
        assertThat(subscriptions).hasValue(1);
    }

    @Test
    void cancellationReachesUpstreamAndStopsHeartbeats() throws InterruptedException {
        CountDownLatch heartbeat = new CountDownLatch(1);
        CountDownLatch cancelled = new CountDownLatch(1);
        AtomicInteger count = new AtomicInteger();
        Flux<AgentEvent> source = Flux.<AgentEvent>never().doOnCancel(cancelled::countDown);
        Disposable subscription = AiChatController.withHeartbeats(source, Duration.ofMillis(25))
                .subscribe(event -> {
                    count.incrementAndGet();
                    heartbeat.countDown();
                });
        assertThat(heartbeat.await(2, TimeUnit.SECONDS)).isTrue();
        subscription.dispose();
        assertThat(cancelled.await(2, TimeUnit.SECONDS)).isTrue();
        int afterCancel = count.get();
        Thread.sleep(100);
        assertThat(count).hasValue(afterCancel);
    }

    @Test
    void globalAndResourceRequestsUseTheSameTransport() {
        AiChatService service = mock(AiChatService.class);
        AiChatController controller = new AiChatController(service, mock(AiExecutionService.class),
                mock(PlanConfirmationManager.class), mock(AiIterationMessageRepository.class),
                mock(com.easyshell.server.ai.service.AiChatSubmissionService.class));
        Authentication auth = mock(Authentication.class);
        HttpServletRequest http = mock(HttpServletRequest.class);
        when(auth.getPrincipal()).thenReturn(1L);
        when(http.getRemoteAddr()).thenReturn("127.0.0.1");
        for (String resourceId : new String[] {null, "resource"}) {
            AiChatRequest request = new AiChatRequest();
            request.setResourceAgentId(resourceId);
            Sinks.Many<AgentEvent> source = Sinks.many().unicast().onBackpressureBuffer();
            when(service.chatStream(request, 1L, "127.0.0.1")).thenReturn(source.asFlux());
            AgentEvent done = AgentEvent.builder().type(AgentEvent.Type.DONE).build();
            var response = controller.chatStream(request, auth, http);
            assertThat(response.getHeaders().getFirst("X-Accel-Buffering")).isEqualTo("no");
            source.tryEmitNext(done);
            source.tryEmitComplete();
            assertThat(response.getBody()).isInstanceOf(Flux.class);
            @SuppressWarnings("unchecked")
            Flux<ServerSentEvent<AgentEvent>> body = (Flux<ServerSentEvent<AgentEvent>>) response.getBody();
            assertThat(body.collectList().block(Duration.ofSeconds(2)))
                    .singleElement().satisfies(event -> assertThat(event.data()).isSameAs(done));
        }
    }
}

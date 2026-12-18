package com.easyshell.server.ai.controller;

import com.easyshell.server.ai.controller.ScriptAiController.ScriptEvent;
import com.easyshell.server.ai.controller.ScriptAiController.ScriptGenerateRequest;
import com.easyshell.server.ai.orchestrator.InquiryExecution;
import com.easyshell.server.ai.orchestrator.OrchestrationRun;
import com.easyshell.server.ai.orchestrator.OrchestratorEngine;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.ai.service.ChatModelFactory;
import com.easyshell.server.ai.usage.ActualUsageRecorder;
import com.easyshell.server.model.entity.User;
import com.easyshell.server.repository.UserRepository;
import com.easyshell.server.security.LiteUserAccess;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.metadata.ChatGenerationMetadata;
import org.springframework.ai.chat.metadata.FinishReasonCategory;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import reactor.core.Disposables;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Sinks;
import reactor.core.scheduler.Scheduler;

import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

class ScriptAiControllerTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String VALID = draft("echo ready", "");
    private static final String ERROR = "{\"type\":\"ERROR\",\"errorCode\":\"SCRIPT_GENERATION_FAILED\"}";
    private final ChatModelFactory models = mock(ChatModelFactory.class);
    private final ChatModel model = mock(ChatModel.class);
    private final ActualUsageRecorder usage = mock(ActualUsageRecorder.class);
    private final UserRepository users = mock(UserRepository.class);
    private final User actor = new User();
    private final UsernamePasswordAuthenticationToken auth =
            UsernamePasswordAuthenticationToken.authenticated(9L, null, List.of());
    private final ScriptGenerateRequest request = new ScriptGenerateRequest();
    private OrchestratorEngine engine;
    private ScriptAiController controller;

    @BeforeEach void setup() throws Exception {
        actor.setId(9L);
        when(users.findById(9L)).thenReturn(Optional.of(actor));
        when(models.resolveModel(null, null)).thenReturn(new ChatModelFactory.ResolvedModel(model, "provider", "model"));
        when(model.getDefaultOptions()).thenReturn(OpenAiChatOptions.builder().model("model").build());
        var constructor = OrchestratorEngine.class.getDeclaredConstructors()[0];
        engine = (OrchestratorEngine) constructor.newInstance(Arrays.stream(constructor.getParameterTypes())
                .map(type -> type == ChatModelFactory.class ? models : null).toArray());
        engine.setActualUsageRecorder(usage);
        controller = new ScriptAiController(new InquiryExecution(engine), new SensitiveDataFilter(), new LiteUserAccess(users));
        request.setPrompt("Print a greeting");
    }

    @AfterEach void cleanup() {
        controller.shutdown();
        ReflectionTestUtils.invokeMethod(engine, "shutdownWorkers");
    }

    private static String draft(String code, String summary) {
        return JSON.createObjectNode().put("name", "Greeting").put("description", "Print a greeting")
                .put("content", code).put("summary", summary).toString();
    }

    private static ChatResponse text(String value) {
        return new ChatResponse(List.of(new Generation(new AssistantMessage(value))));
    }

    private static String terminal(ResponseEntity<Flux<ServerSentEvent<ScriptEvent>>> response, int status) {
        assertThat(response.getStatusCode().value()).isEqualTo(status);
        var events = response.getBody().collectList().block(Duration.ofSeconds(5));
        assertThat(events).hasSize(1);
        return JSON.valueToTree(events.get(0).data()).toString();
    }

    private String generate() {
        return terminal(controller.generateScript(request, auth), 200);
    }

    @Test void editorPostProducesOneCompleteSseDataFrame() throws Exception {
        var mvc = MockMvcBuilders.standaloneSetup(controller).build();
        String answer = draft("  [ 1 = 1 ] && echo ready\n\n", "");
        when(model.stream(any(Prompt.class))).thenReturn(Flux.just(text(answer)));
        var pending = mvc.perform(post("/api/v1/ai/script/generate").principal(auth)
                .accept(MediaType.TEXT_EVENT_STREAM).contentType(MediaType.APPLICATION_JSON)
                .content(JSON.writeValueAsBytes(request))).andReturn();
        var response = mvc.perform(asyncDispatch(pending)).andReturn().getResponse();
        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(response.getContentType()).startsWith("text/event-stream");
        String frame = response.getContentAsString().replace("\r\n", "\n");
        assertThat(frame).startsWith("data:").endsWith("\n\n");
        assertThat(frame.lines().filter(line -> !line.isEmpty()).count()).isOne();
        assertThat(JSON.readTree(frame.substring(5))).isEqualTo(JSON.readTree("{\"type\":\"DONE\",\"result\":" + answer + "}"));
    }

    @ParameterizedTest @ValueSource(strings = {"bash", "shell", "sh", "python"})
    void singleFilteredPrivateTurnReturnsOnlyTheValidatedObject(String type) throws Exception {
        request.setPrompt("@knowledge:kb_main Print a greeting token=sampleValue");
        request.setOs("alpine");
        request.setLanguage("de-DE");
        request.setScriptType(type);
        var subscriptions = new AtomicInteger();
        when(model.stream(any(Prompt.class))).thenReturn(Flux.defer(() -> {
            subscriptions.incrementAndGet();
            return Flux.just(text(VALID.substring(0, 13)), text(VALID.substring(13)));
        }));
        assertThat(generate()).isEqualTo("{\"type\":\"DONE\",\"result\":" + VALID + "}");
        assertThat(subscriptions.get()).isOne();
        var captured = ArgumentCaptor.forClass(Prompt.class);
        verify(model).stream(captured.capture());
        var prompt = captured.getValue();
        assertThat(prompt.getInstructions()).hasSize(2);
        assertThat(prompt.getInstructions().get(0).getText()).contains("existingScript", "summary")
                .doesNotContain("@knowledge:", "sampleValue");
        var data = JSON.readTree(prompt.getUserMessage().getText());
        assertThat(data.path("scriptType").textValue()).isEqualTo(type);
        assertThat(data.path("language").textValue()).isEqualTo("de-DE");
        assertThat(data.path("os").textValue()).isEqualTo("alpine");
        assertThat(data.path("prompt").textValue()).isEqualTo("@knowledge:kb_main Print a greeting token=***");
        assertThat(data.has("existingScript")).isFalse();
        var options = (OpenAiChatOptions) prompt.getOptions();
        assertThat(options.getToolCallbacks()).isNullOrEmpty();
        assertThat(options.getMaxRetries()).isZero();
    }

    @Test void preservesBracketCommandsIndentationAndFinalNewlinesAtTheLimits() throws Exception {
        String original = "  [ 1 = 1 ] && echo '***'\r\n\t\r\n";
        request.setExistingScript(original);
        String modified = "\t{ echo '***'; }\n" + " ".repeat(19_980) + "\r\n\n";
        assertThat(modified).hasSize(20_000);
        var answer = JSON.createObjectNode().put("name", "n".repeat(128)).put("description", "d".repeat(512))
                .put("content", modified).put("summary", "s".repeat(2000));
        when(model.stream(any(Prompt.class))).thenReturn(Flux.just(text(answer.toString())));
        assertThat(JSON.readTree(generate()).path("result")).isEqualTo(answer);
        var captured = ArgumentCaptor.forClass(Prompt.class);
        verify(model).stream(captured.capture());
        assertThat(JSON.readTree(captured.getValue().getUserMessage().getText()).path("existingScript").textValue())
                .isEqualTo(original);
    }

    static Stream<String> invalidAnswers() {
        return Stream.of("", "[]", "null", "{}", "```json\n" + VALID + "\n```", VALID + " {}", VALID + " trailing",
                VALID.substring(1), VALID.substring(0, VALID.length() - 1), VALID.replace("\"name\"", "\"x\":1,\"name\""),
                VALID.replace("\"name\"", "\"name\":\"first\",\"name\""), VALID.replace("\"summary\"", "\"other\""),
                VALID.replace("\"Greeting\"", "1"), VALID.replace("\"Print a greeting\"", "null"),
                VALID.replace("\"echo ready\"", "[]"), VALID.replace("\"\"", "false"),
                VALID.replace("Greeting", " "), VALID.replace("Print a greeting", " "), draft("\t", ""),
                draft("echo ready", "new"), draft("echo ready\u0000", ""), draft("echo ready", " "),
                VALID.replace("Greeting", "n".repeat(129)), VALID.replace("Print a greeting", "d".repeat(513)),
                draft("x".repeat(20_001), ""), draft("[ 1 = 1 ] && echo token=sampleValue", ""),
                VALID.replace("Greeting", "token=sampleValue"),
                VALID.replace("Print a greeting", "password=sampleValue"));
    }

    @ParameterizedTest @MethodSource("invalidAnswers")
    void rejectsMalformedOrUnsafeDraftWithoutEcho(String output) {
        when(model.stream(any(Prompt.class))).thenReturn(Flux.just(text(output)));
        assertThat(generate()).isEqualTo(ERROR);
    }

    @Test void modificationRequiresSafeNonblankBoundedSummary() {
        request.setExistingScript("echo hello");
        for (String summary : List.of("", " ", "s".repeat(2001), "token=sampleValue")) {
            when(model.stream(any(Prompt.class))).thenReturn(Flux.just(text(draft("echo ready", summary))));
            assertThat(generate()).isEqualTo(ERROR);
        }
    }

    @Test void rejectsInvalidRequestAndChangedSourceBeforeModelResolution() {
        for (String source : List.of("[ 1 = 1 ] && echo password=sampleValue", "x".repeat(20_001))) {
            request.setExistingScript(source);
            assertThat(terminal(controller.generateScript(request, auth), 400)).isEqualTo(ERROR);
        }
        request.setExistingScript(null);
        request.setScriptType("bash\nextra");
        assertThat(terminal(controller.generateScript(request, auth), 400)).isEqualTo(ERROR);
        request.setScriptType("bash");
        for (String prompt : List.of(" ", "x".repeat(20_001))) {
            request.setPrompt(prompt);
            assertThat(terminal(controller.generateScript(request, auth), 400)).isEqualTo(ERROR);
        }
        verifyNoInteractions(models, usage);
    }

    @Test void activeIdentityRequiredBeforeAdmissionAndAgainAfterUsageAdmission() {
        assertThat(terminal(controller.generateScript(request, null), 401)).isEqualTo(ERROR);
        actor.setStatus(0);
        assertThat(terminal(controller.generateScript(request, auth), 403)).isEqualTo(ERROR);
        verifyNoInteractions(models, usage);
        actor.setStatus(1);
        doAnswer(call -> { actor.setStatus(0); return null; }).when(usage).record(any());
        assertThat(generate()).isEqualTo(ERROR);
        verify(model, never()).stream(any(Prompt.class));
    }

    @Test void revokedDuringGenerationWithholdsResult() {
        when(model.stream(any(Prompt.class))).thenReturn(Flux.just(text(VALID)).doOnComplete(() -> actor.setStatus(0)));
        assertThat(generate()).isEqualTo(ERROR);
    }

    static Stream<Flux<ChatResponse>> interrupted() {
        var truncated = ChatGenerationMetadata.builder().finishReasonCategory(FinishReasonCategory.TRUNCATED).build();
        var tool = AssistantMessage.builder().content(VALID).toolCalls(List.of(
                new AssistantMessage.ToolCall("id", "function", "unavailable", "{}"))).build();
        return Stream.of(Flux.empty(), Flux.just(text(VALID)).concatWith(Flux.error(new IllegalStateException("private"))),
                Flux.just(new ChatResponse(List.of(new Generation(new AssistantMessage(VALID), truncated)))),
                Flux.just(new ChatResponse(List.of(new Generation(tool)))),
                Flux.just(text(VALID), text(" ".repeat(140_000))).concatWith(Flux.never()));
    }

    @ParameterizedTest @MethodSource("interrupted")
    void neverPublishesProvisionalSuccessOrRetries(Flux<ChatResponse> stream) {
        when(model.stream(any(Prompt.class))).thenReturn(stream);
        assertThat(generate()).isEqualTo(ERROR);
        verify(model).stream(any(Prompt.class));
    }

    @Test void downstreamCancellationClosesTheOnlyProviderSubscription() throws Exception {
        var run = new AtomicReference<OrchestrationRun>();
        var started = new CountDownLatch(1);
        var cancelled = new CountDownLatch(1);
        when(model.stream(any(Prompt.class))).thenAnswer(call -> {
            run.set(OrchestrationRun.current());
            return Flux.just(text(VALID)).concatWith(Flux.<ChatResponse>never()
                    .doOnSubscribe(s -> started.countDown()).doOnCancel(cancelled::countDown));
        });
        var body = controller.generateScript(request, auth).getBody().collectList().toFuture();
        assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(body).isNotDone();
        body.cancel(true);
        assertThat(cancelled.await(5, TimeUnit.SECONDS)).isTrue();
        run.get().quiescence().get(5, TimeUnit.SECONDS);
        assertThat(run.get().isCancelled()).isTrue();
        verify(model).stream(any(Prompt.class));
    }

    @Test void unclaimedResponsesExpireWithoutInferenceAndCannotBeClaimedLate() {
        var timer = mock(Scheduler.class);
        ReflectionTestUtils.setField(controller, "timer", timer);
        var expiry = ArgumentCaptor.forClass(Runnable.class);
        when(timer.schedule(expiry.capture(), anyLong(), eq(TimeUnit.SECONDS))).thenReturn(Disposables.single());
        var admitted = Stream.generate(() -> controller.generateScript(request, auth)).limit(20).toList();
        assertThat(admitted).allMatch(r -> r.getStatusCode().value() == 200);
        assertThat(terminal(controller.generateScript(request, auth), 429)).isEqualTo(ERROR);
        var expireFirst = expiry.getAllValues().get(0);
        expireFirst.run();
        expireFirst.run();
        assertThat(terminal(admitted.get(0), 200)).isEqualTo(ERROR);
        assertThat(controller.generateScript(request, auth).getStatusCode().value()).isEqualTo(200);
        assertThat(terminal(controller.generateScript(request, auth), 429)).isEqualTo(ERROR);
        verifyNoInteractions(models, usage);
    }

    @Test void onlyFirstSubscriberCanStartGenerationOrReceiveTheResult() throws Exception {
        var started = new CountDownLatch(1);
        var answer = Sinks.<ChatResponse>one();
        when(model.stream(any(Prompt.class))).thenReturn(answer.asMono().flux().doOnSubscribe(s -> started.countDown()));
        var response = controller.generateScript(request, auth);
        verifyNoInteractions(models, usage);
        var owner = response.getBody().single().toFuture();
        assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(terminal(response, 200)).isEqualTo(ERROR);
        answer.tryEmitValue(text(VALID));
        assertThat(owner.get(5, TimeUnit.SECONDS).data().type()).isEqualTo(ScriptAiController.Type.DONE);
        assertThat(terminal(response, 200)).isEqualTo(ERROR);
        verify(model).stream(any(Prompt.class));
    }

    @Test void saturationReturns429AndCancellingQueuedRequestRestoresCapacity() throws Exception {
        var running = new CountDownLatch(4);
        var finish = Sinks.<ChatResponse>one();
        when(model.stream(any(Prompt.class))).thenReturn(finish.asMono().flux().doOnSubscribe(s -> running.countDown()));
        var active = Stream.generate(() -> controller.generateScript(request, auth).getBody().single().toFuture())
                .limit(4).toList();
        assertThat(running.await(5, TimeUnit.SECONDS)).isTrue();
        var queued = controller.generateScript(request, auth).getBody().single().toFuture();
        var reservations = Stream.generate(() -> controller.generateScript(request, auth)).limit(15).toList();
        assertThat(reservations).allMatch(r -> r.getStatusCode().value() == 200);
        assertThat(terminal(controller.generateScript(request, auth), 429)).isEqualTo(ERROR);
        queued.cancel(true);
        assertThat(controller.generateScript(request, auth).getStatusCode().value()).isEqualTo(200);
        assertThat(terminal(controller.generateScript(request, auth), 429)).isEqualTo(ERROR);
        finish.tryEmitValue(text(VALID));
        for (var body : active) assertThat(body.get(5, TimeUnit.SECONDS).data().type()).isEqualTo(ScriptAiController.Type.DONE);
        verify(model, times(4)).stream(any(Prompt.class));
    }
}

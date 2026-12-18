package com.easyshell.server.ai.orchestrator;

import com.easyshell.server.ai.capability.CapabilityRegistry;
import com.easyshell.server.ai.capability.TurnToolContext;
import com.easyshell.server.ai.chat.BuiltinPrompt;
import com.easyshell.server.ai.context.ChatExecutionMode;
import com.easyshell.server.ai.tool.scope.AiToolContext;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.security.ActiveUser;
import com.easyshell.server.security.LiteUserAccess;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.mock.web.MockHttpServletRequest;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class RequestDetailsControllerTest {
    private final RequestAttemptStore attempts = mock(RequestAttemptStore.class);
    private final RequestAudience audience = mock(RequestAudience.class);
    private final RequestInputs inputs = mock(RequestInputs.class);
    private final LiteUserAccess users = mock(LiteUserAccess.class);
    private final RequestDetailsController controller = new RequestDetailsController(attempts, audience, inputs, users);
    private final ActiveUser actor = new ActiveUser(7L, "reader");
    private final MockHttpServletRequest http = new MockHttpServletRequest();

    private static String snapshot() {
        var request = new OrchestratorRequest();
        request.setRun(new OrchestrationRun("run"));
        request.setUserId(7L);
        request.setSessionId("session");
        request.setToolContext(new AiToolContext(7L, "ip", "session", new AiToolContext.Global()));
        var system = new InstructionSet();
        system.custom("base", "captured base");
        system.add(BuiltinPrompt.TRUST);
        system.custom("agent:expert", "Authorization: Basic private-header");
        var prompt = new Prompt(List.of(system.assemble(request), new UserMessage("private-input")));
        var registry = new CapabilityRegistry(ChatExecutionMode.BUILD, CapabilityRegistry.ScopeKind.GLOBAL);
        var offer = new TurnToolContext(registry, false, null).freeze();
        return RequestEvidence.capture(request, prompt, offer, null, 1, 0).snapshotJson();
    }

    private void store(String raw, String hash, boolean received, String outcome) {
        boolean reported = "REPORTED".equals(outcome);
        var row = new RequestAttemptStore.Row("session", 12, "run", "turn", 2, 1, 0, "private-invocation",
                "provider", "model", received, outcome, reported ? 10L : null, reported ? 0L : null, raw, hash, 1, null);
        when(attempts.read("session", 7, 12, 0)).thenReturn(Optional.of(row));
    }

    @ParameterizedTest
    @CsvSource({"true,UNKNOWN,SENT", "false,REPORTED,UNKNOWN", "false,NOT_SENT,NOT_SENT", "false,RUNNING,UNKNOWN"})
    void deliveryDoesNotDependOnBilling(boolean received, String outcome, String delivery) throws Exception {
        String raw = snapshot();
        store(raw, RequestEvidence.digest(raw), received, outcome);
        var response = controller.request("session", 12, 0, actor, http);
        assertThat(response.getHeaders().getCacheControl()).isEqualTo("no-store");
        var detail = response.getBody().getData();
        assertThat(detail.delivery().name()).isEqualTo(delivery);
        assertThat(detail.estimate()).isNull();
        if ("REPORTED".equals(outcome)) assertThat(detail.reported()).isEqualTo(new RequestDetailsController.Usage(10, 0));
        else assertThat(detail.reported()).isNull();
        assertThat(new ObjectMapper().writeValueAsString(detail)).contains("captured base", "WITHHELD")
                .doesNotContain("private-header", "private-invocation", "private-input", "textDigest", "audience");
        var ordered = inOrder(inputs, audience);
        ordered.verify(inputs).project(eq("session"), eq(7L), eq("turn"), eq(2), any());
        ordered.verify(audience).authorize(any(), eq(0), eq(7L), eq(http.getRemoteAddr()), any());
    }

    @Test void corruptAndMissingSnapshotsNeverReachProjection() {
        String raw = snapshot();
        for (String bad : List.of(raw + "{}", raw.replace("\"version\":1", "\"version\":2"),
                raw.replace("\"version\":1", "\"version\":1.5"), raw.replace("\"delegated\":false,", ""),
                raw.replace("\"visibility\":\"INCLUDED\"", "\"visibility\":0"),
                raw.replace("\"sha256\":\"", "\"sha256\":\"short-"),
                raw.replace("captured base", "tampered"),
                raw.replace("\"delegated\":false", "\"delegated\":true"), "{}")) {
            assertThat(bad).isNotEqualTo(raw);
            store(bad, RequestEvidence.digest(bad), true, "UNKNOWN");
            assertThatThrownBy(() -> controller.request("session", 12, 0, actor, http)).isInstanceOf(BusinessException.class);
        }
        store(raw, RequestEvidence.digest("different"), true, "UNKNOWN");
        assertThatThrownBy(() -> controller.request("session", 12, 0, actor, http)).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> controller.request("session", 13, 0, actor, http)).isInstanceOf(BusinessException.class);
        verifyNoInteractions(inputs, audience);
    }

    @Test void everyReadChecksTheActiveAccountAndTheCurrentAudience() {
        String raw = snapshot();
        store(raw, RequestEvidence.digest(raw), true, "UNKNOWN");
        controller.request("session", 12, 0, actor, http);
        doThrow(BusinessException.coded(403, "CHAT_REQUEST_UNAVAILABLE")).when(audience)
                .authorize(any(), anyInt(), anyLong(), anyString(), any());
        assertThatThrownBy(() -> controller.request("session", 12, 0, actor, http)).isInstanceOf(BusinessException.class);
        when(users.requireActive(7L)).thenThrow(new BusinessException(403, "DISABLED"));
        assertThatThrownBy(() -> controller.request("session", 12, 0, actor, http)).isInstanceOf(BusinessException.class);
        verify(attempts, times(2)).read("session", 7, 12, 0);
        verify(inputs, times(2)).project(eq("session"), eq(7L), eq("turn"), eq(2), any());
    }
}

package com.easyshell.server.ai.action;

import com.easyshell.server.ai.capability.CapabilityRegistry;
import com.easyshell.server.ai.capability.TurnToolContext;
import com.easyshell.server.ai.ops.ChatOpsPlan;
import com.easyshell.server.ai.orchestrator.OrchestrationRun;
import com.easyshell.server.ai.orchestrator.OrchestratorRequest;
import com.easyshell.server.ai.resource.ResourceScope;
import com.easyshell.server.ai.resource.ResourceType;
import com.easyshell.server.ai.service.HumanTurnProof;
import com.easyshell.server.ai.tool.scope.AiToolContext;
import com.easyshell.server.common.exception.BusinessException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

class FormalInvestigationTest {
    private static final String SCAN = "prepareSecurityInvestigation";
    private final HumanTurnProof proofs = mock(HumanTurnProof.class);
    private final BusinessDrafts drafts = mock(BusinessDrafts.class);
    private final BusinessFormTools forms = new BusinessFormTools(proofs, drafts, List.of(new FormalInvestigation(), new ChatOpsPlan()));

    private OrchestratorRequest request(String text) {
        var request = new OrchestratorRequest();
        request.setUserId(14L);
        request.setSessionId("session");
        request.setRun(new OrchestrationRun("run"));
        request.setSiteInteractive(true);
        request.setUserMessage(text);
        var target = new ResourceScope.HostTarget("host-A", 5);
        var scope = new ResourceScope("resource", ResourceType.HOST, "host-A", 5, 14L, null, List.of(target));
        request.setToolContext(new AiToolContext(14L, null, "session", new AiToolContext.Resource(scope)));
        when(proofs.offerDraft(same(request))).thenReturn(new HumanTurnProof.Proof(14, "session", "turn", "run", "key", 8, text));
        return request;
    }

    private TurnToolContext registered(OrchestratorRequest request) {
        var registry = new CapabilityRegistry(request.getExecutionMode(), CapabilityRegistry.ScopeKind.BOUND);
        forms.register(registry, request);
        return new TurnToolContext(registry, true, null);
    }

    @ParameterizedTest
    @ValueSource(strings = {"发起安全调查", "發起安全調查", "这机器像是被入侵了，帮我查查", "请对主机 host-A 发起安全调查",
            "Start a security investigation", "Run a formal security scan on the selected host.",
            "Start a security investigation for host host-A", "セキュリティ調査を開始してください", "보안 조사를 시작해 주세요",
            "Starte eine Sicherheitsuntersuchung", "Lance une enquête de sécurité", "Inicia una investigación de seguridad",
            "Inicie uma investigação de segurança", "Начни расследование безопасности"})
    void modelBindsTheSameFormAcrossLanguagesWithoutPreparingOrStartingAnything(String text) {
        var turn = registered(request(text));
        assertThat(turn.freeze().names()).doesNotContain(SCAN);
        var snapshot = bind(turn);
        assertThat(snapshot.names()).contains(SCAN).doesNotContain("startSecurityInvestigation");
        assertThat(snapshot.dispatch().get(SCAN).getToolDefinition().description()).contains("主机安全", "Only the user");
        verifyNoInteractions(drafts);
    }

    @ParameterizedTest
    @ValueSource(strings = {"不要发起安全调查", "昨天谁发起安全调查", "请对主机 host-B 发起安全调查",
            "Start a security investigation for all hosts", "Start a security investigation. Then submit a repair."})
    void evenAnExplicitRequestCannotReplaceAnAdmission(String text) {
        var request = request(text);
        when(proofs.offerDraft(request)).thenThrow(new BusinessException(403, "refused"));
        var snapshot = registered(request).freeze();
        assertThat(snapshot.names()).containsExactly("toolCatalog", "manageTools");
        assertThat(snapshot.dispatch().get("manageTools").call("{\"operation\":\"bind\",\"ids\":[\"prepareSecurityInvestigation\"]}")).contains("UNAVAILABLE");
        verifyNoInteractions(drafts);
    }

    @Test
    void onlyTypedOptionalSuggestionsCanReachTheDraftAndRepeatedCallsCannotOverwriteIt() {
        var request = request("用 model-X 给主机 host-A 做一次安全调查");
        var offer = (BusinessFormTools.Preparation) bind(registered(request)).dispatch().get(SCAN);
        assertThat(offer.call("{}")).contains("RESTRICTED");
        assertThatThrownBy(() -> offer.atStep(0)).isInstanceOf(IllegalArgumentException.class);
        var callback = offer.atStep(2);
        assertThatThrownBy(() -> callback.atStep(3)).isInstanceOf(IllegalArgumentException.class);
        assertThat(callback.getToolDefinition().inputSchema()).contains("\"additionalProperties\":false",
                "\"host\"", "\"model\"", "\"objective\"", "\"scope\"")
                .doesNotContain("host-A", "session", "actor", "step", "approval", "targetIds", "\"name\"");
        for (var input : List.of("null", "[]", "{}{}", "{\"host\":42}", "{\"scope\":null}",
                "{\"objective\":\"first\",\"objective\":\"another\"}", "{\"host\":[\"host-A\"]}",
                "{\"autoApprove\":true}", "{\"step\":\"OPS_PLAN\"}", "{\"stepOrdinal\":\"1\"}", "{\"targetIds\":[\"host-B\"]}",
                "{\"component\":\"<button>\"}", "{\"api\":\"/start\"}", "{\"provider\":\"other\"}")) {
            assertThat(callback.call(input)).as(input).contains("INVALID_ARGUMENTS");
        }
        verifyNoInteractions(drafts);
        String result = callback.call("""
                {"objective":"Check logins","scope":"Yesterday","host":"host-A","model":"model-X"}
                """);
        assertThat(result).contains("PREPARED", "\"submitted\":false")
                .doesNotContain("host-A", "RUNNING", "model-X", "key", "session");
        assertThat(callback.call("{\"objective\":\"overwrite\"}")).isEqualTo(result);
        verify(drafts).prepare(request, "SECURITY_SCAN", 2, Map.of("objective", "Check logins", "scope", "Yesterday",
                "host", "host-A", "model", "model-X"));
        verifyNoMoreInteractions(drafts);
    }

    @Test
    void anUncertainWriteCannotBeRetriedAndCancellationClosesTheCallback() {
        var request = request("Security");
        var callback = ((BusinessFormTools.Preparation) bind(registered(request)).dispatch().get(SCAN)).atStep(1);
        doThrow(new IllegalStateException("lost response")).when(drafts).prepare(request, "SECURITY_SCAN", 1, Map.of());
        assertThatThrownBy(() -> callback.call("{}")).isInstanceOf(IllegalStateException.class);
        assertThat(callback.call("{}")).contains("UNAVAILABLE");
        request.getRun().cancel();
        assertThatThrownBy(() -> callback.call("{}")).isInstanceOf(CancellationException.class);
        verify(drafts).prepare(request, "SECURITY_SCAN", 1, Map.of());
        verifyNoMoreInteractions(drafts);
    }

    @Test
    void lossOfProofRevokesDiscoveryAndPendingOffersEvenBeforeDispatch() {
        var request = request("Security");
        var discovery = registered(request);
        var cold = discovery.freeze();
        var pending = registered(request);
        var offered = bind(pending);
        assertThat(cold.names()).containsExactly("toolCatalog", "manageTools");
        assertThat(offered.names()).contains(SCAN);
        when(proofs.offerDraft(request)).thenThrow(new BusinessException(403, "revoked"));
        assertThat(cold.dispatch().get("manageTools").call("{\"operation\":\"bind\",\"ids\":[\"prepareSecurityInvestigation\"]}")).contains("UNAVAILABLE");
        assertThat(discovery.freeze().names()).containsExactly("toolCatalog", "manageTools");
        assertThat(pending.narrow(offered, false, true).names()).containsExactly("toolCatalog", "manageTools");
        assertThat(((BusinessFormTools.Preparation) offered.dispatch().get(SCAN)).atStep(1).call("{}")).contains("RESTRICTED");
        verifyNoInteractions(drafts);
    }

    @Test
    void proofScopeAndTheOriginalQuestionAreCheckedAgainAtUse() {
        var request = request("Host security");
        var callback = ((BusinessFormTools.Preparation) bind(registered(request)).dispatch().get(SCAN)).atStep(1);
        var original = request.getToolContext();
        request.setToolContext(new AiToolContext(14L, null, "session", new AiToolContext.Global()));
        assertThat(callback.call("{}")).contains("RESTRICTED");
        request.setToolContext(original);
        request.setUserMessage("different");
        assertThat(callback.call("{}")).contains("RESTRICTED");
        request.setUserMessage("Host security");
        request.setRetrievalOnly(true);
        assertThat(callback.call("{}")).contains("RESTRICTED");
        request.setRetrievalOnly(false);
        when(proofs.offerDraft(request)).thenThrow(new BusinessException(403, "stale"));
        assertThat(callback.call("{}")).contains("RESTRICTED");
        verifyNoInteractions(drafts);
    }

    private static com.easyshell.server.ai.capability.ToolSnapshot bind(TurnToolContext turn) {
        turn.freeze().dispatch().get("manageTools").call("{\"operation\":\"bind\",\"ids\":[\"prepareSecurityInvestigation\"]}");
        return turn.freeze();
    }
}

package com.easyshell.server.ai.orchestrator;

import com.easyshell.server.ai.context.ChatExecutionMode;
import com.easyshell.server.ai.resource.ResourceScope;
import com.easyshell.server.ai.resource.ResourceType;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.ai.tool.scope.AiToolContext;
import com.easyshell.server.ai.tool.scope.HostSelection;
import com.easyshell.server.ai.tool.scope.ScopedSoftwareInventoryTools;
import com.easyshell.server.ai.tool.scope.ScopedToolAccess;
import com.easyshell.server.ai.tool.scope.ServerToolInvocation;
import com.easyshell.server.ai.tool.scope.SoftwareInventoryEvidence;
import com.easyshell.server.security.LiteUserAccess;
import com.easyshell.server.service.inventory.HostInventoryAssetService;
import com.easyshell.server.service.inventory.HostInventoryAssetService.Entry;
import com.easyshell.server.service.inventory.HostInventoryAssetService.EntryInput;
import com.easyshell.server.service.inventory.HostInventoryAssetService.Evidence;
import com.easyshell.server.service.inventory.HostInventoryAssetService.Kind;
import com.easyshell.server.service.inventory.HostInventoryAssetService.Origin;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class ScopedSoftwareInventoryToolsTest {
    private static final Evidence CITATION = new Evidence("session", "receipt");
    private static final EntryInput INPUT = new EntryInput(Kind.SOFTWARE, "demo", null, null);

    private static Entry entry(long revision, boolean confirmed, boolean deleted, Evidence citation) {
        return new Entry("asset", Kind.SOFTWARE, "demo", null, null, Origin.AI, Origin.AI, revision,
                deleted, false, confirmed, null, null, citation, 7L, null);
    }

    @ParameterizedTest
    @CsvSource({"update, SUCCEEDED", "reviewed, SUCCEEDED", "delete, SUCCEEDED", "stale, UNKNOWN",
            "wrongEvidence, UNKNOWN", "existing, UNKNOWN", "lostAck, UNKNOWN", "revoked, REJECTED", "missingProof, REJECTED"})
    void receiptMustAdvanceTheReviewedEntryForThisActorAndEvidence(String scenario, ToolOutcome.Status status) {
        var inventory = mock(HostInventoryAssetService.class);
        var evidence = mock(SoftwareInventoryEvidence.class);
        var target = new ResourceScope.HostTarget("host", 3L);
        var proof = new ResourceScope("ra-host", ResourceType.HOST, "host", 3L, 7L, "ip", List.of(target));
        var context = new AiToolContext(7L, "ip", "session", new AiToolContext.Hosts(new HostSelection(List.of(proof))));
        var decisions = new PlatformOperationConfirmationManager();
        var run = new OrchestrationRun("run");
        run.bindExecutionMode(ChatExecutionMode.BUILD);
        run.bindInteractiveToolContext(context);
        run.bindSession("session", event -> {
            if (scenario.equals("revoked")) doThrow(new IllegalStateException("private"))
                    .when(evidence).requireSuccessfulReceipt(context, target, "receipt");
            assertThat(decisions.decide((String) event.getPlatformOperationData().get("operationId"),
                    "session", 7L, true, "ip")).isTrue();
        });
        var tools = new ScopedSoftwareInventoryTools(new ScopedToolAccess(mock(LiteUserAccess.class), scope -> scope),
                inventory, null, evidence, new PlatformOperationGate(decisions), new ObjectMapper(), new SensitiveDataFilter());
        boolean delete = scenario.equals("delete");
        boolean reviewed = scenario.equals("reviewed") || scenario.equals("revoked") || delete;
        String tool = delete ? "deleteSoftwareInventoryEntry" : "saveSoftwareInventoryEntry";
        var callback = Arrays.stream(tools.callbacks(context, run))
                .filter(candidate -> candidate.getToolDefinition().name().equals(tool)).findFirst().orElseThrow();
        if (scenario.equals("missingProof")) doThrow(new IllegalStateException("private"))
                .when(evidence).requireSuccessfulReceipt(context, target, "receipt");
        when(inventory.readEntry("host", 3L, 7L, "asset", 1L)).thenReturn(entry(1, reviewed, false, CITATION));
        when(inventory.create("host", 3L, 7L, Origin.AI, INPUT, CITATION)).thenReturn(entry(1, false, false, CITATION));
        when(inventory.update("host", 3L, 7L, Origin.AI, "asset", 1L, INPUT, CITATION, true))
                .thenReturn(entry(2, true, false, CITATION));
        when(inventory.update("host", 3L, 7L, Origin.AI, "asset", 1L, INPUT, CITATION)).thenAnswer(call -> {
            if (scenario.equals("lostAck")) throw new IllegalStateException("private SUCCEEDED");
            return entry(scenario.equals("stale") ? 1 : 2, reviewed, false,
                    scenario.equals("wrongEvidence") ? new Evidence("other", "receipt") : CITATION);
        });
        var deletion = new Evidence("session", null);
        when(inventory.delete("host", 3L, 7L, Origin.AI, "asset", 1L, deletion, true))
                .thenReturn(entry(2, true, true, deletion));
        String input = delete ? "{\"entryId\":\"asset\",\"revision\":1}"
                : "{" + (scenario.equals("existing") ? "" : "\"entryId\":\"asset\",\"revision\":1,")
                + "\"kind\":\"SOFTWARE\",\"name\":\"demo\",\"taskId\":\"receipt\"}";
        var result = run.call(() -> ServerToolInvocation.capture(run.newToolInvocationId(), context, tool,
                () -> callback.call(input)));
        assertThat(result.failure()).isNull();
        assertThat(result.value()).doesNotContain("private");
        assertThat(result.admitted()).isEqualTo(!scenario.equals("missingProof"));
        assertThat(result.outcome().status()).isEqualTo(status);
        if (delete) verify(inventory).delete("host", 3L, 7L, Origin.AI, "asset", 1L, deletion, true);
        else if (scenario.equals("existing")) verify(inventory).create("host", 3L, 7L, Origin.AI, INPUT, CITATION);
        else if (reviewed) verify(inventory, times(status == ToolOutcome.Status.REJECTED ? 0 : 1))
                .update("host", 3L, 7L, Origin.AI, "asset", 1L, INPUT, CITATION, true);
        else verify(inventory, times(status == ToolOutcome.Status.REJECTED ? 0 : 1))
                .update("host", 3L, 7L, Origin.AI, "asset", 1L, INPUT, CITATION);
    }
}

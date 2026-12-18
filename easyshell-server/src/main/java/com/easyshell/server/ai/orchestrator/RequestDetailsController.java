package com.easyshell.server.ai.orchestrator;

import com.easyshell.server.ai.config.PromptSettings;
import com.easyshell.server.ai.context.ChatExecutionMode;
import com.easyshell.server.ai.usage.ActualUsageRecorder.Outcome;
import com.easyshell.server.common.result.R;
import com.easyshell.server.security.ActiveUser;
import com.easyshell.server.security.CurrentUser;
import com.easyshell.server.security.LiteUserAccess;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/** One historical provider request per read. Internal proofs never cross the HTTP boundary. */
@RestController
@RequiredArgsConstructor
@PreAuthorize("hasRole('USER')")
public class RequestDetailsController {
    private final RequestAttemptStore attempts;
    private final RequestAudience audience;
    private final RequestInputs inputs;
    private final LiteUserAccess users;

    enum Delivery { SENT, NOT_SENT, UNKNOWN }
    record Usage(long input, long output) {}
    record Instruction(String content, List<InstructionSet.Source> sources) {}
    record Tool(String name, int contractVersion, String sha256, String description, String inputSchema,
                InstructionSet.Visibility visibility) {}
    record Detail(String sessionId, long messageId, String runId, String turnId, int attemptNo, int step, int total,
                  int iteration, int retry, Delivery delivery, Outcome outcome, String provider, String model,
                  ChatExecutionMode mode, Usage reported, RequestWindow estimate, boolean compacted,
                  List<Instruction> instructions, String retryInstruction, List<RequestInputs.Input> inputs,
                  Long bindingRevision, int schemaBytes, String offerDigest, List<Tool> tools) {}

    @GetMapping("/api/v1/ai/chat/sessions/{sessionId}/messages/{messageId}/requests")
    public ResponseEntity<R<Detail>> request(@PathVariable String sessionId, @PathVariable long messageId,
                                              @RequestParam(defaultValue = "0") int step,
                                              @CurrentUser ActiveUser user, HttpServletRequest http) {
        long actor = user.id();
        users.requireActive(actor);
        if (sessionId.isBlank() || sessionId.length() > 64 || messageId <= 0 || step < 0) throw RequestEvidence.invalid();
        var row = attempts.read(sessionId, actor, messageId, step).orElseThrow(RequestEvidence::invalid);
        if (!sessionId.equals(row.sessionId()) || messageId != row.messageId() || step >= row.total()) {
            throw RequestEvidence.invalid();
        }
        var snapshot = RequestEvidence.verified(row.snapshotJson(), row.snapshotSha256(), row.retry());
        var context = inputs.project(sessionId, actor, row.turnId(), row.attemptNo(), snapshot);
        var detail = project(row, step, snapshot, context);
        audience.authorize(row, step, actor, http.getRemoteAddr(), snapshot);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(R.ok(detail));
    }

    private static Detail project(RequestAttemptStore.Row row, int step, RequestEvidence.Snapshot snapshot,
                                  List<RequestInputs.Input> inputs) {
        Outcome outcome;
        try {
            outcome = Outcome.valueOf(row.outcome());
        } catch (IllegalArgumentException | NullPointerException malformed) {
            throw RequestEvidence.invalid();
        }
        if (outcome == Outcome.NOT_SENT && row.received()) throw RequestEvidence.invalid();
        var delivery = row.received() ? Delivery.SENT : outcome == Outcome.NOT_SENT ? Delivery.NOT_SENT : Delivery.UNKNOWN;
        Usage usage = null;
        if (outcome == Outcome.REPORTED) {
            if (row.inputTokens() == null || row.outputTokens() == null || row.inputTokens() < 0 || row.outputTokens() < 0) {
                throw RequestEvidence.invalid();
            }
            usage = new Usage(row.inputTokens(), row.outputTokens());
        }
        var instructions = snapshot.instructions().stream().map(instruction -> new Instruction(
                PromptSettings.safeText(instruction.content()), instruction.sources())).toList();
        var tools = snapshot.tools().stream().map(RequestDetailsController::tool).toList();
        return new Detail(row.sessionId(), row.messageId(), row.runId(), row.turnId(), row.attemptNo(), step, row.total(),
                row.iteration(), row.retry(), delivery, outcome, PromptSettings.safeText(row.provider()),
                PromptSettings.safeText(row.model()), snapshot.mode(), usage, snapshot.estimate(), snapshot.compacted(),
                instructions, snapshot.retryInstruction() == null ? null : PromptSettings.safeText(snapshot.retryInstruction().content()),
                inputs, snapshot.bindingRevision(), snapshot.schemaBytes(), snapshot.offerDigest(), tools);
    }

    private static Tool tool(RequestEvidence.Definition definition) {
        var id = definition.identity();
        boolean included = definition.visibility() == InstructionSet.Visibility.INCLUDED
                && RequestEvidence.safeDefinition(definition.description(), definition.inputSchema());
        return new Tool(id.capabilityKey(), id.contractVersion(), id.definitionDigest(), included ? definition.description() : null,
                included ? definition.inputSchema() : null, included ? InstructionSet.Visibility.INCLUDED : InstructionSet.Visibility.WITHHELD);
    }
}

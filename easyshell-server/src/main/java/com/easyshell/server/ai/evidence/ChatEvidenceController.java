package com.easyshell.server.ai.evidence;

import com.easyshell.server.ai.knowledge.SessionMaterials;
import com.easyshell.server.common.result.R;
import com.easyshell.server.security.ActiveUser;
import com.easyshell.server.security.CurrentUser;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

@RestController
@RequiredArgsConstructor
@PreAuthorize("hasRole('USER')")
public class ChatEvidenceController {
    private final ChatEvidence evidence;
    private final SessionMaterials materials;

    @GetMapping("/api/v1/ai/chat/sessions/{sessionId}/evidence")
    public R<ChatEvidence.Response> evidence(@PathVariable String sessionId,
                                             @RequestParam(required = false) Long messageId,
                                             @RequestParam(required = false) String runId,
                                             @CurrentUser ActiveUser actor) {
        return R.ok(evidence.read(sessionId, messageId, runId, actor.id()));
    }

    @GetMapping("/api/v1/ai/chat/sessions/{sessionId}/materials/{ref}")
    public R<Map<String, Object>> material(@PathVariable String sessionId, @PathVariable String ref,
                                           @RequestParam(required = false) String cursor,
                                           @CurrentUser ActiveUser actor) {
        return R.ok(materials.read(actor.id(), sessionId, ref, "CURRENT", cursor));
    }
}

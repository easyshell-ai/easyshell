package com.easyshell.server.ai.ops.interaction;

import com.easyshell.server.common.result.R;
import com.easyshell.server.security.ActiveUser;
import com.easyshell.server.security.CurrentUser;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/ai/ops/sessions/{sessionId}/inquiries")
@PreAuthorize("hasRole('USER')")
@RequiredArgsConstructor
public class AiOpsInquiryController {
    private final AiOpsInquiries inquiries;

    public record Question(String question, String taskId, String revision) {}

    @GetMapping
    public R<AiOpsInquiries.Snapshot> list(@PathVariable String sessionId, @CurrentUser ActiveUser actor,
            @RequestParam String taskId, @RequestHeader(value = "Idempotency-Key", required = false) String key) {
        return R.ok(inquiries.read(sessionId, actor.id(), taskId, key));
    }

    @PostMapping
    public R<AiOpsInquiries.Snapshot> answer(@PathVariable String sessionId, @RequestBody Question question,
            @RequestHeader("Idempotency-Key") String key, @CurrentUser ActiveUser actor) {
        return R.ok(inquiries.answer(sessionId, actor.id(), question.taskId(), key, question.revision(), question.question()));
    }
}

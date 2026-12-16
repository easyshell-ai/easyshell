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
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@RestController
@RequestMapping("/api/v1/ai/ops/sessions/{sessionId}/inquiries")
@PreAuthorize("hasRole('USER')")
@RequiredArgsConstructor
public class AiOpsInquiryController {
    private final AiOpsInquiries inquiries;

    public record Question(String question, String taskId) {}

    @GetMapping
    public R<List<AiOpsInquiries.Reply>> list(@PathVariable String sessionId, @CurrentUser ActiveUser actor,
                                             @RequestParam(required = false) String taskId) {
        return R.ok(inquiries.list(sessionId, actor.id(), taskId));
    }

    @PostMapping
    public R<AiOpsInquiries.Reply> answer(@PathVariable String sessionId, @RequestBody Question question,
                                         @CurrentUser ActiveUser actor) {
        return R.ok(inquiries.answer(sessionId, actor.id(), question.question(), question.taskId()));
    }
}

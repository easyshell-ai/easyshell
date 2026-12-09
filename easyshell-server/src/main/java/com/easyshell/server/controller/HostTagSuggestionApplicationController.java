package com.easyshell.server.controller;

import com.easyshell.server.common.result.R;
import com.easyshell.server.security.ActiveUser;
import com.easyshell.server.security.CurrentUser;
import com.easyshell.server.service.tagsuggestion.TagSuggestionApplication;
import com.easyshell.server.service.tagsuggestion.TagSuggestionApplication.Confirmation;
import com.easyshell.server.service.tagsuggestion.TagSuggestionApplication.Retry;
import com.easyshell.server.service.tagsuggestion.TagSuggestionApplicationService;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/hosts/tag-suggestions/{proposalId}/applications")
@RequiredArgsConstructor
public class HostTagSuggestionApplicationController {
    private final TagSuggestionApplicationService applications;

    @PostMapping
    public R<TagSuggestionApplication> confirm(@PathVariable String proposalId,
                                               @RequestBody(required = false) Confirmation confirmation,
                                               @CurrentUser ActiveUser actor, HttpServletRequest request) {
        return R.ok(applications.confirm(proposalId, confirmation, actor, request.getRemoteAddr()));
    }

    @GetMapping("/{applicationId}")
    public R<TagSuggestionApplication> get(@PathVariable String proposalId, @PathVariable String applicationId,
                                           @CurrentUser ActiveUser actor) {
        return R.ok(applications.get(proposalId, applicationId, actor.id()));
    }

    @PostMapping("/{applicationId}/retry")
    public R<TagSuggestionApplication> retry(@PathVariable String proposalId, @PathVariable String applicationId,
                                             @RequestBody(required = false) Retry retry, @CurrentUser ActiveUser actor,
                                             HttpServletRequest request) {
        return R.ok(applications.retry(proposalId, applicationId, retry, actor, request.getRemoteAddr()));
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    public R<Void> malformedBody(HttpServletRequest request) {
        String code = request.getRequestURI().endsWith("/retry")
                ? "TAG_SUGGESTIONS_INVALID_RETRY" : "TAG_SUGGESTIONS_INVALID_SELECTION";
        return R.fail(400, "Invalid tag suggestion request body", code);
    }
}

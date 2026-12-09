package com.easyshell.server.controller;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.common.result.R;
import com.easyshell.server.security.ActiveUser;
import com.easyshell.server.security.CurrentUser;
import com.easyshell.server.service.tagsuggestion.TagSuggestionProposal;
import com.easyshell.server.service.tagsuggestion.TagSuggestionProposalService;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.List;

@RestController
@RequestMapping("/api/v1/hosts/tag-suggestions")
public class HostTagSuggestionController {
    private static final String INVALID_REQUEST = "Expected an array of selected host IDs";
    private final TagSuggestionProposalService proposals;

    public HostTagSuggestionController(TagSuggestionProposalService proposals) {
        this.proposals = proposals;
    }

    @PostMapping
    public R<TagSuggestionProposal> generate(@RequestBody JsonNode request, @CurrentUser ActiveUser actor) {
        JsonNode ids = request.path("agentIds");
        if (!request.isObject() || request.size() != 1 || !ids.isArray()
                || ids.isEmpty() || ids.size() > TagSuggestionProposalService.MAX_HOSTS) throw invalidRequest();
        List<String> selected = new ArrayList<>();
        for (JsonNode id : ids) {
            if (!id.isTextual()) throw invalidRequest();
            selected.add(id.textValue());
        }
        return R.ok(proposals.generate(actor.id(), selected));
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<R<Void>> unreadableRequest() {
        return ResponseEntity.badRequest().body(R.fail(400, INVALID_REQUEST));
    }

    private static BusinessException invalidRequest() {
        return new BusinessException(400, INVALID_REQUEST);
    }
}

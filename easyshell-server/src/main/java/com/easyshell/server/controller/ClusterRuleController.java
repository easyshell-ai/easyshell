package com.easyshell.server.controller;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.common.result.R;
import com.easyshell.server.security.ActiveUser;
import com.easyshell.server.security.CurrentUser;
import com.easyshell.server.service.classification.RuleMembership;
import com.easyshell.server.service.classification.RuleService;
import com.easyshell.server.service.classification.RuleShellService;
import com.easyshell.server.service.classification.RuleTemplateService;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.MapperFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.cfg.CoercionAction;
import com.fasterxml.jackson.databind.cfg.CoercionInputShape;
import com.fasterxml.jackson.databind.type.LogicalType;
import jakarta.servlet.http.HttpServletRequest;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.util.List;

import static com.easyshell.server.service.classification.RuleModels.*;

@RestController
@RequestMapping("/api/v1/cluster")
@Slf4j
public class ClusterRuleController {
    private static final int MAX_REQUEST_BYTES = 256 * 1024;
    private final RuleService rules;
    private final ObjectProvider<RuleMembership> membership;
    private final ObjectMapper requests;
    private final RuleShellService shell;
    private final RuleTemplateService templates;

    @SuppressWarnings("deprecation")
    public ClusterRuleController(RuleService rules, ObjectProvider<RuleMembership> membership, ObjectMapper json,
                                 RuleShellService shell, RuleTemplateService templates) {
        this.rules = rules;
        this.membership = membership;
        this.shell = shell;
        this.templates = templates;
        this.requests = json.copy()
                .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
                .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS,
                        DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES,
                        DeserializationFeature.FAIL_ON_NUMBERS_FOR_ENUMS)
                .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
                .disable(MapperFeature.ALLOW_COERCION_OF_SCALARS);
        this.requests.coercionConfigFor(LogicalType.Textual)
                .setCoercion(CoercionInputShape.Integer, CoercionAction.Fail)
                .setCoercion(CoercionInputShape.Float, CoercionAction.Fail)
                .setCoercion(CoercionInputShape.Boolean, CoercionAction.Fail);
    }

    @GetMapping("/rules/templates")
    public R<List<SavedTemplate>> templates(@CurrentUser ActiveUser actor) {
        return R.ok(templates.list(actor.id()));
    }

    @PostMapping(path = "/rules/templates", consumes = MediaType.APPLICATION_JSON_VALUE)
    public R<SavedTemplate> saveTemplate(@CurrentUser ActiveUser actor, HttpServletRequest request) {
        return R.ok(templates.save(actor.id(), null, read(readBody(request), TemplateDraft.class)));
    }

    @PutMapping(path = "/rules/templates/{id}", consumes = MediaType.APPLICATION_JSON_VALUE)
    public R<SavedTemplate> updateTemplate(@PathVariable String id, @CurrentUser ActiveUser actor, HttpServletRequest request) {
        return R.ok(templates.save(actor.id(), id, read(readBody(request), TemplateDraft.class)));
    }

    @DeleteMapping("/rules/templates/{id}")
    public R<Void> deleteTemplate(@PathVariable String id, @CurrentUser ActiveUser actor) {
        templates.delete(actor.id(), id);
        return R.ok();
    }

    @PostMapping(path = "/rules/shell-tests", consumes = MediaType.APPLICATION_JSON_VALUE)
    public R<ShellTestResult> testShell(@CurrentUser ActiveUser actor, HttpServletRequest request) {
        return R.ok(shell.test(actor.id(), read(readBody(request), ShellTest.class)));
    }

    @GetMapping("/rules/shell-tests/{id}")
    public R<ShellTestResult> shellResult(@PathVariable String id, @RequestParam String agentId, @CurrentUser ActiveUser actor) {
        return R.ok(shell.readTest(actor.id(), agentId, id));
    }

    @PostMapping(path = "/rules/preview", consumes = MediaType.APPLICATION_JSON_VALUE)
    public R<Preview> previewNew(@CurrentUser ActiveUser actor, HttpServletRequest request) {
        return R.ok(rules.preview(null, actor.id(), read(readBody(request), Draft.class)));
    }

    @PostMapping(path = "/{id}/rule/preview", consumes = MediaType.APPLICATION_JSON_VALUE)
    public R<Preview> previewEdit(@PathVariable long id, @CurrentUser ActiveUser actor,
                                  HttpServletRequest request) {
        return R.ok(rules.preview(id, actor.id(), read(readBody(request), Draft.class)));
    }

    @GetMapping("/rules/previews/{previewId}/hosts")
    public R<Page<HostResult>> previewHosts(@PathVariable String previewId, @RequestParam Impact impact,
                                           @RequestParam(defaultValue = "1") int page,
                                           @RequestParam(defaultValue = "20") int size,
                                           @CurrentUser ActiveUser actor) {
        return R.ok(rules.previewHosts(actor.id(), previewId, impact, page, size));
    }

    @PostMapping(path = "/rules", consumes = MediaType.APPLICATION_JSON_VALUE)
    public R<Published> publishNew(@CurrentUser ActiveUser actor, HttpServletRequest request) {
        var confirm = approval(request);
        return R.ok(confirm.appearance() == null
                ? rules.publish(null, actor.id(), confirm.previewId())
                : rules.publishNew(actor.id(), confirm.previewId(), confirm.appearance()));
    }

    @PutMapping(path = "/{id}/rule", consumes = MediaType.APPLICATION_JSON_VALUE)
    public R<Published> publishEdit(@PathVariable long id, @CurrentUser ActiveUser actor,
                                    HttpServletRequest request) {
        var confirm = approval(request);
        if (confirm.appearance() != null) throw invalidRequest();
        return R.ok(rules.publish(id, actor.id(), confirm.previewId()));
    }

    @GetMapping("/{id}/rule")
    public R<Overview> overview(@PathVariable long id, @CurrentUser ActiveUser actor) {
        return R.ok(rules.overview(id, actor.id()));
    }

    @GetMapping("/{id}/rule/batches")
    public R<Page<BatchView>> batches(@PathVariable long id, @RequestParam(defaultValue = "1") int page,
                                      @RequestParam(defaultValue = "20") int size, @CurrentUser ActiveUser actor) {
        return R.ok(rules.batches(id, actor.id(), page, size));
    }

    @GetMapping("/{id}/rule/batches/{batchId}/hosts")
    public R<Page<HostResult>> batchHosts(@PathVariable long id, @PathVariable long batchId,
                                          @RequestParam(defaultValue = "1") int page,
                                          @RequestParam(defaultValue = "20") int size, @CurrentUser ActiveUser actor) {
        return R.ok(rules.batchHosts(id, batchId, actor.id(), page, size));
    }

    @PostMapping("/{id}/rule/refresh")
    public R<BatchId> refresh(@PathVariable long id, @CurrentUser ActiveUser actor) {
        return R.ok(rules.refresh(id, actor.id()));
    }

    @PostMapping("/{id}/rule/pause")
    public R<Void> pause(@PathVariable long id, @CurrentUser ActiveUser actor) {
        rules.pause(id, actor.id());
        return R.ok();
    }

    @PostMapping("/{id}/rule/resume")
    public R<Void> resume(@PathVariable long id, @CurrentUser ActiveUser actor) {
        rules.resume(id, actor.id());
        return R.ok();
    }

    @PostMapping("/{id}/rule/batches/{batchId}/retry")
    public R<BatchId> retry(@PathVariable long id, @PathVariable long batchId, @CurrentUser ActiveUser actor) {
        return R.ok(rules.retry(id, batchId, actor.id()));
    }

    @PutMapping(path = "/{id}/rule/pins/{agentId}", consumes = MediaType.APPLICATION_JSON_VALUE)
    public R<Void> pin(@PathVariable long id, @PathVariable String agentId, @CurrentUser ActiveUser actor,
                       HttpServletRequest request) {
        PinRequest pin = read(readBody(request), PinRequest.class);
        membership().pin(id, actor.id(), agentId, generation(pin.expectedGeneration()), pin.customFieldValues());
        return R.ok();
    }

    @DeleteMapping("/{id}/rule/pins/{agentId}")
    public R<Void> unpin(@PathVariable long id, @PathVariable String agentId, @CurrentUser ActiveUser actor,
                         @RequestParam(required = false) Long expectedGeneration,
                         HttpServletRequest request) {
        byte[] body = readBody(request);
        Long supplied = expectedGeneration;
        if (body.length != 0) {
            if (supplied != null) throw invalidRequest();
            supplied = read(body, UnpinRequest.class).expectedGeneration();
        }
        membership().unpin(id, actor.id(), agentId, generation(supplied));
        return R.ok();
    }

    @ExceptionHandler(DataAccessException.class)
    public ResponseEntity<R<Void>> databaseError(DataAccessException failure) {
        if (RuleService.transientLock(failure)) {
            BusinessException busy = RuleService.busy();
            return ResponseEntity.status(HttpStatus.CONFLICT).body(R.fail(409, busy.getMessage(), busy.getErrorCode()));
        }
        log.error("Cluster rule database operation failed", failure);
        return ResponseEntity.internalServerError().body(R.fail("Internal server error"));
    }

    private RuleMembership membership() {
        var service = membership.getIfAvailable();
        if (service == null) throw new BusinessException(503, "Rule membership is unavailable");
        return service;
    }

    private <T> T read(byte[] body, Class<T> type) {
        if (body.length == 0) throw invalidRequest();
        try {
            T contents = requests.readValue(body, type);
            if (contents == null) throw invalidRequest();
            return contents;
        } catch (IOException invalid) {
            throw invalidRequest();
        }
    }

    private Confirm approval(HttpServletRequest request) {
        var confirm = read(readBody(request), Confirm.class);
        String id = confirm.previewId();
        if (id == null || id.isBlank()) throw invalidRequest();
        return confirm;
    }

    private static byte[] readBody(HttpServletRequest request) {
        if (request.getContentLengthLong() > MAX_REQUEST_BYTES) throw oversized();
        try {
            byte[] body = request.getInputStream().readNBytes(MAX_REQUEST_BYTES + 1);
            if (body.length > MAX_REQUEST_BYTES) throw oversized();
            return body;
        } catch (IOException invalid) {
            throw invalidRequest();
        }
    }

    private static BusinessException oversized() {
        return new BusinessException(413, "Rule request is too large");
    }

    private static long generation(Long supplied) {
        if (supplied == null || supplied <= 0) throw invalidRequest();
        return supplied;
    }

    private static BusinessException invalidRequest() {
        return new BusinessException(400, "Invalid cluster rule request");
    }

    private record UnpinRequest(Long expectedGeneration) {}
}

package com.easyshell.server.ai.ops;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.common.result.R;
import com.easyshell.server.common.query.ListQuery;
import java.util.Map;
import com.easyshell.server.monitor.service.MonitorReadOnlyProbeScripts;
import com.easyshell.server.security.ActiveUser;
import com.easyshell.server.security.CurrentUser;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import java.util.List;

import static com.easyshell.server.ai.ops.AiOpsModels.*;

@RestController
@RequiredArgsConstructor
@PreAuthorize("hasRole('USER')")
@RequestMapping("/api/v1/ai/ops")
public class AiOpsController {
    private final AiOpsPlans plans;
    private final AiOpsIncidents incidents;
    private final AiOpsRules rules;
    private final AiOpsNativeMonitors nativeMonitors;

    /** Legacy rule and monitor APIs receive a plan ID without a session scope. */
    @Target(ElementType.METHOD)
    @Retention(RetentionPolicy.RUNTIME)
    @PreAuthorize("hasRole('USER') and @monitorProbeAccess.ownsPlan(authentication.principal, #planId)")
    @interface PlanOwner {}

    @GetMapping("/collectors")
    public R<List<MonitorReadOnlyProbeScripts.Definition>> collectors() {
        return R.ok(AiOpsCollectors.available());
    }

    @GetMapping("/plans")
    public R<List<Plan>> plans(@CurrentUser ActiveUser actor) {
        return R.ok(plans.list(actor.id()));
    }

    @GetMapping("/plans/{planId}")
    public R<Plan> plan(@PathVariable long planId, @CurrentUser ActiveUser actor) {
        var plan = plans.detail(planId);
        if (plan.actorId() != actor.id()) throw new BusinessException(404, "AI_OPS_PLAN_NOT_FOUND");
        return R.ok(plan);
    }

    @GetMapping("/configurations/{sessionId}")
    public R<ConfigurationSession> configuration(@PathVariable String sessionId, @CurrentUser ActiveUser actor) {
        return R.ok(plans.configurationSession(sessionId, actor.id()));
    }

    @GetMapping("/sessions/{sessionId}/plan-approval")
    public R<IncidentPolicy> incidentPolicy(@PathVariable String sessionId, @CurrentUser ActiveUser actor) {
        return R.ok(plans.incidentPolicy(sessionId, actor.id()));
    }

    @PostMapping("/plans")
    public R<Plan> create(@RequestBody PlanInput input, @CurrentUser ActiveUser actor,
                          @RequestHeader(value = "Idempotency-Key", required = false) String key,
                          @RequestHeader(value = "X-Chat-Draft", required = false) String draftId,
                          @RequestHeader(value = "X-Chat-Draft-Version", required = false) Long draftVersion) {
        return R.ok(plans.create(actor.id(), input, key, draftId, draftVersion));
    }

    @GetMapping("/plans/submission/{key}")
    public R<PlanSubmission> submitted(@PathVariable String key, @CurrentUser ActiveUser actor) {
        return R.ok(plans.submitted(actor.id(), key));
    }

    @PutMapping("/plans/enabled")
    public R<List<Plan>> setEnabled(@RequestBody PlanSwitch change, @CurrentUser ActiveUser actor) {
        return R.ok(plans.setEnabled(actor.id(), change));
    }

    @PutMapping("/plans/{planId}")
    public R<Plan> update(@PathVariable long planId, @RequestBody PlanInput input, @CurrentUser ActiveUser actor,
                          @RequestHeader(value = "X-Plan-Version", required = false) Long planVersion,
                          @RequestHeader(value = "X-Approval-Revision", required = false) Long approvalRevision) {
        return R.ok(plans.update(actor.id(), planId, input, planVersion, approvalRevision));
    }

    @DeleteMapping("/plans/{planId}")
    public R<Void> delete(@PathVariable long planId, @CurrentUser ActiveUser actor) {
        plans.delete(planId);
        return R.ok(null);
    }

    @PutMapping("/plans/{planId}/auto-approve")
    public R<ApprovalSettings> approvals(@PathVariable long planId, @RequestBody ApprovalSettings input,
                                         @CurrentUser ActiveUser actor) {
        return R.ok(plans.setApprovals(actor.id(), planId, input));
    }

    @PostMapping("/plans/{planId}/run")
    public R<Start> run(@PathVariable long planId, @CurrentUser ActiveUser actor,
                        @RequestHeader(value = "X-Plan-Version", required = false) Long planVersion) {
        return R.ok(plans.run(planId, actor.id(), planVersion));
    }

    @PlanOwner
    @GetMapping("/plans/{planId}/monitors")
    public R<List<PlanMonitor>> monitors(@PathVariable long planId) {
        return R.ok(nativeMonitors.list(planId, null));
    }

    @GetMapping("/plans/{planId}/hosts")
    public R<List<String>> hosts(@PathVariable long planId, @CurrentUser ActiveUser actor) {
        return R.ok(plans.hosts(planId, actor.id()));
    }

    @PlanOwner
    @PostMapping("/plans/{planId}/monitors")
    public R<NativeMonitor> createMonitor(@PathVariable long planId, @RequestBody NativeMonitorInput input,
                                          @CurrentUser ActiveUser actor) {
        return R.ok(nativeMonitors.create(planId, actor.id(), input, null));
    }

    @PlanOwner
    @GetMapping("/plans/{planId}/monitors/{probeId}")
    public R<NativeMonitor> monitor(@PathVariable long planId, @PathVariable long probeId) {
        return R.ok(nativeMonitors.detail(planId, probeId, null));
    }

    @PlanOwner
    @PutMapping("/plans/{planId}/monitors/{probeId}")
    public R<NativeMonitor> updateMonitor(@PathVariable long planId, @PathVariable long probeId,
                                          @RequestBody NativeMonitorInput input, @CurrentUser ActiveUser actor) {
        return R.ok(nativeMonitors.update(planId, probeId, actor.id(), input, null));
    }

    @PlanOwner
    @DeleteMapping("/plans/{planId}/monitors/{probeId}")
    public R<Void> deleteMonitor(@PathVariable long planId, @PathVariable long probeId,
                                 @RequestParam(required = false) String reason, @CurrentUser ActiveUser actor) {
        nativeMonitors.delete(planId, probeId, actor.id(), reason, null);
        return R.ok(null);
    }

    @PlanOwner
    @PostMapping("/plans/{planId}/monitors/{probeId}/run")
    public R<NativeTrial> runMonitor(@PathVariable long planId, @PathVariable long probeId) {
        return R.ok(nativeMonitors.run(planId, probeId, null));
    }

    @PlanOwner
    @PutMapping("/plans/{planId}/monitors/{probeId}/enabled")
    public R<NativeMonitor> enableMonitor(@PathVariable long planId, @PathVariable long probeId,
                                          @RequestBody EnableRule input, @CurrentUser ActiveUser actor) {
        return R.ok(nativeMonitors.enabled(planId, probeId, actor.id(), input, null));
    }

    @PlanOwner
    @PutMapping("/plans/{planId}/monitors/{probeId}/lock")
    public R<NativeMonitor> lockMonitor(@PathVariable long planId, @PathVariable long probeId,
                                        @RequestBody LockRule input, @CurrentUser ActiveUser actor) {
        return R.ok(nativeMonitors.lock(planId, probeId, actor.id(), input));
    }

    @GetMapping("/incidents")
    public R<List<Incident>> incidents(@RequestParam(required = false) Long planId,
                                         @RequestParam(required = false) String hostId,
                                         @RequestParam(required = false) String repairStatus,
                                         @RequestParam(defaultValue = "100") int limit, @CurrentUser ActiveUser actor) {
        return R.ok(incidents.list(actor.id(), planId, hostId, repairStatus, limit));
    }

    @GetMapping("/incidents/page")
    public R<IncidentPage> incidentPage(@RequestParam(required = false) Long planId,
                                        @RequestParam(required = false) String hostId,
                                        @RequestParam(required = false) String repairStatus,
                                        @RequestParam(required = false) String eventStatus,
                                        @RequestParam Map<String, String> params,
                                        @RequestParam(defaultValue = "1") int page,
                                        @RequestParam(defaultValue = "12") int size, @CurrentUser ActiveUser actor) {
        var grid = ListQuery.of(params, Map.of("target", "i.target", "plan", "COALESCE(p.name,CONCAT('#',i.plan_id))",
                "event", "i.status", "repair", "a.state", "id", "CONCAT('#',i.id)"),
                Map.of("startedAt", "i.started_at"), java.util.Set.of("event", "repair"));
        return R.ok(incidents.page(actor.id(), planId, hostId, repairStatus, eventStatus, page, size, grid));
    }

    @GetMapping("/incidents/{id}")
    public R<Incident> incident(@PathVariable long id, @CurrentUser ActiveUser actor) {
        return R.ok(incidents.detail(actor.id(), id));
    }

    @PlanOwner
    @GetMapping("/plans/{planId}/rules")
    public R<List<Rule>> rules(@PathVariable long planId, @CurrentUser ActiveUser actor) {
        return R.ok(rules.list(planId, null));
    }

    @PlanOwner
    @PostMapping("/plans/{planId}/rules")
    public R<Rule> createRule(@PathVariable long planId, @RequestBody RuleInput input, @CurrentUser ActiveUser actor) {
        return R.ok(rules.create(planId, actor.id(), input, null));
    }

    @PlanOwner
    @GetMapping("/plans/{planId}/rules/{ruleId}")
    public R<Rule> rule(@PathVariable long planId, @PathVariable long ruleId, @CurrentUser ActiveUser actor) {
        return R.ok(rules.detail(planId, ruleId, null));
    }

    @PlanOwner
    @PutMapping("/plans/{planId}/rules/{ruleId}")
    public R<Rule> updateRule(@PathVariable long planId, @PathVariable long ruleId, @RequestBody RuleInput input,
                              @CurrentUser ActiveUser actor) {
        return R.ok(rules.update(planId, ruleId, actor.id(), input, null));
    }

    @PlanOwner
    @DeleteMapping("/plans/{planId}/rules/{ruleId}")
    public R<Void> deleteRule(@PathVariable long planId, @PathVariable long ruleId,
                              @RequestParam(required = false) String reason, @CurrentUser ActiveUser actor) {
        rules.delete(planId, ruleId, actor.id(), reason, null);
        return R.ok(null);
    }

    @PlanOwner
    @PostMapping("/plans/{planId}/rules/{ruleId}/run")
    public R<Trial> runRule(@PathVariable long planId, @PathVariable long ruleId,
                            @RequestBody(required = false) RunRule input, @CurrentUser ActiveUser actor) {
        return R.ok(rules.run(planId, ruleId, input, null));
    }

    @PlanOwner
    @GetMapping("/plans/{planId}/rules/{ruleId}/sample")
    public R<AiOpsRules.Sample> sample(@PathVariable long planId, @PathVariable long ruleId,
                                       @RequestParam(required = false) String agentId, @CurrentUser ActiveUser actor) {
        return R.ok(rules.sample(planId, ruleId, agentId, null));
    }

    @PlanOwner
    @PutMapping("/plans/{planId}/rules/{ruleId}/lock")
    public R<Rule> lockRule(@PathVariable long planId, @PathVariable long ruleId, @RequestBody LockRule input,
                            @CurrentUser ActiveUser actor) {
        return R.ok(rules.lock(planId, ruleId, actor.id(), input));
    }

    @PlanOwner
    @PostMapping("/plans/{planId}/rules/{ruleId}/rollback")
    public R<Rule> rollbackRule(@PathVariable long planId, @PathVariable long ruleId, @RequestBody RollbackRule input,
                                @CurrentUser ActiveUser actor) {
        return R.ok(rules.rollback(planId, ruleId, actor.id(), input));
    }

    @PlanOwner
    @PutMapping("/plans/{planId}/rules/{ruleId}/enabled")
    public R<Rule> enableRule(@PathVariable long planId, @PathVariable long ruleId, @RequestBody EnableRule input,
                              @CurrentUser ActiveUser actor) {
        return R.ok(rules.enabled(planId, ruleId, actor.id(), input, null));
    }
}

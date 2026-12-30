package com.easyshell.server.ai.ops;

import com.easyshell.server.ai.orchestrator.ContinuationPayload;
import com.easyshell.server.ai.service.ChatSessionLinks;
import com.easyshell.server.ai.tool.scope.AiToolContext;
import com.easyshell.server.model.entity.DispatchConfirmation;

import java.util.List;
import java.util.Map;

/** A wait belongs to a turn. Resuming it never changes the plan's original run. */
public record OpsApprovalWait(AiOpsStore store, String session, String turn) {
    public static void pendingRepair(org.springframework.jdbc.core.JdbcTemplate db, long actor,
                                     String session, String task) {
        var store = new AiOpsStore(db, new com.fasterxml.jackson.databind.ObjectMapper().findAndRegisterModules());
        var definition = new AiOpsModels.PlanInput("Watch", "Observe", "agent", List.of("host"), List.of(),
                true, false, List.of(), null, null, null);
        long plan = store.insert("""
                INSERT INTO ai_ops_plan(actor_id,version,name,definition_json,enabled) VALUES(?,1,'Watch',?,TRUE)
                """, actor, store.json(definition));
        long incident = store.insert("""
                INSERT INTO ai_ops_incident(plan_id,probe_id,probe_version,binding_version,actor_id,target,agent_id,generation,
                    status,session_id,trigger_json,latest_json,trend_json,started_at,updated_at)
                VALUES(?,1,1,1,?,'host','host',1,'FIRING',?,'{}','{}','{}',CURRENT_TIMESTAMP(6),CURRENT_TIMESTAMP(6))
                """, plan, actor, session);
        store.queue(store.plan(plan, false), incident, session, OpsStartOrigin.incident());
        new OpsApprovalWait(store, session).repair(task);
        db.update("UPDATE task SET status=6,source='ai_ops',approval_status='pending' WHERE id=?", task);
    }

    OpsApprovalWait(AiOpsStore store, String session) {
        this(store, session, session);
    }

    DispatchConfirmation collector(String task, long ruleId) {
        var start = store.start(session).orElseThrow();
        var request = suspend(start, task, "ai_ops_collector", "createOpsRule");
        store.jdbc.update("""
                INSERT INTO ai_ops_collector_consent(rule_id,plan_id,plan_version,pending_task_id,rule_fingerprint,probes_json)
                VALUES(?,?,?,?,'test','[]')
                """, ruleId, start.planId(), start.planVersion(), task);
        return request;
    }

    DispatchConfirmation repair(String task) {
        var start = store.start(session).orElseThrow();
        var incident = store.incident(start.incidentId()).orElseThrow();
        var request = suspend(start, task, "ai_ops", "proposeOpsRepair");
        store.jdbc.update("""
                INSERT INTO ai_ops_repair_attempt(incident_id,active_incident_id,invocation_id,plan_id,session_id,
                    actor_id,agent_id,generation,scope_revision,state,intent_json,before_json,pending_task_id)
                VALUES(?,?,?,?,?,?,?,?,'scope','PENDING','{}','[]',?)
                """, incident.id(), incident.id(), "inv-" + task, start.planId(), session, start.actorId(),
                incident.agentId(), incident.generation(), task);
        return request;
    }

    DispatchConfirmation script(String task, String risk) {
        var request = suspend(store.start(session).orElseThrow(), task, "ai_auto", "executeScript");
        var start = store.start(session).orElseThrow();
        var scope = new com.easyshell.server.ai.resource.ResourceScope("agent", com.easyshell.server.ai.resource.ResourceType.HOST,
                "host", 1, start.actorId(), null, List.of(new com.easyshell.server.ai.resource.ResourceScope.HostTarget("host", 1)));
        var proof = new com.easyshell.server.model.dto.DispatchProvenance(3,
                com.easyshell.server.model.dto.DispatchProvenance.Mode.HOST_SELECTION, start.actorId(),
                com.easyshell.server.model.dto.DispatchSource.chatSession(session, null), session,
                null, null, null, null, 0, 0, null, List.of(scope), start.incidentProof());
        request.setProvenanceJson(new com.easyshell.server.service.DispatchProvenanceCodec().encode(proof));
        request.setRiskLevel(risk);
        store.jdbc.update("""
                UPDATE dispatch_confirmation SET signature_version=2,provenance_json=?,risk_level=? WHERE pending_task_id=?
                """, request.getProvenanceJson(), risk, task);
        return request;
    }

    private DispatchConfirmation suspend(AiOpsStore.StartRow start, String task, String source, String tool) {
        var jdbc = store.jdbc;
        long actor = start.actorId();
        String run = "run-" + task;
        if (start.runId() == null) {
            jdbc.update("INSERT INTO ai_chat_session(id,user_id,title,message_count) VALUES(?,?,'Ops',0)", session, actor);
            jdbc.update("UPDATE ai_ops_start SET status='WAITING',run_id=? WHERE session_id=?", run, session);
        }
        int attempt = jdbc.queryForObject("SELECT COALESCE(MAX(attempt_no),0)+1 FROM ai_chat_run_attempt WHERE turn_id=?",
                Integer.class, turn);
        if (attempt == 1) {
            jdbc.update("""
                    INSERT INTO ai_chat_turn(id,session_id,user_id,status,active_run_id,approval_task_id)
                    VALUES(?,?,?,'WAITING_APPROVAL',?,?)
                    """, turn, session, actor, run, task);
        } else {
            jdbc.update("""
                    UPDATE ai_chat_continuation SET state='RESUMED',successor_run_id=?,resolved_at=CURRENT_TIMESTAMP(6)
                    WHERE session_id=? AND state='WAITING'
                    """, run, session);
            jdbc.update("UPDATE ai_chat_turn SET active_run_id=?,approval_task_id=?,version=version+1 WHERE id=?",
                    run, task, turn);
        }
        jdbc.update("""
                INSERT INTO ai_chat_run_attempt(run_id,turn_id,session_id,attempt_no,status)
                VALUES(?,?,?,?,'SUSPENDED')
                """, run, turn, session, attempt);
        jdbc.update("""
                INSERT INTO ai_chat_run_snapshot(run_id,session_id,status,oldest_sequence,latest_sequence,
                    content,content_truncated,events_json,finished)
                VALUES(?,?,'WAITING_INPUT',1,0,'',FALSE,'[]',TRUE)
                """, run, session);
        jdbc.update("INSERT INTO task(id,name,status,timeout_seconds,created_by) VALUES(?,'test',0,60,?)", task, actor);
        jdbc.update("""
                INSERT INTO dispatch_confirmation(id,pending_task_id,submitted_by,submitted_username,source,script_type,
                    final_script,targets_json,script_preview,timeout_seconds,intent_hmac,risk_level,status,created_at,expires_at)
                VALUES(?,?,?,'operator',?,'shell','echo test','[]','echo test',
                    60,'test','LOW','pending',CURRENT_TIMESTAMP(6),TIMESTAMPADD(MINUTE,10,CURRENT_TIMESTAMP(6)))
                """, "confirm-" + task, task, actor, source);
        jdbc.update("""
                INSERT INTO ai_chat_shell_invocation(invocation_id,session_id,actor_user_id,origin_run_id,tool_name,
                    command_preview,approval_task_id) VALUES(?,?,?,?,?,'echo test',?)
                """, "inv-" + task, session, actor, run, tool, task);
        var links = new ChatSessionLinks(store.start(session).orElseThrow().operations(), null, false);
        var payload = payload(links, "inv-" + task, tool);
        jdbc.update("""
                INSERT INTO ai_chat_continuation(id,session_id,user_id,suspended_run_id,loop_kind,wait_kind,wait_ref,
                    pending_tool_call_id,pending_tool_name,state,context_fingerprint,payload_version,payload_json,expires_at)
                VALUES(?,?,?,?,'MAIN','RISK_CONFIRMATION',?,'call',?,'WAITING','test',?,?,
                    TIMESTAMPADD(MINUTE,10,CURRENT_TIMESTAMP(6)))
                """, "wait-" + task, session, actor, run, task, tool, payload.payloadVersion(), store.json(payload));
        var request = new DispatchConfirmation();
        request.setPendingTaskId(task);
        request.setSource(source);
        request.setSubmittedBy(actor);
        request.setRiskLevel("LOW");
        return request;
    }

    public static ContinuationPayload payload(ChatSessionLinks links, String invocation, String tool) {
        var call = new ContinuationPayload.ToolCallPayload("call", "function", tool, "{}");
        var envelope = new ContinuationPayload.MessagePayload("assistant", "", List.of(call), List.of(), null);
        var state = new ContinuationPayload.TurnState(false, null, null, false, null, false, false,
                null, false, null, links);
        return new ContinuationPayload(ContinuationPayload.CURRENT_VERSION, null, "BUILD", "expert", "test", "test",
                true, null, ContinuationPayload.scope(new AiToolContext.Global()), List.of(envelope), List.of(call),
                List.of(), call.id(), List.of(), new ContinuationPayload.LoopPayload(1, 0, 1, ""),
                new ContinuationPayload.GuardPayload(Map.of(), List.of(), state), null, null, -1, null, null, invocation);
    }
}

package com.easyshell.server.ai.orchestrator;

import lombok.Data;
import org.springframework.ai.chat.messages.Message;

import java.util.ArrayList;
import java.util.List;

@Data
public class OrchestratorRequest {
    public OrchestratorRequest subscriptionCopy() {
        OrchestratorRequest copy = new OrchestratorRequest();
        org.springframework.beans.BeanUtils.copyProperties(this, copy, "run", "responseContent", "executionPlan", "targetAgentIds", "history");
        copy.history = history == null ? null : new ArrayList<>(history);
        copy.targetAgentIds = targetAgentIds == null ? null : new ArrayList<>(targetAgentIds);
        copy.executionPlan = executionPlan == null ? null : executionPlan.copy();
        return copy;
    }
    private String sessionId;
    private String userMessage;
    private Long userId;
    private String sourceIp;
    private String provider;
    private String model;
    private boolean enableTools = true;
    private List<String> targetAgentIds;
    private List<Message> history = new ArrayList<>();

    /** 最大迭代次数，由调用方从 AgenticConfigService 读取并设置 */
    private int maxIterations;
    /** 最大连续错误次数，由调用方从 AgenticConfigService 读取并设置 */
    private int maxConsecutiveErrors;
    /** 单次迭代最大工具调用次数 */
    private int maxToolCalls;

    private String responseContent;
    /** Internal subscription lifetime; never part of the HTTP contract. */
    @com.fasterxml.jackson.annotation.JsonIgnore
    private OrchestrationRun run;

    /** Pre-generated execution plan (set by planning phase) */
    private ExecutionPlan executionPlan;
    /** Whether the user has confirmed the plan */
    private boolean planConfirmed = false;
    /** Skip planning phase — go directly to agentic loop */
    private boolean skipPlanning = false;
}

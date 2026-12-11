package com.easyshell.server.workflow.node;

import com.easyshell.server.workflow.engine.NodeCancelledException;
import com.easyshell.server.workflow.engine.NodeContext;
import com.easyshell.server.workflow.engine.NodeExecutor;
import com.easyshell.server.workflow.engine.NodeFailedException;
import com.easyshell.server.workflow.engine.NodeOutcome;
import com.easyshell.server.workflow.graph.ValidationIssue;
import com.easyshell.server.workflow.model.NodeType;
import com.easyshell.server.workflow.model.WorkflowDefinition;
import com.easyshell.server.workflow.model.WorkflowNode;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Wait node executor. Continue after {@code config.durationSec}.
 *
 * <p>Originally listed for M2 (§1.2 N5), it shipped in M1 with a sleep loop that
 * checks {@code ctx.isCancelled()} every 500 ms, like task polling in §3.13.
 * Publication validation caps the delay at 3600 seconds so the node cannot hold
 * an engine thread indefinitely.</p>
 */
@Slf4j
@Component
public class WaitNodeExecutor implements NodeExecutor {

    private com.easyshell.server.workflow.properties.WorkflowProperties properties = new com.easyshell.server.workflow.properties.WorkflowProperties();

    @org.springframework.beans.factory.annotation.Autowired
    void setProperties(com.easyshell.server.workflow.properties.WorkflowProperties properties) {
        this.properties = properties;
    }

    private static final long CHECK_INTERVAL_MS = 500L;

    @Override
    public NodeType supports() {
        return NodeType.WAIT;
    }

    @Override
    public void validate(WorkflowNode node, WorkflowDefinition def, ValidationIssue.Sink issues) {
        int duration = node.configInt("durationSec", 0);
        if (duration < 1 || duration > 3600) {
            issues.error("NODE_CONFIG_INVALID",
                    "wait 节点 durationSec 必须在 1..3600 之间，实际 " + duration, node.getKey());
        }
        if (duration >= node.timeoutSecOrDefault(properties.getEngine().getDefaultNodeTimeoutSec())) {
            issues.error("WAIT_TIMEOUT_INCOHERENT", "等待时长必须小于有效节点超时", node.getKey());
        }
    }

    @Override
    public NodeOutcome execute(NodeContext ctx) {
        WorkflowNode node = ctx.node();
        int durationSec = node.configInt("durationSec", 0);
        if (durationSec < 1 || durationSec > 3600) {
            throw new NodeFailedException("NODE_CONFIG_INVALID",
                    "wait 节点 durationSec 必须在 1..3600 之间，实际 " + durationSec);
        }
        long deadline = System.currentTimeMillis() + durationSec * 1000L;
        if (durationSec >= node.timeoutSecOrDefault(properties.getEngine().getDefaultNodeTimeoutSec())) {
            ctx.variables().addWarning("WAIT_TIMEOUT_INCOHERENT: 旧版本等待时长不小于有效节点超时，仍按原节点超时执行");
        }
        while (System.currentTimeMillis() < deadline) {
            if (ctx.isCancelled()) {
                throw new NodeCancelledException("运行已取消，停止等待");
            }
            try {
                Thread.sleep(Math.min(CHECK_INTERVAL_MS, deadline - System.currentTimeMillis()));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new NodeCancelledException("等待被中断");
            }
        }
        Map<String, Object> output = new LinkedHashMap<>();
        output.put("waitedMs", durationSec * 1000L);
        ctx.variables().putNodeOutput(node.getKey(), node.getOutputVar(), output);
        return NodeOutcome.SUCCEEDED;
    }
}

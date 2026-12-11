package com.easyshell.server.workflow.node;

import com.easyshell.server.workflow.engine.NodeContext;
import com.easyshell.server.workflow.engine.NodeExecutor;
import com.easyshell.server.workflow.engine.NodeOutcome;
import com.easyshell.server.workflow.graph.ValidationIssue;
import com.easyshell.server.workflow.model.NodeType;
import com.easyshell.server.workflow.model.VariableSpec;
import com.easyshell.server.workflow.model.WorkflowDefinition;
import com.easyshell.server.workflow.model.WorkflowNode;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * Start node executor (Workflow 2.0 §2.1).
 *
 * <p>Read inputs declared in {@code definition.variables} from {@code run.input.*}
 * and return {@code {name: value}}. The node does not read config. WorkflowRunService
 * validates required inputs, types, and defaults at trigger time. Skip absent keys
 * rather than writing null, preserving VariableStore's distinction between absent
 * and null. Output an empty map if no inputs are declared.</p>
 */
@Component
public class StartNodeExecutor implements NodeExecutor {

    @Override
    public NodeType supports() {
        return NodeType.START;
    }

    /** Start requires no config fields. Its input contract is in definition.variables. */
    @Override
    public void validate(WorkflowNode node, WorkflowDefinition def, ValidationIssue.Sink issues) {
        // No required config; extra fields do not block publication.
    }

    @Override
    public NodeOutcome execute(NodeContext ctx) {
        WorkflowDefinition def = ctx.definition();
        Map<String, Object> output = new LinkedHashMap<>();
        if (def.getVariables() != null) {
            for (Map.Entry<String, VariableSpec> entry : def.getVariables().entrySet()) {
                String key = entry.getKey();
                Optional<Object> value = ctx.resolver().resolve("run.input." + key);
                value.ifPresent(v -> output.put(key, v));
            }
        }
        ctx.variables().putNodeOutput(ctx.node().getKey(), ctx.node().getOutputVar(), output);
        return NodeOutcome.SUCCEEDED;
    }
}

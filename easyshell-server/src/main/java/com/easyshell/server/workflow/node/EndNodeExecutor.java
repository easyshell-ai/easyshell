package com.easyshell.server.workflow.node;

import com.easyshell.server.workflow.engine.NodeContext;
import com.easyshell.server.workflow.engine.NodeExecutor;
import com.easyshell.server.workflow.engine.NodeFailedException;
import com.easyshell.server.workflow.engine.NodeOutcome;
import com.easyshell.server.workflow.expression.ExpressionEvaluator;
import com.easyshell.server.workflow.expression.ExpressionException;
import com.easyshell.server.workflow.graph.ValidationIssue;
import com.easyshell.server.workflow.model.NodeType;
import com.easyshell.server.workflow.model.WorkflowDefinition;
import com.easyshell.server.workflow.model.WorkflowNode;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * End node executor (Workflow 2.0 §2.1 and §2.4).
 *
 * <p>Resolve {@code config.outputs = [{name, value}]}. A standalone {@code ${path}}
 * keeps the original type; other values use string interpolation. The resulting
 * {@code {name: value}} map is the final run output. WorkflowEngine.buildRunOutput
 * uses this node's output_json when present rather than aggregating every node.
 * Reject missing references.</p>
 */
@Component
public class EndNodeExecutor implements NodeExecutor {

    private static final int MAX_OUTPUTS = 50;

    private final ExpressionEvaluator expressionEvaluator;

    public EndNodeExecutor(ExpressionEvaluator expressionEvaluator) {
        this.expressionEvaluator = expressionEvaluator;
    }

    @Override
    public NodeType supports() {
        return NodeType.END;
    }

    @Override
    public void validate(WorkflowNode node, WorkflowDefinition def, ValidationIssue.Sink issues) {
        // End accepts empty outputs, which produce an empty object. Names must be nonblank and unique.
        MappingRows.validate(node, "outputs", "end", null, 0, MAX_OUTPUTS, false, issues);
    }

    @Override
    public NodeOutcome execute(NodeContext ctx) {
        List<MappingRows.Row> rows = MappingRows.requireValid(ctx.node(), "outputs", "end",
                null, 0, MAX_OUTPUTS, false);
        Map<String, Object> output;
        try {
            output = MappingRows.resolve(rows, expressionEvaluator, ctx.resolver(),
                    ctx.variables()::addWarning);
        } catch (ExpressionException e) {
            throw new NodeFailedException(e.getCode(), e.getMessage(), e);
        }
        if (output == null) {
            output = new LinkedHashMap<>();
        }
        // Use the dedicated 64 KB channel for the complete run output object. Ordinary node outputs still use an 8192-byte preview limit.
        ctx.variables().setRunOutput(output);
        ctx.variables().putNodeOutput(ctx.node().getKey(), ctx.node().getOutputVar(), output);
        return NodeOutcome.SUCCEEDED;
    }
}

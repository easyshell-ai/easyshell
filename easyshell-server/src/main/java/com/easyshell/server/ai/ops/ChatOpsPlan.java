package com.easyshell.server.ai.ops;

import com.easyshell.server.ai.action.BusinessFormTools;
import com.easyshell.server.ai.action.BusinessFormTools.Form;
import com.easyshell.server.ai.action.BusinessFormTools.Step;
import org.springframework.stereotype.Component;

import java.util.List;

@Component
public class ChatOpsPlan implements BusinessFormTools.Source {
    private static final Form PLAN = Form.of(Step.OPS_PLAN,
            "Show the editable AI Operations (AI 运维) plan now for ongoing monitoring or alerts. No prior confirmation needed. "
                    + "This only displays a draft. Missing settings can be filled later. Only user submission starts configuration. "
                    + "For a one-time check or an existing plan use read tools instead.",
            "name", "objective", "host", "targetSelector", "model");
    private static final Form MANUAL = Form.of(Step.MANUAL_PLAN,
            "Offer a link to the AI Operations (AI 运维) manual plan editor when the user wants to configure "
                    + "monitoring rules themselves. Navigation only; no plan or rules are created.");

    @Override public List<Form> forms() { return List.of(PLAN, MANUAL); }
}

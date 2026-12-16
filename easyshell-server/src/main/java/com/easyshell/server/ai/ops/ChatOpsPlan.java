package com.easyshell.server.ai.ops;

import com.easyshell.server.ai.action.BusinessFormTools;
import com.easyshell.server.ai.action.BusinessFormTools.Form;
import com.easyshell.server.ai.action.BusinessFormTools.Step;
import org.springframework.stereotype.Component;

import java.util.List;

@Component
public class ChatOpsPlan implements BusinessFormTools.Source {
    private static final Form PLAN = Form.of(Step.OPS_PLAN,
            "Prepare an editable AI Operations (AI 运维) plan for ongoing monitoring and alerts, "
                    + "such as watching CPU or service availability. AI will configure rules only after user submission. "
                    + "For a one-time check or an existing plan use read tools instead.",
            List.of("monitor", "watch", "alert", "operations", "maintenance", "keep an eye",
                    "运维", "運維", "維運", "盯", "留意", "监控", "監控", "告警", "报警", "報警",
                    "運用計画", "監視", "운영", "지켜보", "지켜봐", "обслуживани", "следи", "наблюда",
                    "überwach", "betriebsplan", "surveill", "exploitation", "vigila", "operaciones", "operações"),
            "name", "objective", "host", "model");
    private static final Form MANUAL = Form.of(Step.MANUAL_PLAN,
            "Offer a link to the AI Operations (AI 运维) manual plan editor when the user wants to configure "
                    + "monitoring rules themselves. Navigation only; no plan or rules are created.",
            List.of("manual", "myself", "手动", "手動", "手工", "自己配置", "自訂規則", "自定义规则",
                    "自分で", "수동", "вручную", "manuell", "manuel"));

    @Override public List<Form> forms() { return List.of(PLAN, MANUAL); }
}

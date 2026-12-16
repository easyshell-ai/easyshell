package com.easyshell.server.ai.action;

import com.easyshell.server.ai.action.BusinessFormTools.Form;
import com.easyshell.server.ai.action.BusinessFormTools.Step;
import org.springframework.stereotype.Component;

import java.util.List;

@Component
public class FormalInvestigation implements BusinessFormTools.Source {
    private static final Form INVESTIGATION = Form.of(Step.SECURITY_SCAN,
            "Prepare an editable Host Security (主机安全) investigation form for a new security scan, "
                    + "for example checking selected hosts for intrusions or vulnerabilities. "
                    + "For previous findings or progress use site records. Only the user can start the investigation.",
            List.of("security", "scan", "investigation", "安全", "调查", "調查", "入侵", "风险", "風險",
                    "セキュリティ", "보안", "безопасност", "sicherheit", "sécurité", "seguridad", "segurança"),
            "objective", "scope", "host", "model");

    @Override public List<Form> forms() { return List.of(INVESTIGATION); }
}

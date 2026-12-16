package com.easyshell.server.ai.assistant;

import com.easyshell.server.ai.activity.SiteRecordReader.Domain;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;

import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/** Specific business nouns take precedence over generic "investigation", "plan" and "task". */
enum SiteTopic {
    SECURITY_REPORT("安全(?:(?:调查|調查|扫描|掃描)的?)?(?:报告|報告)|security (?:scan |investigation )?reports?"),
    SECURITY_FINDING("安全发现|安全發現|调查发现|調查發現|security findings?"),
    SECURITY_SCAN("安全(?:调查|調查|扫描|掃描)|正式调查|正式調查|security (?:scans?|investigations?)"
            + "|セキュリティ調査|보안 조사|sicherheitsuntersuchung|enquête de sécurité|investigaci[oó]n de seguridad"
            + "|investigaç[ãa]o de segurança|расследовани\\p{L}* безопасности"),
    INSPECT_REPORT("巡检报告|巡檢報告|inspection reports?"),
    SCHEDULE_OCCURRENCE("调度记录|調度記錄|调度轮次|定时执行|排程紀錄|schedule occurrences?|scheduled runs?"),
    SCHEDULE("定时任务|定時任務|巡检计划|巡檢計畫|scheduled tasks?|inspection schedules?"),
    OPS_NOTICE("运维通知|運維通知|ops notices?"),
    OPS_RULE("运维规则|運維規則|ops rules?"),
    MONITOR_TRIGGER("触发记录|觸發記錄|监控触发|監控觸發|monitor triggers?"),
    MONITOR_METRIC("指标样本|指標樣本|监控指标|監控指標|monitor metrics?|metric samples?"),
    MONITOR_DELIVERY("监控投递|監控投遞|告警通知|通知投递|通知投遞|monitor deliveries|alert deliveries"),
    MONITOR_RUN("试采记录|采集记录|探针运行|採集記錄|探針執行|probe runs?|monitor runs?"),
    MONITOR_PROBE("监控探针|監控探針|监控项|監控項|monitor(?:ing)? probes?"),
    OPS_PLAN("运维计划|(?:運維|維運)計畫|(?:ops|operations?) plans?|運用計画|운영 계획|betriebsplan"
            + "|plan d[’']exploitation|plan de operaciones|plano de operações|план обслуживания"),
    WORKFLOW_RUN("工作流|工作流程|workflow runs?"),
    APPROVAL("待审批|待審批|审批记录|審批記錄|审批中心|approval requests?|pending approvals?"),
    MODEL_USAGE("用量|模型消耗|token 消耗|model usage|token usage"),
    MODEL("模型配置|可用模型|模型是否可用|model availability|model settings"),
    EXTENSION("已发布扩展|已發佈擴充|扩展列表|published extensions?"),
    AUDIT("审计|審計|audit (?:logs?|events?)"),
    CHAT_TURN("对话轮次|會話輪次|会话记录|chat turns?"),
    SOFTWARE_CHANGE("软件变更|軟體變更|软件变化|software changes?"),
    CLUSTER_CHANGE("集群变更|叢集變更|成员变化|成員變化|cluster (?:membership )?changes?"),
    SOFTWARE("软件清单|軟體清單|已安装软件|installed software|software inventory"),
    CLUSTER("集群成员|叢集成員|集群列表|叢集列表|cluster membership|list of clusters"),
    SCRIPT("脚本库|腳本庫|script library"),
    TASK("任务|任務|\\btasks?\\b|タスク|작업|задач|tareas?|aufgaben|tâches?|tarefas?"),
    JOB("作业|作業記錄|\\bjobs?\\b"),
    HOST("在线主机|在線主機|离线主机|離線主機|主机概览|主機概覽|主机列表|主機列表|主[机機].{0,8}(?:在[线線]|[离離][线線])"
            + "|(?:online|offline) hosts?|host inventory|hosts? (?:online|offline)");

    private final Pattern noun;
    private static final Pattern CURRENT = Pattern.compile(
            "当前|目前|现有|現在|现在|當前|多少|几台|幾台|有哪些|\\b(?:current(?:ly)?|now|how many|which)\\b");
    private static final Pattern CURRENT_TARGET = Pattern.compile(
            "(?:当前|當前|目前|现在|現在)\\s*(?:[选選]中|[选選][择擇])?的?\\s*"
                    + "(?:[这這]?[一二三四五六七八九十百两兩几幾0-9]{0,4}\\s*台\\s*|[这這]些)?(?:主[机機]|服[务務]器|伺服器)"
                    + "|\\bcurrent(?:ly)?\\s+(?:selected\\s+)?(?:[0-9]{1,4}\\s+)?(?:hosts?|servers?)\\b");
    private static final List<SiteTopic> RECORD_TOPICS = List.of(
            SECURITY_REPORT, SECURITY_FINDING, SECURITY_SCAN, INSPECT_REPORT, OPS_PLAN);
    private static final Pattern RECORD_QUERY = Pattern.compile(
            "列出|显示|顯示|状态|狀態|[进進]度|[结結]果|有[几幾]|(?:主[机機]|服[务務]器|伺服器)上?(?:是否|[还還已])?有|"
                    + "\\b(?:show|list|status|progress|results?|do we have|are there)\\b");
    private static final Pattern LOOKUP_PREFIX = Pattern.compile(RECORD_QUERY.pattern()
            + "|查看|查询|查詢|有哪些|多少|上一次|最近一次|最近的|已有|已[创創]建|已完成|"
            + "\\b(?:display|review|what|when|which|how many|last|latest|previous|existing|completed|finished)\\b");
    // Only a direct lookup object or a historical reference can abbreviate an established business topic.
    private static final String COUNT = "[一二三四五六七八九十百两兩几幾0-9]+\\s*+[次份个個条條项項]?";
    private static final Pattern SHORT_LOOKUP = Pattern.compile(
            "(?:\\b(?:show|list|display|review|which|how many|last|latest|recent|previous|prior|past|existing|completed|finished)"
                    + "(?:\\s+(?:me|the|my|our|all)){0,3}\\s+"
                    + "(?:(?:[0-9]+|one|two|three|four|five|six|seven|eight|nine|ten|few)\\s+)?"
                    + "|(?:(?:查看|查[询詢]|列出|[显顯]示|有哪些|多少|上次|之前|最近|最新|最[后後]|[过過]去|此前|已有|已完成)"
                    + "\\s*+(?:所有|全部)?\\s*+(?:" + COUNT + ")?|[上前]\\s*" + COUNT + ")的?\\s*)"
                    + "(?<subject>(?<report>\\b(?:(?:scan|investigation)\\s+)?reports?\\b|(?:(?:[扫掃]描|[调調]查)的?)?[报報]告)"
                    + "|(?<plan>\\bplans?\\b|[计計][划劃畫])|\\b(?:scans?|investigations?)\\b|[扫掃]描|[调調]查)");

    SiteTopic(String expression) {
        noun = Pattern.compile(expression);
    }

    static SiteTopic match(String lower) {
        for (var topic : values()) if (topic.noun.matcher(lower).find()) return topic;
        return null;
    }

    // A lookup must precede its own subject. A trailing goal such as "alert me when CPU spikes" is not a lookup.
    SiteTopic lookup(String lower) {
        var lookup = LOOKUP_PREFIX.matcher(lower);
        SiteTopic first = null;
        int position = lower.length();
        if (lookup.find()) {
            for (var topic : RECORD_TOPICS) {
                var subject = topic.noun.matcher(lower);
                if (subject.find(lookup.end()) && subject.start() < position) {
                    first = topic;
                    position = subject.start();
                }
            }
        }
        var abbreviated = SHORT_LOOKUP.matcher(lower);
        if ((this == SECURITY_SCAN || this == SECURITY_REPORT || this == OPS_PLAN)
                && abbreviated.find() && abbreviated.start("subject") < position) {
            if (abbreviated.group("report") != null) return SECURITY_REPORT;
            return abbreviated.group("plan") != null ? OPS_PLAN : SECURITY_SCAN;
        }
        return first;
    }

    boolean recordQuery(String lower, boolean action) {
        if (action) return false;
        if (RECORD_TOPICS.contains(this) && RECORD_QUERY.matcher(lower).find()) return true;
        // "Current host" names a target, not a time window. Keep independent record queries read-only.
        if (this == OPS_PLAN || this == SECURITY_SCAN) lower = CURRENT_TARGET.matcher(lower).replaceAll(" ");
        return CURRENT.matcher(lower).find();
    }

    /** This string is catalog metadata only. No row or operator-specific values enter tool definitions. */
    static String describe(Collection<Domain> domains) {
        return domains.stream().sorted(Comparator.comparing(Domain::domain))
                .map(d -> d.domain() + (d.bases().equals(List.of("CURRENT")) ? " (CURRENT only)" : ""))
                .collect(Collectors.joining(", "));
    }

    static ToolCallback describe(ToolCallback callback, String registered) {
        var original = callback.getToolDefinition();
        if (registered.isEmpty() || !"searchSiteRecords".equals(original.name())) return callback;
        var definition = ToolDefinition.builder().name(original.name()).inputSchema(original.inputSchema())
                .description(original.description() + " Domains: " + registered + ".").build();
        return new ToolCallback() {
            @Override public ToolDefinition getToolDefinition() { return definition; }
            @Override public String call(String input) { return callback.call(input); }
        };
    }
}

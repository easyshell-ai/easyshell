package com.easyshell.server.ai.assistant;

import com.easyshell.server.ai.tool.scope.AiToolContext;
import com.easyshell.server.ai.tool.scope.ResourceScopes;

import java.text.Normalizer;
import java.time.Clock;
import java.time.DateTimeException;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/** A conservative prefetch hint. It can narrow a turn to reads, never authorize an action. */
record SiteQuestion(String text, String period, String basis, String host, int ordinal, SiteTopic topic,
                    boolean history, boolean knowledge, boolean explicitAction) {
    private static final Pattern OPERATIONS = Pattern.compile(
            "运维|運維|告警|警报|警報|故障|修复|修復|报警|報警|恢复|恢復|事故|排障|调查|調查|处置|處置|"
                    + "复测|復測|アラート|障害|復旧|알림|경보|장애|복구|авари|инцидент|оповещен|сбо[ияе]|"
                    + "\\b(?:ai[ -]?)?ops\\b|\\b(?:incident|alert|alarm|repair|operation|outage|investigation|"
                    + "retest|störung|vorf[äa]ll|panne|alerte|incidente|alerta|reparación|reparo)\\p{L}*");
    private static final Pattern DAILY_REVIEW = Pattern.compile(
            "怎么样|怎麼樣|做了什么|做了什麼|处理了什么|處理了什麼|发生了什么|發生了什麼|what (?:did|happened)");
    private static final Pattern PAST = Pattern.compile(
            "之前|历史|歷史|上次|前天|上周|上週|上个?月|上個月|复盘|復盤|做了什么|處理過|处理过|谁批准|誰批准|为什么|為什麼|"
                    + "approval history|what (?:did|happened)|why (?:did|was|were)|previous|last time|history|historial|historique|"
                    + "(?:已完成|上一次|最近一次|已有)的?(?:调查|調查|扫描|掃描|计划|計畫|报告|報告)|"
                    + "\\b(?:completed|finished|last|latest|prior|existing|past)\\s+"
                    + "(?:scans?|investigations?|plans?|reports?|results?|night|week|month|year)\\b");
    private static final Pattern YESTERDAY = Pattern.compile(
            "昨天|昨日|昨晚|어제|вчера|\\b(?:yesterday|gestern|hier|ayer|ontem)\\b");
    private static final Pattern TODAY = Pattern.compile(
            "今天|今日|오늘|сегодня|\\b(?:today|heute|aujourd['’]hui|hoy|hoje)\\b");
    private static final Pattern ROLLING = Pattern.compile(
            "(?:过去|過去|最近|近)\\s*24\\s*(?:小时|小時)|(?:past|last)\\s*24\\s*(?:hours?|h)\\b");
    private static final Pattern DATE = Pattern.compile(
            "(?<![0-9])(20[0-9]{2})[-年/](\\d{1,2})[-月/](\\d{1,2})(?![0-9])");
    private static final String DATE_NOTE = "(?:\\s*\\(\\s*" + DATE.pattern() + "日?\\s*\\))?";
    private static final Pattern REPAIR_ACTIVITY = Pattern.compile(
            "修[复復](?:了[几幾多少]|过|過|尝试|嘗試|次数|次數|几次|幾次|记录|記錄)|[几幾]次修[复復]|复测|復測|"
                    + "repair (?:attempts?|history)|how many repairs|retests?|rechecks?");
    private static final Pattern STARTED = Pattern.compile(
            "新[报報发發增]|新出现|新出現|触发的|觸發的|\\bnew (?:alerts?|incidents?|alarms?)\\b");
    private static final Pattern IMPACT = Pattern.compile("跨日|受影响|受影響|持续影响|昨晚还|affected|overlap|still open");
    private static final Pattern DOCUMENT_SKILL = Pattern.compile(
            "(?iu)\\b(?:skills?|loadDocumentSkill|guides?|leitfaden|guías?|guias?|guidebooks?)\\b"
                    + "|技能|指南|ガイド|スキル|스킬|가이드|навык|руководств|[\\p{IsHan}]\\s*skills?");
    private static final Pattern LOOKUP = Pattern.compile(
            "\\b(?:run|launch|start|execute|perform|do|create)\\s+(?:(?:a|an|the|another|quick|new|local)\\s+){0,3}"
                    + "(?:search|lookup|summary|retrieval|query)\\b|(?:执行|執行|发起|發起|启动|啟動|运行|運行)"
                    + "\\s*(?:一次|一个|一個)?(?:检索|檢索|搜索|搜尋|查询|查詢|查找|总结|總結)");
    private static final Pattern KNOWLEDGE = Pattern.compile(
            "手册|手冊|知识库|知識庫|经验|經驗|文档|文件怎|操作指南|マニュアル|ナレッジ|手順書|매뉴얼|지식|"
                    + "справочник|руководств|баз[аеуы] знаний|\\b(?:runbooks?|handbooks?|knowledge|sops?|"
                    + "manuals?(?!\\s+(?:(?:ops|operations?|monitoring)\\s+)?(?:plans?|setup|configuration|editor)\\b)|"
                    + "handbuch|handbücher|manuels?|documentation|dokumentation|documentación|documentação|"
                    + "connaissances|conocimiento|conhecimento|docs?|playbooks?|lessons learned|repair experience|"
                    + "prior experience|past experience|troubleshooting guides?)\\b");
    // Disambiguate a new request from a review. Eligibility for an effect belongs to its own service.
    private static final Pattern ACTION = Pattern.compile(
            "^(?:现在|現在|(?:今天|今日)" + DATE_NOTE + "|请|請|麻烦|帮我|幫我|帮忙|today" + DATE_NOTE
                    + ",?\\s+|please\\s+|can you\\s+){0,4}"
                    + "(?:重启|重啟|修复|修復|按上次处理|按上次處理|(?:执行|執行|发起|發起|启动|啟動|新建|创建|建立)"
                    + "\\s*(?:一次|一个|一個)?(?:安全(?:调查|調查|扫描|掃描)|运维计划|運維計畫|維運計畫|巡检|巡檢|监控|監控|任务|任務|脚本|腳本|命令|修复|修復|工作流)"
                    + "|(?:restart|repair)\\s+\\S|(?:start|launch|create|run|execute)\\s+(?:(?:a|the|an|new)\\s+){0,2}"
                    + "(?:security (?:investigation|scan)|(?:ops|operations?) plan|scan|inspection|monitor|task|script|command|repair|workflow)\\b)");
    private static final Pattern SITE = Pattern.compile("全站|所有主[机機]|所有服[务務]器|site[- ]wide|all hosts|all servers");
    private static final Pattern SELF = Pattern.compile(
            "我(?:的|负责|負責|创建|建立|管理|名下)|我\\s*(?:昨天|昨日|昨晚|今天|今日)?\\s*(?:做了|处理|處理|修复|修復|批准|审批|審批)"
                    + "|\\b(?:my|mine|assigned to me|owned by me|what did i|did i (?:handle|approve|repair))\\b");
    private static final Pattern COMPARISON = Pattern.compile(
            "^`?([a-z0-9_.-]{1,64})`?\\s*(?:昨天|昨日|昨晚|今天|今日)?\\s*也(?:是)?(?:这样|這樣|一样|一樣|有同样|有同樣)",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern CONTINUE = Pattern.compile(
            "(?:请|請|please\\s+)?(?:继续|繼續|接着|接著|再查|再看|continue|go on|weiter|continuer|"
                    + "contin[uú]a|continuar|続けて|계속|продолжай)(?:查一下|看看|查|说|說|复盘|復盤)?[\\s。！？?!.]*");
    private static final Pattern HOST = Pattern.compile(
            "(?:主[机機]|服[务務]器|\\bhost\\b|\\bserver\\b)\\s*[:：]?\\s*`?([a-z0-9_.-]{1,128})"
                    + "|`?([a-z0-9_.-]{1,128})`?\\s*(?:这台|這台)?主[机機]", Pattern.CASE_INSENSITIVE);
    private static final String RECORD_SUFFIX = "(?=\\s+(?:one|item|entry|record|incident|alert|alarm|result|task|investigation)\\b|[\\s?!.]*$)";
    private static final Pattern BARE_ORDINAL = Pattern.compile(
            "(?:(?:what|how) about |show (?:me )?|open |explain |tell me about )?(?:the )?"
                    + "(?:first|1st|second|2nd|third|3rd)(?: (?:one|item|entry|result))?[\\s?!.]*");
    private static final Pattern UNSPECIFIED_ORDINAL = Pattern.compile(
            "\\b(?:first|1st|second|2nd|third|3rd)(?:\\s+(?:one|item|entry|result)\\b|[\\s?!.]*$)");
    private static final List<Pattern> ORDINALS = List.of(
            Pattern.compile("第\\s*[一1]\\s*[个個条條项項件起台]|第一つ|\\b(?:first|1st|erste|premier|primero|primeiro)\\b" + RECORD_SUFFIX),
            Pattern.compile("第\\s*[二2两兩]\\s*[个個条條项項件起台]|二つ目|2番目|두 번째|второ|\\b(?:second|2nd|zweite|deuxième|segundo)\\b" + RECORD_SUFFIX),
            Pattern.compile("第\\s*[三3]\\s*[个個条條项項件起台]|\\b(?:third|3rd|dritte|troisième|tercero|terceiro)\\b" + RECORD_SUFFIX));
    private static final Pattern NUMBER = Pattern.compile("第\\s*(\\d{1,2}|[四五六七八九十])\\s*[个個条條项項件起台]");

    static boolean documentSkill(String text) {
        return DOCUMENT_SKILL.matcher(Normalizer.normalize(text, Normalizer.Form.NFKC)).find();
    }

    static SiteQuestion parse(String input, AiToolContext context) {
        return parse(input, context, Clock.systemUTC());
    }

    static SiteQuestion parse(String input, AiToolContext context, Clock calendar) {
        String text = Normalizer.normalize(input == null ? "" : input.strip(), Normalizer.Form.NFKC);
        String lower = text.toLowerCase(Locale.ROOT);
        String period = period(lower);
        boolean knowledge = KNOWLEDGE.matcher(lower).find() || DOCUMENT_SKILL.matcher(lower).find()
                || LOOKUP.matcher(lower).find();
        boolean action = !knowledge && ACTION.matcher(lower).find();
        int ordinal = knowledge ? 0 : ordinal(lower);
        var topic = SiteTopic.match(lower);
        var lookup = knowledge || topic == null ? null : topic.lookup(lower);
        if (lookup != null) topic = lookup;
        boolean history = lookup != null
                || topic != null && !knowledge && topic.recordQuery(lower, action)
                || (topic != null || OPERATIONS.matcher(lower).find())
                    && reviewTime(lower, period, topic, action, calendar)
                || period != null && (DAILY_REVIEW.matcher(lower).find() || COMPARISON.matcher(text).find());
        String basis = topic != null || STARTED.matcher(lower).find() ? "STARTED_IN_PERIOD"
                : IMPACT.matcher(lower).find() ? "AFFECTED_IN_PERIOD"
                : REPAIR_ACTIVITY.matcher(lower).find() ? "ACTIVITY_IN_PERIOD" : "STARTED_IN_PERIOD";
        return new SiteQuestion(text, period, basis, host(text, context), ordinal, topic, history, knowledge, action);
    }

    private static boolean reviewTime(String lower, String period, SiteTopic topic, boolean action, Clock calendar) {
        if (PAST.matcher(lower).find() || YESTERDAY.matcher(lower).find() || ROLLING.matcher(lower).find()) return true;
        // Invalid or multiple dates have no resolved period and cannot exempt a turn from review.
        if (period == null) return DATE.matcher(lower).find();
        if (!action || topic != SiteTopic.SECURITY_SCAN && topic != SiteTopic.OPS_PLAN) return true;
        return !"TODAY".equals(period) && !period.equals(LocalDate.now(calendar).toString());
    }

    boolean businessRequest() {
        // Restrict steering and outbound lookup, never determine which tools the model may call.
        return topic == SiteTopic.OPS_PLAN || topic == SiteTopic.SECURITY_SCAN;
    }

    boolean continuesQuery() {
        return CONTINUE.matcher(text.toLowerCase(Locale.ROOT)).matches();
    }

    boolean requiresListContext() {
        return ordinal > 0 && BARE_ORDINAL.matcher(text.toLowerCase(Locale.ROOT)).matches();
    }

    String operatorFilter() {
        return SELF.matcher(text.toLowerCase(Locale.ROOT)).find() ? "ME" : null;
    }

    private static int ordinal(String text) {
        if (UNSPECIFIED_ORDINAL.matcher(text).find() && !BARE_ORDINAL.matcher(text).matches()) return 0;
        for (int i = 0; i < ORDINALS.size(); i++) {
            if (ORDINALS.get(i).matcher(text).find()) return i + 1;
        }
        var number = NUMBER.matcher(text);
        if (!number.find()) return 0;
        int index = "四五六七八九十".indexOf(number.group(1));
        return index >= 0 ? index + 4 : Integer.parseInt(number.group(1));
    }

    private static String period(String text) {
        var date = DATE.matcher(text);
        if (date.find()) {
            try {
                var day = LocalDate.of(Integer.parseInt(date.group(1)), Integer.parseInt(date.group(2)),
                        Integer.parseInt(date.group(3)));
                return date.find() ? null : day.toString();
            } catch (DateTimeException invalid) {
                return null;
            }
        }
        if (ROLLING.matcher(text).find()) return "LAST_24_HOURS";
        boolean yesterday = YESTERDAY.matcher(text).find();
        boolean today = TODAY.matcher(text).find();
        return yesterday == today ? null : yesterday ? "YESTERDAY" : "TODAY";
    }

    private static String host(String text, AiToolContext context) {
        if (SITE.matcher(text.toLowerCase(Locale.ROOT)).find()) return "*";
        var compare = COMPARISON.matcher(text);
        if (compare.find()) return compare.group(1);
        var match = HOST.matcher(text);
        while (match.find()) {
            String host = match.group(1) != null ? match.group(1) : match.group(2);
            if (match.group(1) != null && (match.group().contains(":") || match.group().contains("`"))) return host;
            if (!List.of("yesterday", "today", "alerts", "incidents", "status", "was", "is", "the",
                            "inventory", "online", "offline")
                    .contains(host.toLowerCase(Locale.ROOT))) return host;
        }
        if (context != null && ResourceScopes.isBound(context.scope())) {
            var selected = ResourceScopes.selectedHosts(context.scope());
            if (selected.size() == 1) return selected.get(0).hostId();
        }
        return null;
    }

    static Map<String, Object> query(String domain, String basis, String period, String host,
                                     String operator, Integer limit, String cursor) {
        var query = new LinkedHashMap<String, Object>();
        query.put("domains", List.of(domain == null ? "OPS_INCIDENT" : domain));
        query.put("basis", basis == null ? "STARTED_IN_PERIOD" : basis);
        if (period != null && period.matches("\\d{4}-\\d{2}-\\d{2}\\.\\.\\d{4}-\\d{2}-\\d{2}")) {
            query.put("period", Map.of("kind", "RANGE", "from", period.substring(0, 10),
                    "toExclusive", period.substring(12)));
        } else if (period != null) {
            query.put("period", period.matches("\\d{4}-\\d{2}-\\d{2}")
                    ? Map.of("kind", "DATE", "date", period) : Map.of("kind", period));
        }
        if (host != null && !host.isBlank()) query.put("host", host);
        if (operator != null) query.put("operatorFilter", operator);
        query.put("limit", limit == null ? 10 : limit);
        if (cursor != null && !cursor.isBlank()) query.put("cursor", cursor);
        return query;
    }
}

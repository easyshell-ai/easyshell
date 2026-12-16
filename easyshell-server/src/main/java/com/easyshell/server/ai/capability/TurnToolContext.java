package com.easyshell.server.ai.capability;

import com.easyshell.server.ai.capability.CapabilityRegistry.Entry;
import com.easyshell.server.ai.capability.CapabilityRegistry.Identity;
import com.easyshell.server.ai.action.BusinessFormTools.Preparation;
import com.easyshell.server.ai.context.PlanToolPolicy.Origin;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.ai.tool.ToolCallback;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import java.util.regex.Pattern;

/** Single subscription, single dispatcher. Discovery only stages entries for the next freeze. */
public final class TurnToolContext {
    // Includes the core and explicitly selected resources in the provider's function count.
    private static final int MAX_PROVIDER_TOOLS = 128;
    private static final int MAX_DISCOVERIES = 8;
    private static final int MAX_SPECIALISTS = 8;
    private static final int SPECIALIST_BYTES = 24 * 1024;
    private static final List<String> CORE = List.of("searchSiteRecords", "readSiteRecord", "searchKnowledge",
            "readKnowledgeBlock", "findCapabilities", "askUser", "pinExperience");
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Pattern WORD = Pattern.compile("(?<=[a-z0-9])(?=[A-Z])|[^a-zA-Z0-9]+");
    private static final Map<String, String> ALIASES = Map.ofEntries(
            Map.entry("host", "hosts server servers asset inventory 主机 服务器 资产"),
            Map.entry("cluster", "clusters group 集群 分组"), Map.entry("tag", "tags 标签"),
            Map.entry("rule", "rules 规则"), Map.entry("monitor", "monitoring monitors 监控 告警"),
            Map.entry("metrics", "metric cpu memory disk usage utilization monitoring 性能 负载 内存 磁盘 指标 监控"),
            Map.entry("dashboard", "overview stats 概览 仪表盘"), Map.entry("audit", "logs audit logs 审计"),
            Map.entry("software", "packages 软件 清单"), Map.entry("task", "tasks job jobs 任务"),
            Map.entry("script", "scripts shell command 脚本 命令"), Map.entry("execute", "run shell 执行 运行"),
            Map.entry("scheduled", "schedule cron inspect 定时 巡检"), Map.entry("inspect", "inspection 巡检"),
            Map.entry("security", "scan findings investigation vulnerability 安全 调查 漏洞"),
            Map.entry("finding", "findings 发现 风险"), Map.entry("workflow", "workflows 工作流 编排"),
            Map.entry("ops", "operations incident 运维 運維 維運 事件"), Map.entry("repair", "repairs 修复 处置"),
            Map.entry("notification", "notify notifications 通知 消息"), Map.entry("channel", "channels 渠道"),
            Map.entry("time", "date timezone 时间 日期"), Map.entry("calculate", "calculator math 计算"),
            Map.entry("skill", "skills guide 指南 技能"), Map.entry("project", "notebook 项目 笔记"),
            Map.entry("todo", "todos checklist 待办 清单"), Map.entry("web", "internet 网页 联网"),
            Map.entry("detail", "details 详情"), Map.entry("create", "add 新建 添加 创建"),
            Map.entry("delete", "remove 删除 移除"), Map.entry("update", "edit 修改 更新"),
            Map.entry("list", "show 列出 列表"), Map.entry("delegate", "agent 委派 委托"));

    public enum Strategy {
        PROGRESSIVE, STATIC, ALL,
        /** Internal fixed registrations for callers outside the human primary experiment. */
        REGISTERED;

        public static Strategy configured(String value) {
            return switch (value == null ? "" : value.strip().toUpperCase(Locale.ROOT)) {
                case "STATIC" -> STATIC;
                case "ALL" -> ALL;
                default -> PROGRESSIVE;
            };
        }
    }

    public record State(List<Identity> batch, List<Identity> staged, List<Identity> related,
                        int remainingDiscoveries, int misses) {
        public State {
            batch = List.copyOf(batch);
            staged = List.copyOf(staged);
            related = List.copyOf(related);
        }
    }

    private final Map<String, Entry> eligible = new LinkedHashMap<>();
    private final Set<ToolCallback> recommended = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
    private final boolean metricOnly;
    private ToolSnapshot fixed;
    private final Set<Entry> staged = new LinkedHashSet<>();
    private final Set<Entry> related = new LinkedHashSet<>();
    private List<Identity> batch = List.of();
    private int remaining = MAX_DISCOVERIES;
    private int misses;

    public TurnToolContext(CapabilityRegistry registry, boolean progressive, ToolCallback[] recommendations, State saved) {
        this(registry, progressive ? Strategy.PROGRESSIVE : Strategy.REGISTERED, recommendations, saved);
    }

    public TurnToolContext(CapabilityRegistry registry, Strategy strategy, ToolCallback[] recommendations, State saved) {
        metricOnly = registry.metricOnly();
        if (strategy != Strategy.REGISTERED) {
            registry = registry.copy();
            registry.register(Origin.DISCOVERY, new CapabilityDiscoveryTool(this));
        }
        for (var entry : registry.entries()) {
            if (entry.origin() == Origin.BUSINESS_FORM && (saved != null || strategy == Strategy.REGISTERED)) continue;
            eligible.put(entry.name(), entry);
        }
        if (recommendations != null) java.util.Collections.addAll(recommended, recommendations);
        fixed = switch (strategy) {
            case PROGRESSIVE -> null;
            case STATIC, ALL -> fixedPrimary(strategy);
            case REGISTERED -> registered(recommendations != null);
        };
        if (saved != null) {
            batch = saved.batch();
            staged.addAll(rebind(saved.staged()));
            related.addAll(rebind(saved.related()));
            remaining = Math.max(0, Math.min(saved.remainingDiscoveries(), MAX_DISCOVERIES));
            misses = saved.misses();
        }
    }

    public List<String> names() {
        return (fixed == null ? eligible.keySet() : fixed.dispatch().keySet()).stream().sorted().toList();
    }

    public boolean metricOnly() { return metricOnly; }

    private static boolean resource(Entry entry) {
        return entry.origin() == Origin.MCP || entry.origin() == Origin.DOCUMENT_SKILL;
    }

    private ToolSnapshot registered(boolean filtered) {
        var selected = new LinkedHashMap<Entry, String>();
        for (var entry : eligible.values()) {
            if (!filtered || recommended.contains(entry.callback()) || resource(entry)) selected.put(entry, "registered");
        }
        return new ToolSnapshot(selected);
    }

    private LinkedHashMap<Entry, String> core() {
        var selected = new LinkedHashMap<Entry, String>();
        for (var name : CORE) {
            Entry entry = eligible.get(name);
            if (entry != null) selected.put(entry, "core");
        }
        return selected;
    }

    private ToolSnapshot fixedPrimary(Strategy strategy) {
        var selected = core();
        sorted(TurnToolContext::resource).stream().limit(MAX_PROVIDER_TOOLS - selected.size())
                .forEach(entry -> selected.put(entry, "selected"));
        boolean all = strategy == Strategy.ALL;
        sorted(entry -> !resource(entry) && (all || recommended.contains(entry.callback()))).stream()
                .limit(MAX_PROVIDER_TOOLS - selected.size())
                .forEach(entry -> selected.put(entry, all ? "all" : "static"));
        return new ToolSnapshot(selected);
    }

    public State state() {
        return new State(batch, staged.stream().map(Entry::identity).toList(),
                related.stream().map(Entry::identity).toList(), remaining, misses);
    }

    private List<Entry> rebind(Collection<Identity> saved) {
        var result = new ArrayList<Entry>();
        for (var identity : saved) {
            var entry = eligible.get(identity.capabilityKey());
            if (entry != null && identity.equals(entry.identity())) result.add(entry);
        }
        return result;
    }

    /** Recheck the suspended call without spending or consuming any next-step recommendation. */
    public ToolSnapshot replay() {
        var selected = new LinkedHashMap<Entry, String>();
        rebind(batch).stream().filter(entry -> entry.origin() != Origin.BUSINESS_FORM)
                .forEach(entry -> selected.put(entry, "rebound"));
        return new ToolSnapshot(selected);
    }

    public ToolSnapshot freeze(String question) {
        var snapshot = fixed != null ? fixed : progressive(question);
        batch = snapshot.identities();
        staged.clear();
        related.clear();
        return snapshot;
    }

    /** Text can precede either a preparation or the discovery that stages it. */
    public boolean mayPrepareForm(ToolSnapshot snapshot) {
        if (fixed == null && discoveryAvailable()) {
            return eligible.values().stream().anyMatch(entry -> entry.origin() == Origin.BUSINESS_FORM);
        }
        return snapshot.callbacks().stream().anyMatch(Preparation.class::isInstance);
    }

    /** A steer or plan synthesis is not the original direct submission, even if the text is identical. */
    public void withdrawForms() {
        if (!eligible.values().removeIf(entry -> entry.origin() == Origin.BUSINESS_FORM)) return;
        staged.retainAll(eligible.values());
        related.retainAll(eligible.values());
        if (fixed != null) fixed = remaining(fixed);
    }

    /** Revocation may subtract from a frozen batch, including on retry. Never rank replacements here. */
    public ToolSnapshot narrow(ToolSnapshot snapshot, boolean retrievalOnly, boolean skillsAvailable) {
        // All form callbacks share the proof of this one original primary. Recheck once per offer.
        boolean lostProof = !retrievalOnly && snapshot.callbacks().stream().filter(Preparation.class::isInstance)
                .map(Preparation.class::cast).findFirst().filter(form -> !form.current()).isPresent();
        if (!retrievalOnly && !lostProof && (skillsAvailable || !eligible.containsKey("loadDocumentSkill"))) return snapshot;
        boolean removed = eligible.values().removeIf(entry ->
                lostProof && entry.origin() == Origin.BUSINESS_FORM
                        || !skillsAvailable && entry.origin() == Origin.DOCUMENT_SKILL
                        || retrievalOnly && !CapabilityRegistry.retrievalRead(entry.origin(), entry.callback()));
        if (!removed) return snapshot;
        staged.retainAll(eligible.values());
        related.retainAll(eligible.values());
        var narrowed = remaining(snapshot);
        if (fixed != null) fixed = narrowed;
        batch = narrowed.identities();
        return narrowed;
    }

    private ToolSnapshot remaining(ToolSnapshot snapshot) {
        var remaining = new LinkedHashMap<Entry, String>();
        for (var entry : rebind(snapshot.identities())) remaining.put(entry, snapshot.reasons().get(entry.name()));
        return new ToolSnapshot(remaining);
    }

    private ToolSnapshot progressive(String question) {
        var selected = core();
        var specialists = new LinkedHashMap<Entry, String>();
        add(specialists, staged, "discovered");
        var ranked = matches(question);
        add(specialists, ranked.stream().filter(e -> e.origin() == Origin.MCP).toList(), "selected");
        add(specialists, sorted(e -> e.origin() == Origin.MCP).stream().limit(2).toList(), "selected");
        add(specialists, ranked.stream().limit(4).toList(), "question");
        add(specialists, related, "related");
        add(specialists, ranked, "question");
        add(specialists, sorted(e -> recommended.contains(e.callback()) && e.identity().effect() == CapabilityRegistry.Effect.READ
                && Set.of("listHosts", "getDashboardStats", "listRecentTasks", "readOpsIncident",
                "describeOpsPlan", "getInvestigationSummary", "listSoftwareInventory").contains(e.name())), "suggested");
        selected.putAll(specialists);
        return new ToolSnapshot(selected);
    }

    private static void add(Map<Entry, String> selected, Collection<Entry> candidates, String reason) {
        int bytes = selected.keySet().stream().mapToInt(Entry::schemaBytes).sum();
        for (var entry : candidates) {
            if (selected.size() >= MAX_SPECIALISTS) break;
            if (selected.containsKey(entry) || bytes + entry.schemaBytes() > SPECIALIST_BYTES) continue;
            selected.put(entry, reason);
            bytes += entry.schemaBytes();
        }
    }

    private boolean discoveryAvailable() {
        return remaining > 0 && misses < 2;
    }

    Map<String, Object> discover(String query) {
        if (!discoveryAvailable()) return Map.of("status", "LIMIT_REACHED");
        remaining--;
        var matching = matches(query);
        if (matching.stream().map(Entry::callback).filter(Preparation.class::isInstance)
                .map(Preparation.class::cast).findFirst().filter(form -> !form.current()).isPresent()) {
            withdrawForms();
            matching = matches(query);
        }
        if (matching.isEmpty()) {
            misses++;
            return Map.of("status", "NO_MATCH", "retry", misses == 1 && remaining > 0,
                    "reason", "No matching specialist is eligible for this scope, mode and selection.");
        }
        // A successful lookup ends this retry streak, but never restores the turn's discovery budget.
        misses = 0;
        // A fixed control can describe its offered set, but never stage an omitted specialist.
        if (fixed != null) {
            return Map.of("status", "AVAILABLE", "tools", matching.stream().limit(3).map(Entry::name).toList(),
                    "remainingDiscoveries", remaining);
        }
        var reserved = new LinkedHashMap<Entry, String>();
        add(reserved, staged, "discovered");
        var top = matching.stream().limit(3).toList();
        add(reserved, top, "discovered");
        staged.addAll(reserved.keySet());
        var names = top.stream().filter(staged::contains).map(Entry::name).toList();
        if (names.isEmpty()) return Map.of("status", "NO_CAPACITY");
        return Map.of("status", "NEXT_STEP", "tools", names, "remainingDiscoveries", remaining);
    }

    private List<Entry> sorted(Predicate<Entry> include) {
        return eligible.values().stream().filter(e -> !CORE.contains(e.name())).filter(include)
                .sorted(Comparator.comparing(Entry::name)).toList();
    }

    private List<Entry> matches(String question) {
        if (question == null || question.isBlank()) return List.of();
        String text = question.toLowerCase(Locale.ROOT);
        var scores = new LinkedHashMap<Entry, Integer>();
        for (var entry : sorted(e -> fixed == null || fixed.dispatch().containsKey(e.name()))) {
            int score = text.contains(entry.name().toLowerCase(Locale.ROOT)) ? 100 : 0;
            if (entry.callback() instanceof Preparation form) {
                score += form.relevance(text);
            }
            String label = entry.origin() == Origin.MCP ? "Mcp " + entry.callback().getToolDefinition().description() : entry.name();
            for (String part : WORD.split(label)) {
                String key = part.toLowerCase(Locale.ROOT);
                if (key.length() < 3 || Set.of("get", "set", "request", "read", "the", "and", "for").contains(key)) continue;
                if (text.contains(key)) score += 4;
                else if (ALIASES.containsKey(key) && Arrays.stream(ALIASES.get(key).split(" ")).anyMatch(text::contains)) score += 2;
            }
            if (score > 0) scores.put(entry, score);
        }
        return scores.entrySet().stream().sorted(Map.Entry.<Entry, Integer>comparingByValue().reversed())
                .map(Map.Entry::getKey).toList();
    }

    /** Only controlled result structure from a native registration may recommend an eligible read. */
    public void succeeded(ToolCallback callback, String result) {
        if (fixed != null || result == null || result.length() > 128 * 1024) return;
        var source = eligible.get(callback.getToolDefinition().name());
        if (source == null || source.callback() != callback) return;
        String next = switch (source.origin()) {
            case HOSTS, SCOPED_READ -> source.name().startsWith("listHosts") ? "getHostTags" : null;
            case TASKS -> source.name().equals("listRecentTasks") ? "getTaskDetail" : null;
            case SECURITY_READ -> source.name().equals("listSecurityFindings") ? "getSecurityFinding" : null;
            case CLUSTERS -> source.name().equals("listClusters") ? "getClusterDetail" : null;
            case RULE_CLUSTERS -> source.name().equals("listRuleClusters") ? "getRuleCluster" : null;
            default -> null;
        };
        var target = eligible.get(next);
        if (target == null || target.identity().effect() != CapabilityRegistry.Effect.READ) return;
        try {
            var value = JSON.readTree(result);
            if (value == null) return;
            if (value.isArray() && !value.isEmpty() || value.path("items").isArray() && !value.path("items").isEmpty()
                    || value.path("records").isArray() && !value.path("records").isEmpty()) related.add(target);
        } catch (com.fasterxml.jackson.core.JsonProcessingException ignored) {
            // Free text is not a trusted signal.
        }
    }
}

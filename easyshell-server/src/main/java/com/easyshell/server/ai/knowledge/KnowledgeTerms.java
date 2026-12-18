package com.easyshell.server.ai.knowledge;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/** Small deterministic query expansion. Never tokenize a host, path or version into unrelated numbers. */
final class KnowledgeTerms {
    private static final Pattern TOKEN = Pattern.compile(
            "[\\p{IsHan}]+|/?[a-z0-9_]+(?:[./:@_-]+[a-z0-9_]+)*|[\\p{L}\\p{N}]{2,}");
    private static final Pattern IDENTIFIER = Pattern.compile("(?=.*[0-9./:@_-])/?[a-z0-9_]+(?:[./:@_-]+[a-z0-9_]+)*");
    private static final List<List<String>> ALIASES = List.of(
            List.of("k8s", "kubernetes"), List.of("pg", "pgsql", "postgres", "postgresql"),
            List.of("gateway", "网关"), List.of("upstream", "上游"), List.of("certificate", "证书"),
            List.of("ssl", "tls"), List.of("dns", "域名解析"), List.of("load balancer", "负载均衡"),
            List.of("elasticsearch", "es"), List.of("httpd", "apache"),
            List.of("out of memory", "oom", "内存溢出"), List.of("disk", "磁盘"), List.of("timeout", "超时"),
            List.of("host", "主机"), List.of("cluster", "集群"), List.of("workflow", "工作流"),
            List.of("investigation", "调查"), List.of("knowledge", "知识库"), List.of("approval", "审批"));
    private static final Set<String> COMMON = Set.of("怎么", "如何", "什么", "哪里", "为何", "我们", "这个", "请问",
            "服务", "问题", "一下", "查询", "排查", "故障", "帮我", "看看", "查找", "the", "is", "my", "to",
            "for", "of", "on", "how", "what", "can", "do", "and", "in", "with", "are", "why");

    private record Term(List<String> variants, int weight, boolean identifier) { }

    record Match(int score, List<String> matched, int position) { }

    private final List<Term> terms;

    KnowledgeTerms(String query) {
        String full = normalize(query).strip();
        var tokens = new LinkedHashMap<String, Term>();
        var pairs = new ArrayList<String>();
        var matcher = TOKEN.matcher(full);
        while (matcher.find()) {
            String token = matcher.group();
            if (token.codePointCount(0, token.length()) < 2 || COMMON.contains(token)) continue;
            boolean han = Character.UnicodeScript.of(token.codePointAt(0)) == Character.UnicodeScript.HAN;
            if (!han || token.codePointCount(0, token.length()) <= 4) add(tokens, token, 3);
            if (han) {
                for (var group : ALIASES) {
                    for (String alias : group) if (token.contains(alias)) add(tokens, alias, 3);
                }
                int[] units = token.codePoints().toArray();
                for (int i = 1; i < units.length; i++) pairs.add(new String(units, i - 1, 2));
            }
        }
        if (!tokens.isEmpty() || !pairs.isEmpty()) add(tokens, full, 6);
        for (String pair : pairs) {
            if (tokens.size() >= 18) break;
            if (!COMMON.contains(pair)) add(tokens, pair, 1);
        }
        terms = tokens.values().stream().sorted((a, b) -> Boolean.compare(b.identifier(), a.identifier()))
                .limit(20).toList();
    }

    private static void add(LinkedHashMap<String, Term> tokens, String token, int weight) {
        if (tokens.containsKey(token)) return;
        List<String> group = ALIASES.stream().filter(g -> g.contains(token)).findFirst().orElse(List.of(token));
        boolean exact = group.size() == 1 && IDENTIFIER.matcher(token).matches();
        tokens.put(token, new Term(group, exact ? 12 : weight, exact));
    }

    static String normalize(String text) {
        return text == null ? "" : Normalizer.normalize(text, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT);
    }

    /** Only a singleton exact term is mandatory. Aliases and ordinary words are optional. */
    String requiredIdentifier() {
        return terms.stream().filter(Term::identifier).map(term -> term.variants().get(0))
                .max(java.util.Comparator.comparingInt(String::length)).orElse(null);
    }

    boolean needsBodyForOtherTerms() {
        return terms.size() > 1;
    }

    static boolean inMetadata(String identifier, String heading, String context, String when) {
        return position(normalize(heading), identifier, true) >= 0
                || position(normalize(context), identifier, true) >= 0
                || position(normalize(when), identifier, true) >= 0;
    }

    Match score(String title, String context, String when, String body) {
        String heading = normalize(title);
        String document = normalize(context);
        String usage = normalize(when);
        int score = 0;
        int position = -1;
        var matched = new ArrayList<String>();
        for (var term : terms) {
            String best = null;
            int value = 0;
            for (var token : term.variants()) {
                int found = position(body, token, term.identifier());
                if (found >= 0 && position < 0) position = found;
                int weight = (found >= 0 ? 1 : 0)
                        + (position(heading, token, term.identifier()) >= 0 ? 6 : 0)
                        + (position(document, token, term.identifier()) >= 0 ? 3 : 0)
                        + (position(usage, token, term.identifier()) >= 0 ? 3 : 0);
                if (weight > value) {
                    value = weight;
                    best = token;
                }
            }
            if (best == null && term.identifier()) return null;
            if (best != null) {
                score += value * term.weight();
                if (!matched.contains(best)) matched.add(best);
            }
        }
        return score == 0 ? null : new Match(score, matched, Math.max(0, position));
    }

    private static int position(String text, String term, boolean exact) {
        int pos = text.indexOf(term);
        if (!exact && (term.length() > 3 || !word(term.charAt(0)))) return pos;
        while (pos >= 0) {
            int after = pos + term.length();
            if ((pos == 0 || !word(text.charAt(pos - 1)))
                    && (after == text.length() || !word(text.charAt(after)))) return pos;
            pos = text.indexOf(term, pos + 1);
        }
        return -1;
    }

    private static boolean word(char c) {
        return c >= 'a' && c <= 'z' || c >= '0' && c <= '9' || c == '_';
    }
}

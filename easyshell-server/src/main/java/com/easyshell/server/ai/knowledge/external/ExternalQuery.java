package com.easyshell.server.ai.knowledge.external;

import java.text.Normalizer;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/** A closed vocabulary, not redaction of arbitrary text. Never copy a configured term into a query. */
final class ExternalQuery {
    private ExternalQuery() {}

    private static final Set<String> CODES = words("""
            400 401 403 404 405 408 409 410 413 414 415 422 429 431 499 500 501 502 503 504 505 507
            econnrefused econnreset etimedout enospc enomem eacces emfile epipe nxdomain oom oomkilled
            crashloopbackoff imagepullbackoff
            """);
    private static final Set<String> GENERIC = words("""
            gateway upstream downstream bad health check checks timeout latency unavailable overload connection
            refused reset network routing route redirect proxy ingress load balancing cache dns tcp http https tls
            ssl certificate handshake expiry nginx apache redis mysql postgres postgresql docker kubernetes k8s
            linux cpu memory disk space storage database replication backup restore deployment rollback
            网关 網關 上游 下游 健康检查 健康檢查 超时 逾時 超時 延迟 延遲 不可用 过载 過載 连接 連接 連線
            拒绝 拒絕 重置 网络 網路 路由 重定向 代理 负载均衡 負載均衡 缓存 快取 证书 證書 握手 过期 過期
            内存 記憶體 磁盘 磁碟 空间 空間 存储 儲存 数据库 資料庫 复制 複製 备份 備份 恢复 還原 部署 发布 發布 回滚 回滾
            """);
    private static final Set<String> EXPLICIT = words("""
            easyshell startup installation install setup configuration configure migration upgrade update rollout
            restart recovery availability failover failback maintenance monitoring performance tuning optimization
            scaling capacity compression rotation quota retention container image volume pod cluster reverse
            balancing queue service systemd firewall ssh vpn dhcp udp ipv6 ipv4 port websocket elasticsearch kafka
            rabbitmq mongodb mariadb java jvm python nodejs prometheus grafana ansible helm git ci cd blue green
            canary release disaster restore policy procedure best practices
            启动 啟動 安装 安裝 配置 設定 迁移 遷移 升级 升級 更新 重启 重啟 重啟動 高可用 容灾 災難復原
            故障转移 维护 維護 监控 監控 性能 效能 调优 优化 優化 扩容 擴容 压缩 压缩包 轮换 配额 保留
            容器 镜像 映像 卷 集群 叢集 反向 队列 佇列 服务 服務 防火墙 防火牆 端口 連接埠 灰度 蓝绿 最佳实践
            """);
    private static final Set<String> OMIT = words("""
            a an the this that how why what when which where do does did can could should would is are be to of
            from at about in on with by for or and as if it i we you me help please tell show give explain describe
            get getting got seeing encounter encountering have has out more need want like
            look up find search check read see consult summarize query according use using provide say says
            manual manuals guide guides handbook handbooks documentation doc docs knowledge base runbook runbooks
            playbook reference external source troubleshooting troubleshoot investigate diagnose fix resolve handle
            causes cause steps advice problem problems common issue issues error errors code codes status failed failure
            请 請 请问 請問 麻烦 麻煩 帮我 幫我 帮忙 幫忙 想 我 你 给 給 看 查 查查 查看 查找 查询 查詢 找 搜 搜索 搜尋 检索 檢索
            读 閱讀 读取 参考 參考 根据 根據 按 一下 下 看看 解释 解釋 说明 說明 总结 總結 告诉我 告訴我
            外部 公司 企业 企業 知识库 知識庫 手册 手冊 文档 文件 指南 资料 資料 运维 運維 的 了 在 里 裡 中
            关于 關於 和 与 與 或 是 有 没有 沒有 吗 嗎 呢 么 麼 怎么 怎麼 如何 什么 什麼 哪些 为什么 為什麼
            说 說 写 寫 做 处理 處理 排查 排障 解决 解決 修复 修復 诊断 診斷 步骤 步驟 方法 方案 建议 建議
            常见 常見 原因 出现 出現 遇到 报错 報錯 错误 錯誤 故障 失败 失敗 问题 問題 状态码 狀態碼 错误码 錯誤碼 返回
            """);
    private static final Pattern PLAIN = Pattern.compile("[a-z0-9\\p{IsHan} ,、?!。]+\\.?");
    private static final Pattern WORD = Pattern.compile("[a-z0-9]+|[\\p{IsHan}]+");

    private static Set<String> words(String vocabulary) {
        return Set.copyOf(Arrays.asList(vocabulary.strip().split("\\s+")));
    }

    static List<String> terms(String question, boolean automatic) {
        if (question == null || question.length() > 256) return List.of();
        String normalized = Normalizer.normalize(question, Normalizer.Form.NFKC);
        if (normalized.stripLeading().startsWith("ERROR ")) return List.of();
        String text = normalized.toLowerCase(Locale.ROOT);
        if (text.length() > 256 || !PLAIN.matcher(text).matches()) return List.of();
        var result = new LinkedHashSet<String>();
        var words = WORD.matcher(text);
        while (words.find()) {
            String word = words.group();
            if (word.charAt(0) <= 127) {
                if (!accept(word, automatic, result)) return List.of();
            } else {
                // Consume the entire phrase, including question words. Unknown fragments, identifiers,
                // pasted logs and mixed-in credentials invalidate the question rather than being skipped.
                for (int i = 0; i < word.length();) {
                    int end = Math.min(word.length(), i + 6);
                    while (end > i && !accept(word.substring(i, end), automatic, result)) end--;
                    if (end == i) return List.of();
                    i = end;
                }
            }
        }
        return result.size() > 8 ? List.of() : List.copyOf(result);
    }

    private static boolean accept(String word, boolean automatic, Set<String> result) {
        if ("check".equals(word) && !result.contains("health")) return true;
        if (GENERIC.contains(word) || CODES.contains(word) || !automatic && EXPLICIT.contains(word)) {
            result.add(word);
            return true;
        }
        return OMIT.contains(word);
    }

    static String matchingQuery(List<String> terms, List<String> allowed) {
        if (allowed == null || allowed.isEmpty() || allowed.size() > 64) return null;
        var matches = new LinkedHashSet<String>();
        for (String input : allowed) {
            if (input == null || input.length() > 32) continue;
            String word = input.strip().toLowerCase(Locale.ROOT);
            if (terms.contains(word)) matches.add(word);
        }
        if (matches.isEmpty()) return null;
        return String.join(" ", terms.stream().filter(t -> matches.contains(t) || CODES.contains(t)).toList());
    }
}

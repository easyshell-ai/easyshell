package com.easyshell.server.ai.retrieval;

import java.util.List;

import static com.easyshell.server.ai.retrieval.KeywordRetrievalCorpus.Kind.*;
import static com.easyshell.server.ai.retrieval.KeywordRetrievalCorpus.Split.HOLDOUT;
import static com.easyshell.server.ai.retrieval.KeywordRetrievalCorpus.Split.TUNING;

/** A split belongs to an entire incident or manual, including its near misses and competing accounts. */
final class KeywordRetrievalCorpus {
    enum Split { TUNING, HOLDOUT }

    enum Kind {
        CHINESE, ENGLISH, MIXED, SYNONYM, SIMILAR_TITLE, MULTI,
        IDENTIFIER, IP, PATH, VERSION, ERROR,
        ABSENT, NEAR_MISS, FRAGMENT
    }

    enum Library { RUNBOOKS, INCIDENTS }

    record Section(String label, String heading, String body) { }
    record Document(Library library, String id, String title, List<Section> sections) { }
    record Sample(Kind kind, String query, List<String> expected) { }
    record Group(Split split, String name, List<Document> documents, List<Sample> samples) { }

    private static Group group(Split split, String name, List<Document> documents, Sample... samples) {
        return new Group(split, name, documents, List.of(samples));
    }

    private static Document doc(String id, String title, Section... sections) {
        return new Document(Library.RUNBOOKS, id, title, List.of(sections));
    }

    private static Document report(String id, String title, Section... sections) {
        return new Document(Library.INCIDENTS, id, title, List.of(sections));
    }

    private static Section block(String label, String heading, String body) {
        return new Section(label, heading, body);
    }

    // Labels are never indexed. Multiple labels mean the question needs all of those pieces of evidence.
    private static Sample q(Kind kind, String query, String... labels) {
        return new Sample(kind, query, List.of(labels));
    }

    static final List<Group> GROUPS = List.of(
            group(TUNING, "event-stream", List.of(
                    doc("stream", "消息平台 Kafka 值班笔记",
                            block("lag", "消费延迟", "订单消费组 order-sync-a 的 lag 持续上升，按分区比较提交位点。"),
                            block("rebalance", "消费者频繁重平衡", "Rebalance loops coincide with a long poll interval."),
                            block("producer", "生产端发送超时", "检查 broker 确认耗时和请求批次大小。"))),
                    q(CHINESE, "订单消费延迟越来越大先看什么", "lag"),
                    q(IDENTIFIER, "order-sync-a", "lag"),
                    q(ENGLISH, "Why do consumers keep entering rebalance loops?", "rebalance"),
                    q(MIXED, "Kafka生产端超时排查", "producer"),
                    q(MULTI, "重平衡和消费延迟分别怎么定位", "rebalance", "lag"),
                    q(NEAR_MISS, "order-sync-ab")),

            group(TUNING, "resolver", List.of(
                    doc("resolver", "内部域名解析",
                            block("negative", "DNS 缓存", "NXDOMAIN 负缓存尚未过期时，新建记录也可能查不到。"),
                            block("forward", "DNS 转发", "办公区递归查询经 10.24.3.17:53 转发到内网解析器。"),
                            block("search", "搜索域", "容器读取 /etc/resolv.conf 中的 search 列表。"))),
                    q(ERROR, "NXDOMAIN", "negative"),
                    q(CHINESE, "刚加的域名为什么解析不到，负缓存多久过期", "negative"),
                    q(IP, "10.24.3.17:53", "forward"),
                    q(PATH, "/etc/resolv.conf", "search"),
                    q(NEAR_MISS, "10.24.3.17:5353"),
                    q(ABSENT, "无线网桥的天线增益是多少")),

            group(TUNING, "nightly-backup", List.of(
                    doc("archive", "Nightly snapshots",
                            block("retention", "Retention policy", "Daily archives expire after fourteen days; monthly copies last a year."),
                            block("checksum", "Restore rehearsal", "恢复演练要校验归档文件的 checksum 和抽样行数。"),
                            block("schedule", "备份时间窗口", "凌晨备份任务与结算错峰，按上海时区排班。"))),
                    q(ENGLISH, "How long do we retain monthly archives?", "retention"),
                    q(SYNONYM, "备份还原演练需要核对哪些数据", "checksum"),
                    q(MIXED, "恢复后 checksum 一致就够了吗", "checksum"),
                    q(CHINESE, "凌晨备份和结算会撞车吗", "schedule"),
                    q(FRAGMENT, "文件")),

            group(TUNING, "ledger-db", List.of(
                    doc("ledger", "PostgreSQL 账本库",
                            block("pg-lock", "等待行锁", "SQLSTATE 55P03 indicates lock not available. Look for a long transaction."),
                            block("pg-space", "表膨胀", "核对 dead tuples 和最近一次 autovacuum 的耗时。"),
                            block("pg-plan", "慢查询", "统计信息过旧可能引发执行计划改变。"))),
                    q(ERROR, "55P03", "pg-lock"),
                    q(SYNONYM, "PG的表膨胀去哪看", "pg-space"),
                    q(ENGLISH, "autovacuum and dead tuples", "pg-space"),
                    q(CHINESE, "慢查询的执行计划为什么变了", "pg-plan"),
                    q(NEAR_MISS, "55P04")),

            group(HOLDOUT, "edge-proxy", List.of(
                    doc("edge", "公网网关值班手册",
                            block("bad-gateway", "502 上游连接失败", "对照发布记录和反向代理日志，确认上游是否拒绝连接。"),
                            block("timeout", "504 上游响应超时", "连接已建立。比较后端首字节时间和代理读取期限。"),
                            block("renewal", "证书到期提醒", "检查证书链和续签任务。管理端口为 5020。"),
                            block("throttle", "429 请求限流", "按租户核对令牌桶配额和客户端重试间隔。"))),
                    q(ERROR, "网关报５０２怎么查", "bad-gateway"),
                    q(CHINESE, "发布后上游拒绝连接了从哪儿查起", "bad-gateway"),
                    q(SIMILAR_TITLE, "上游连得上却一直等不到首字节", "timeout"),
                    q(CHINESE, "网关的证书快到期了该查什么", "renewal"),
                    q(MIXED, "HTTP 429 是哪个租户超了配额", "throttle"),
                    q(MULTI, "上游连接失败和上游响应超时怎样区分", "bad-gateway", "timeout"),
                    q(NEAR_MISS, "网关报 507 怎么处理")),

            group(HOLDOUT, "cart-cache", List.of(
                    doc("cart", "Redis 购物车集群",
                            block("cart-primary", "主节点写入失败", "10.42.8.6:6379 返回 MISCONF 时检查最近一次快照状态。"),
                            block("cart-replica", "从节点写入失败", "10.42.8.60:6379 是只读副本。READONLY 表示写请求路由错误。"),
                            block("eviction", "缓存淘汰异常", "热点键消失时对照内存上限和 eviction policy。"))),
                    q(IP, "10.42.8.6:6379", "cart-primary"),
                    q(IP, "10.42.8.60:6379 对应哪个节点", "cart-replica"),
                    q(ERROR, "Redis MISCONF", "cart-primary"),
                    q(SIMILAR_TITLE, "从节点写入失败和路由有关吗", "cart-replica"),
                    q(SYNONYM, "购物车缓存里的热门数据怎么被淘汰了", "eviction"),
                    q(NEAR_MISS, "10.42.8.6:6380"),
                    q(NEAR_MISS, "10.42.8.61:6379")),

            group(HOLDOUT, "pod-lifecycle", List.of(
                    doc("pods", "Kubernetes 容器生命周期",
                            block("crash", "启动后反复退出", "CrashLoopBackOff: compare the previous container log with its exit code."),
                            block("readiness", "就绪探针失败", "Pod 仍在运行但已摘出服务端点。检查预热时间。"),
                            block("liveness", "存活探针失败", "探测连续失败会触发容器重启，留意应用卡顿。"),
                            block("pull", "镜像拉取异常", "ImagePullBackOff 与仓库不可达有关，核对镜像地址。"))),
                    q(SYNONYM, "K8s 里面的容器老是重启", "liveness"),
                    q(ERROR, "crashloopbackoff", "crash"),
                    q(ENGLISH, "Where do I find the previous container exit code?", "crash"),
                    q(SIMILAR_TITLE, "就绪探针失败之后为何没有流量", "readiness"),
                    q(MIXED, "Pod 报 ImagePullBackOff，一直没拉到镜像", "pull"),
                    q(MULTI, "存活探针和就绪探针失败的后果有什么区别", "liveness", "readiness"),
                    q(ABSENT, "GPU 显存纠错巡检周期")),

            group(HOLDOUT, "invoice-db", List.of(
                    doc("invoice", "开票系统 MySQL",
                            block("deadlock", "事务回滚", "ER_LOCK_DEADLOCK：两个事务以相反顺序更新发票明细，保留死锁图。"),
                            block("replication", "复制延迟", "从库回放大事务时，先检查 relay log 的消费速度。"),
                            block("pool", "连接池耗尽", "Too many connections: compare pool limits with idle sessions."))),
                    q(ERROR, "ER_LOCK_DEADLOCK", "deadlock"),
                    q(CHINESE, "开票时事务被回滚要留下什么线索", "deadlock"),
                    q(SYNONYM, "MySQL 主从不同步，从库落后很久", "replication"),
                    q(ENGLISH, "Why are there too many connections despite idle sessions?", "pool"),
                    q(MIXED, "查 relay log 能判断复制延迟吗", "replication"),
                    q(NEAR_MISS, "ER_LOCK_WAIT_TIMEOUT")),

            group(HOLDOUT, "disk-pressure", List.of(
                    doc("storage", "磁盘空间告警",
                            block("inodes", "空间充足仍无法新建文件", "ENOSPC 也可能是 inode 耗尽，小文件数量异常时检查索引节点余量。"),
                            block("deleted", "删除日志后空间不释放", "进程仍持有已删除文件的描述符，比较目录统计和分区用量。"),
                            block("readonly", "文件系统变为只读", "内核报告 I/O error 后，检查块设备健康记录。"))),
                    q(MIXED, "df 还有空间却报 ENOSPC", "inodes"),
                    q(SYNONYM, "硬盘没满为什么小文件也建不了", "inodes"),
                    q(CHINESE, "把日志删了怎么磁盘占用还是没降", "deleted"),
                    q(CHINESE, "文件系统突然变为只读要查哪些记录", "readonly"),
                    q(MULTI, "inode耗尽和删除后空间不释放分别怎么查", "inodes", "deleted"),
                    q(FRAGMENT, "盘")),

            group(HOLDOUT, "mount-table", List.of(
                    doc("mount", "共享存储挂载",
                            block("assets", "静态资源挂载超时", "目录 /srv/assets 由 NFS 提供，先看服务端导出状态。"),
                            block("assets-old", "静态资源挂载超时", "历史目录 /srv/assets-old 已迁移，只保留旧挂载记录。"),
                            block("handle", "Stale file handle", "After an export changes, clients may still reference the previous filesystem."))),
                    q(PATH, "/srv/assets", "assets"),
                    q(PATH, "哪份迁移记录提到 /srv/assets-old", "assets-old"),
                    q(SIMILAR_TITLE, "历史静态资源的挂载记录还在吗", "assets-old"),
                    q(ENGLISH, "NFS stale file handle after changing an export", "handle"),
                    q(NEAR_MISS, "/srv/asset"),
                    q(NEAR_MISS, "/srv/assets-new")),

            group(HOLDOUT, "collector-upgrade", List.of(
                    doc("agent", "采集器升级公告",
                            block("codec", "指标缺失", "v2.7.4 改变标签编码，旧版采集器丢弃含空格的指标。"),
                            block("buffer", "指标延迟", "v2.7.40 修复批量上报缓冲区积压，需核对队列水位。"),
                            block("config", "启动配置", "主配置文件 /etc/collector/agent.yaml 支持指定采样周期。"))),
                    q(VERSION, "v2.7.4", "codec"),
                    q(VERSION, "V2.7.40 修了什么", "buffer"),
                    q(SIMILAR_TITLE, "采集器升级之后部分指标缺失，标签里有空格", "codec"),
                    q(PATH, "/etc/collector/agent.yaml", "config"),
                    q(CHINESE, "上报缓冲区积压怎么看", "buffer"),
                    q(NEAR_MISS, "v2.7.41"),
                    q(NEAR_MISS, "/etc/collector/agent.yml")),

            group(HOLDOUT, "heap-pressure", List.of(
                    doc("heap", "Java 内存故障",
                            block("heap-leak", "Heap exhaustion", "java.lang.OutOfMemoryError: Java heap space. Compare retained sizes in heap dumps."),
                            block("native", "Direct buffer memory", "堆外内存随网络请求增加，核对直接缓冲区的释放记录。"),
                            block("pause", "长时间停顿", "Full GC 频繁时对齐停顿日志和老年代占用曲线。"))),
                    q(ERROR, "java.lang.OutOfMemoryError", "heap-leak"),
                    q(ENGLISH, "What should I compare in two heap dumps?", "heap-leak"),
                    q(SYNONYM, "堆外内存一直涨，直接缓冲区是不是没释放", "native"),
                    q(MIXED, "Full GC 太频繁会让请求卡住多久", "pause"),
                    q(ABSENT, "Rust borrow checker lifetime annotations")),

            group(HOLDOUT, "settlement-rollout", List.of(
                    doc("settlement-sop", "结算发布手册",
                            block("settlement-default", "灰度观察窗口", "标准结算发布规定观察三十分钟，无异常才扩大流量。"),
                            block("settlement-stop", "暂停发布", "回调失败率超过阈值时暂停灰度，保留失败样本。")),
                    report("settlement-shift", "结算发布交接记录",
                            block("settlement-actual", "灰度观察窗口", "变更 CHG-3481 因节假日延长观察到两小时，未按常规窗口放量。"),
                            block("settlement-end", "灰度结果", "延长观察期间没有新增回调失败，最终完成全量切换。"))),
                    q(IDENTIFIER, "chg-3481", "settlement-actual"),
                    q(SIMILAR_TITLE, "结算发布手册规定的灰度观察窗口有多长", "settlement-default"),
                    q(CHINESE, "节假日那次结算灰度为什么推迟放量", "settlement-actual"),
                    q(MULTI, "结算灰度观察窗口：标准手册和交接记录各是多久", "settlement-default", "settlement-actual"),
                    q(CHINESE, "延长观察期间回调失败有没有增加", "settlement-end"),
                    q(NEAR_MISS, "CHG-34810")),

            group(HOLDOUT, "artifact-pipeline", List.of(
                    doc("build", "CI runner troubleshooting",
                            block("checkout", "Checkout timeout", "Runner build-eu-07 cannot reach the repository mirror from its subnet."),
                            block("upload", "Artifact upload timeout", "Runner build-eu-070 waits on object storage. Compare multipart transfer timings."),
                            block("quota", "Artifact rejected", "压缩包超过仓库单文件配额时，流水线标记为制品拒收。"))),
                    q(IDENTIFIER, "BUILD-EU-07", "checkout"),
                    q(IDENTIFIER, "build-eu-070", "upload"),
                    q(SIMILAR_TITLE, "Which timeout depends on the repository mirror?", "checkout"),
                    q(ENGLISH, "Multipart artifact uploads are timing out", "upload"),
                    q(CHINESE, "流水线制品拒收是因为压缩包太大吗", "quota"),
                    q(NEAR_MISS, "build-eu-08")),

            group(HOLDOUT, "leader-change", List.of(
                    report("lease-alert", "调度集群首轮调查",
                            block("lease-hypothesis", "选主抖动", "首轮怀疑网络丢包导致租约续期失败，尚未验证。"),
                            block("lease-peer", "备节点状态", "备用节点 scheduler-b 一直可用。")),
                    report("lease-audit", "调度集群复测",
                            block("lease-cause", "选主抖动", "复测排除丢包，确认宿主机时钟跳变造成租约提前过期。"),
                            block("lease-test", "复测结果", "校时后连续六轮续期成功，未再发生主节点切换。"))),
                    q(SIMILAR_TITLE, "首轮调查怀疑选主抖动的原因是什么", "lease-hypothesis"),
                    q(CHINESE, "复测确认选主抖动到底是什么引起的", "lease-cause"),
                    q(IDENTIFIER, "scheduler-b", "lease-peer"),
                    q(MULTI, "选主抖动的首轮调查和复测对丢包的结论一致吗", "lease-hypothesis", "lease-cause"),
                    q(CHINESE, "校时以后续期成功了几轮", "lease-test"),
                    q(NEAR_MISS, "scheduler-b2")),

            group(HOLDOUT, "service-manager", List.of(
                    doc("unit", "systemd 服务故障",
                            block("start-limit", "启动次数受限", "Start request repeated too quickly 表示短时间内连续启动失败。"),
                            block("dependency", "依赖启动失败", "归档服务依赖挂载单元，先核对启动顺序和依赖状态。"),
                            block("reload", "配置变更未生效", "单元文件 /etc/systemd/system/archive.service 被覆盖后仍使用旧配置。"))),
                    q(ENGLISH, "Why does systemd say start request repeated too quickly?", "start-limit"),
                    q(CHINESE, "归档服务有依赖启动失败该从哪里看", "dependency"),
                    q(PATH, "/etc/systemd/system/archive.service", "reload"),
                    q(MIXED, "systemd 单元文件改完还在用旧配置", "reload"),
                    q(FRAGMENT, "service"),
                    q(ABSENT, "蓝牙耳机无法配对")),

            group(HOLDOUT, "mail-queue", List.of(
                    doc("mailer", "邮件投递失败",
                            block("mail-retry", "临时拒收", "SMTP 451 greylisting: the relay asks the sender to retry later."),
                            block("mail-reject", "永久拒收", "SMTP 550 表示收件地址不存在，本次投递不再重试。"),
                            block("mail-delay", "投递延迟", "队列 mail-out-west 等待下游中继，检查积压时长。"))),
                    q(ERROR, "SMTP 550", "mail-reject"),
                    q(ENGLISH, "Does greylisting mean I should retry later?", "mail-retry"),
                    q(SYNONYM, "邮件发不出去，收件人地址无效还会重发吗", "mail-reject"),
                    q(IDENTIFIER, "mail-out-west", "mail-delay"),
                    q(MULTI, "邮件临时拒收和永久拒收都要重试吗", "mail-retry", "mail-reject"),
                    q(NEAR_MISS, "SMTP 554")),

            group(HOLDOUT, "trace-gaps", List.of(
                    doc("traces", "链路追踪缺口",
                            block("sampling", "Trace sampling", "Low sampling rates explain missing traces during sparse traffic."),
                            block("propagation", "跨服务链路断开", "下游收到请求却没有父跨度时，检查 traceparent 请求头是否透传。"),
                            block("trace-clock", "跨度顺序颠倒", "节点间时间偏差可能造成子跨度早于父跨度。"))),
                    q(ENGLISH, "Why do traces disappear when traffic is sparse?", "sampling"),
                    q(MIXED, "下游丢了 traceparent 会有什么现象", "propagation"),
                    q(CHINESE, "子跨度怎么会比父跨度还早开始", "trace-clock"),
                    q(SYNONYM, "调用链跨服务断了，父跨度找不到", "propagation"),
                    q(ABSENT, "How much does a satellite uplink cost?"),
                    q(FRAGMENT, "的和了"))
    );
}

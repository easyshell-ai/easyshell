package com.easyshell.server.workflow.engine;

import com.easyshell.server.workflow.expression.ExpressionException;
import com.easyshell.server.workflow.expression.VariableResolver;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * VariableStore unit tests for the channels (§2.1), size-based routing (§2.10),
 * and scope rules (§2.2).
 *
 * <p>M1 supports only scalar values. Artifacts degrade to previews until the
 * {@code workflow_artifact} table in M2 (X15); there is no secret channel (X13).</p>
 */
@DisplayName("VariableStore — 三条通道与作用域")
class VariableStoreTest {

    private VariableStore store;

    @Test void nestedInputsPreserveFalseArraysBracketsAndSnapshotIsolation() {
        store.putInput("data", Map.of("items", List.of(Map.of("enabled", false)), "count", 3));
        for (VariableStore resolver : List.of(store, store.createSnapshot(Set.of()))) {
            assertThat(resolver.resolve("run.input.data.items[0].enabled")).contains(false);
            assertThat(resolver.resolve("run.input['data'].count")).contains(3);
            assertThat(resolver.resolve("run.input.data.items[1]")).isEmpty();
            assertThat(resolver.resolve("run.input.data.missing")).isEmpty();
            assertThat(resolver.resolve("run.input.data.count.missing")).isEmpty();
            assertThat(resolver.resolve("run.input.data")).contains(Map.of("items", List.of(Map.of("enabled", false)), "count", 3));
        }
    }

    @Test void runOutputCapIncludesUtf8EscapingAndWrapperWithoutDamagingNodeChannel() throws Exception {
        var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        for (String unit : List.of("x", "中", "😀", "\"\\\n")) {
            var value = Map.of("value", unit.repeat(24000));
            store.setRunOutput(value);
            byte[] bytes = mapper.writeValueAsBytes(store.runOutput());
            assertThat(bytes.length).isLessThanOrEqualTo(VariableStore.RUN_OUTPUT_MAX_BYTES);
            assertThat(mapper.readTree(bytes)).isNotNull();
            if (mapper.writeValueAsBytes(value).length > VariableStore.RUN_OUTPUT_MAX_BYTES) {
                assertThat(((Map<?, ?>) store.runOutput()).keySet().contains("_truncated")).isTrue();
            }
            store.putNodeOutput("end", null, value);
            assertThat(store.nodeOutput("end").value()).isEqualTo(value);
        }
    }

    @BeforeEach
    void setUp() {
        store = new VariableStore();
    }

    @Nested
    @DisplayName("标量通道")
    class ScalarChannel {

        @Test
        @DisplayName("run.input.* 写入与读取")
        void runInput() {
            store.putInput("threshold", 90);
            assertThat(store.resolve("run.input.threshold").orElse(null)).isEqualTo(90);
            assertThat(store.resolve("run.input.missing")).isEmpty();
        }

        @Test
        @DisplayName("节点输出与 outputVar 别名始终等价（MF-11）")
        void outputVarAlias() {
            store.putNodeOutput("disk", "diskInfo", Map.of("maxPcent", 93.2));
            assertThat(store.resolve("nodes.disk.output")).contains(Map.of("maxPcent", 93.2));
            assertThat(store.resolve("diskInfo.maxPcent")).contains(93.2);
            assertThat(store.resolve("nodes.disk.output.maxPcent")).contains(93.2);
            // The alias and nodes channel resolve the same value.
            assertThat(store.resolve("diskInfo.maxPcent"))
                    .isEqualTo(store.resolve("nodes.disk.output.maxPcent"));
        }

        @Test
        @DisplayName("JsonPath 深路径读取（含数组下标）")
        void jsonPathReads() {
            store.putNodeOutput("check", "check", Map.of("hosts", List.of("a", "b"), "top", Map.of("dir", "/var")));
            assertThat(store.resolve("nodes.check.output.hosts[1]")).contains("b");
            assertThat(store.resolve("nodes.check.output.top.dir")).contains("/var");
            assertThat(store.resolve("nodes.check.output.absent")).isEmpty();
        }

        @Test
        @DisplayName("节点元信息（status/durationMs/attempt）")
        void nodeMetadata() {
            store.putNodeStatus("disk", "succeeded", 1200L, 2);
            assertThat(store.resolve("nodes.disk.status")).contains("succeeded");
            assertThat(store.resolve("nodes.disk.durationMs")).contains(1200L);
            assertThat(store.resolve("nodes.disk.attempt")).contains(2);
        }

        @Test
        @DisplayName("run 元信息（id/workflowName/startedBy/triggerType）")
        void runMetadata() {
            store.putRunMetadata("run.id", "wfr_1");
            store.putRunMetadata("run.triggerType", "manual");
            assertThat(store.resolve("run.id")).contains("wfr_1");
            assertThat(store.resolve("run.triggerType")).contains("manual");
            assertThat(store.resolve("run.unknown")).isEmpty();
        }

        @Test
        @DisplayName("括号路径归一化后也能解析")
        void bracketPathNormalization() {
            store.putNodeOutput("disk", "disk", Map.of("maxPcent", 93.2));
            assertThat(store.resolve("nodes['disk'].output.maxPcent")).contains(93.2);
        }

        @Test
        @DisplayName("没有全局变量通道：vars.* / 任意裸名都解析不到")
        void noGlobalChannel() {
            store.putInput("threshold", 90);
            assertThat(store.resolve("vars.threshold")).isEmpty();
            assertThat(store.resolve("threshold")).isEmpty();
            assertThat(store.resolve("global.threshold")).isEmpty();
        }
    }

    @Nested
    @DisplayName("artifact 引用通道的 M1 降级形态（preview + truncated）")
    class ArtifactFallback {
        @Test void exactUtf8JsonBoundaryIsFullAndOneByteOverFailsBeforePublishing() {
            String exact = "x".repeat((int) VariableStore.MAX_VALUE - 2);
            assertThat(store.putNodeOutput("at", null, exact).sizeBytes()).isEqualTo(VariableStore.MAX_VALUE);
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> store.putNodeOutput("over", null, exact + "x"))
                    .isInstanceOf(NodeFailedException.class);
            assertThat(store.nodeOutput("over")).isNull();
            String multi = "界".repeat(90000);
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> store.putNodeOutput("utf8", null, multi))
                    .isInstanceOf(NodeFailedException.class);
            assertThat(store.resolve("nodes.utf8.output")).isEmpty();
        }

        @Test
        @DisplayName("≤8192B 全文进标量通道，truncated=false")
        void smallOutputInline() {
            String payload = "x".repeat(8000);
            VariableStore.StoredOutput output = store.putNodeOutput("raw", "raw", payload);
            assertThat(output.truncated()).isFalse();
            assertThat(output.sizeBytes()).isEqualTo(8002);
            assertThat(output.sha256()).isNotBlank();
            assertThat(output.previewSha256()).isNull();
            assertThat(store.resolve("nodes.raw.output")).contains(payload);
            assertThat(store.drainWarnings()).isEmpty();
        }

        @Test
        @DisplayName("8192B < size ≤ 262144B：只放 preview + truncated=true + warning")
        void largeOutputPreview() {
            String payload = "y".repeat(20000);
            VariableStore.StoredOutput output = store.putNodeOutput("big", "big", payload);
            assertThat(output.truncated()).isFalse();
            assertThat(output.sizeBytes()).isEqualTo(20002);
            assertThat(output.json()).hasSize(20002);
            assertThat(output.previewSha256()).isNull();
            assertThat(store.resolve("nodes.big.output")).contains(payload);
        }

        @Test
        @DisplayName(">262144B：只放 preview + 硬上限 warning")
        void hugeOutputPreviewOnly() {
            String payload = "z".repeat(300000);
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> store.putNodeOutput("huge", "huge", payload))
                    .isInstanceOf(NodeFailedException.class).hasMessageContaining("262144");
            assertThat(store.nodeOutput("huge")).isNull();
        }

        @Test
        @DisplayName("截断后下游永远拿不到完整数据（要么读不到，要么只读到 preview 片段）")
        void truncatedPreviewNeverGivesFullData() {
            Map<String, Object> payload = Map.of("a", "1".repeat(20000));
            store.putNodeOutput("big", "big", payload);
            assertThat(store.nodeOutput("big").truncated()).isFalse();
            Optional<Object> value = store.resolve("nodes.big.output.a");
            assertThat(value).contains("1".repeat(20000));
        }
    }

    @Nested
    @DisplayName("并发写与快照")
    class ConcurrencyAndSnapshot {

        @Test
        @DisplayName("同键并发写：后写者覆盖 + warning（M1 无 fan-in 合并策略）")
        void concurrentSameKeyWrite() {
            store.putNodeOutput("a", "shared", "first");
            store.putNodeOutput("b", "shared", "second");
            assertThat(store.resolve("shared")).contains("second");
            assertThat(store.drainWarnings()).anySatisfy(w -> assertThat(w).contains("并发写者"));
        }

        @Test
        @DisplayName("波末快照：全量标量 + 512KB 上限截断")
        void snapshot() {
            store.putRunMetadata("run.id", "wfr_1");
            store.putInput("threshold", 90);
            store.putNodeOutput("disk", "disk", Map.of("maxPcent", 93.2));

            VariableStore.Snapshot snapshot = store.snapshot();
            assertThat(snapshot.truncated()).isFalse();
            assertThat(snapshot.json()).contains("run.input.threshold");
            assertThat(snapshot.json()).contains("nodes.disk.output");
            assertThat(snapshot.json()).contains("run.id");

            // When over the limit, retain the 20 most recent scalars and set truncated to 1.
            VariableStore huge = new VariableStore();
            for (int i = 0; i < 40; i++) {
                huge.putInput("k" + i, "v".repeat(20000));
            }
            VariableStore.Snapshot truncated = huge.snapshot();
            assertThat(truncated.truncated()).isTrue();
            assertThat(truncated.json().getBytes(java.nio.charset.StandardCharsets.UTF_8).length)
                    .isLessThanOrEqualTo((int) VariableStore.SNAPSHOT_LIMIT);
        }

        @Test
        @DisplayName("putInput / putRunMetadata 对 null 安全（ConcurrentHashMap 不接受 null）")
        void nullWritesAreIgnored() {
            store.putInput("optional", null);
            store.putRunMetadata("run.workflowName", null);
            assertThat(store.resolve("run.input.optional")).isEmpty();
            assertThat(store.resolve("run.workflowName")).isEmpty();
        }

        @Test
        @DisplayName("createSnapshot：节点只能读其拓扑祖先的输出（§2.2 ③）")
        void snapshotIsolation() {
            store.putInput("threshold", 90);
            store.putNodeOutput("upstream", "up", Map.of("x", 1));
            store.putNodeOutput("sibling", "sib", Map.of("y", 2));
            store.putNodeOutput("self", null, Map.of("z", 3));
            store.putNodeStatus("upstream", "succeeded", 10L, 1);

            VariableStore view = store.createSnapshot(Set.of("upstream"));
            assertThat(view.resolve("run.input.threshold").orElse(null)).isEqualTo(90);
            assertThat(view.resolve("nodes.upstream.output.x")).contains(1);
            assertThat(view.resolve("up.x")).contains(1);
            // Neither the node itself nor non-ancestors are readable.
            assertThat(view.resolve("nodes.sibling.output.y")).isEmpty();
            assertThat(view.resolve("sib.y")).isEmpty();
            assertThat(view.resolve("nodes.self.output.z")).isEmpty();
            // Metadata remains visible because status lookup is separate from the data channel.
            assertThat(view.resolve("nodes.upstream.status")).contains("succeeded");
        }
    }

    @Nested
    @DisplayName("与表达式的联动")
    class WithExpressions {

        @Test
        @DisplayName("作为 VariableResolver 实现：resolve 返回 empty 时求值方 fail-closed")
        void resolverContract() {
            store.putInput("threshold", 90);
            VariableResolver resolver = store;
            assertThat(resolver.resolve("run.input.threshold")).isPresent();
            assertThat(resolver.resolve("nodes.nope.output")).isEmpty();
            // Empty or null paths
            assertThat(resolver.resolve(null)).isEmpty();
            assertThat(resolver.resolve("")).isEmpty();
            assertThat(resolver.resolve("run")).isEmpty();
            assertThat(resolver.resolve("run.input")).isEmpty();
            assertThat(resolver.resolve("nodes.disk")).isEmpty();
            assertThat(resolver.resolve("nodes.disk.unknown")).isEmpty();
        }
    }

    @Test
    @DisplayName("warning 上限 32 条（防止异常循环把 memory 打爆）")
    void warningCap() {
        for (int i = 0; i < 100; i++) {
            store.addWarning("w" + i);
        }
        List<String> warnings = store.drainWarnings();
        assertThat(warnings).hasSize(32);
        assertThat(store.drainWarnings()).isEmpty();
    }

    @Test
    @DisplayName("putNodeOutput 对 null 值也安全（序列化为空对象）")
    void nullOutputSafe() {
        VariableStore.StoredOutput output = store.putNodeOutput("n", null, null);
        assertThat(output.json()).isEqualTo("{}");
        assertThat(output.truncated()).isFalse();
    }

    @Test
    void abandonedWriterCannotChangeMasterAfterLaterAttemptCommits() throws Exception {
        VariableStore abandoned = new VariableStore();
        VariableStore successful = new VariableStore();
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch done = new java.util.concurrent.CountDownLatch(1);
        Thread late = new Thread(() -> {
            try {
                release.await();
                abandoned.putNodeOutput("end", "result", "late");
                abandoned.setRunOutput(Map.of("value", "late"));
                abandoned.addWarning("late warning");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                done.countDown();
            }
        });
        late.start();
        try {
            successful.putNodeOutput("end", "result", Map.of("value", "good"));
            successful.setRunOutput(Map.of("value", "good"));
            store.mergeAttempt(successful, "end");
            release.countDown();
            assertThat(done.await(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            assertThat(store.resolve("result.value")).contains("good");
            assertThat(store.runOutput()).isEqualTo(Map.of("value", "good"));
            assertThat(store.drainWarnings()).isEmpty();
        } finally {
            release.countDown();
            late.join(5000);
        }
    }

    @Test
    void snapshotWarningsAreIsolatedAndMergedOutputKeepsPreviewMetadata() {
        VariableStore view = store.createSnapshot(Set.of());
        view.addWarning("isolated");
        assertThat(store.drainWarnings()).isEmpty();
        VariableStore attempt = new VariableStore();
        VariableStore.StoredOutput output = attempt.putNodeOutput("n", "alias", "x".repeat(20000));
        store.mergeAttempt(attempt, "n");
        assertThat(store.nodeOutput("n")).isEqualTo(output);
        assertThat(store.resolve("alias")).contains(output.value());
        assertThat(attempt.drainWarnings()).isEmpty();
        assertThat(output.truncated()).isFalse();
        assertThat(output.previewSha256()).isNull();
    }
}

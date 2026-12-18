package com.easyshell.server.ai.service;

import com.easyshell.server.support.MigratedH2TestSupport;
import com.easyshell.server.ai.attachment.repository.AiChatAttachmentRepository;
import com.easyshell.server.ai.service.stream.ChatRunRecord;
import com.easyshell.server.ai.service.stream.ChatRunStore;
import com.easyshell.server.ai.service.stream.JdbcChatRunStore;
import com.easyshell.server.ai.usage.ActualUsageQuery;
import com.easyshell.server.ai.usage.ActualUsageRecorder;
import com.easyshell.server.ai.usage.ActualUsageService;
import com.easyshell.server.ai.usage.JdbcActualUsageRecorder;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** Real snapshot persistence and usage reporting with an isolated application database. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
class AiWorkspaceWiringTest extends MigratedH2TestSupport {
    @MockitoBean
    private StringRedisTemplate stringRedisTemplate;

    @Autowired private AiChatAttachmentRepository attachments;
    @Autowired private AiChatRuns runs;
    @Autowired private ChatRunStore store;
    @Autowired private ActualUsageRecorder recorder;
    @Autowired private ActualUsageService usage;
    @Autowired private JdbcTemplate jdbc;

    @Test
    void workspaceBeansResolveAndMigratedRecoveryAndAttachmentTablesAreUsable() {
        assertThat(store).isInstanceOf(JdbcChatRunStore.class);
        assertThat(attachments.findByMessageIdOrderByCreatedAtAsc(-1L)).isEmpty();

        String runId = UUID.randomUUID().toString();
        String sessionId = UUID.randomUUID().toString();
        var snapshot = new AiChatRuns.Snapshot(runId, sessionId, "COMPLETED", 1, 0,
                "persisted wiring proof", false, List.of(), "PERSISTENT", null);
        try {
            store.save(new ChatRunRecord(snapshot, true));
            // Read through the injected registry, which must use the real persistent store.
            assertThat(runs.snapshot(runId)).isEqualTo(snapshot);
            assertThat(runs.latest(sessionId)).isEqualTo(snapshot);
        } finally {
            jdbc.update("DELETE FROM ai_chat_run_snapshot WHERE run_id=?", runId);
        }
    }

    @Test
    void realUsageRecorderAndReportShareTheFlywaySchema() {
        assertThat(recorder).isInstanceOf(JdbcActualUsageRecorder.class);
        String invocationId = UUID.randomUUID().toString();
        String sessionId = UUID.randomUUID().toString();
        Instant startedAt = Instant.parse("2026-11-16T12:00:00Z");
        try {
            recorder.record(new ActualUsageRecorder.Observation(invocationId, sessionId, null,
                    "openai", "wiring-model", startedAt, ActualUsageRecorder.Outcome.REPORTED, 7L, 3L));
            var report = usage.read(new ActualUsageQuery(startedAt.minusSeconds(1), startedAt.plusSeconds(1),
                    ActualUsageQuery.GroupBy.SESSION, null, null, sessionId, 0, 20));
            assertThat(report.totals().recordedCalls()).isEqualTo(1);
            assertThat(report.totals().inputTokens()).isEqualTo(7L);
            assertThat(report.totals().outputTokens()).isEqualTo(3L);
            assertThat(report.totals().complete()).isTrue();
            assertThat(report.items()).singleElement().satisfies(bucket ->
                    assertThat(bucket.key()).isEqualTo(sessionId));
        } finally {
            jdbc.update("DELETE FROM ai_chat_actual_usage WHERE invocation_id=?", invocationId);
        }
    }
}

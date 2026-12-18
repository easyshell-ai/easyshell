package com.easyshell.server.ai.security;

import com.easyshell.server.ai.repository.AiChatMessageRepository;
import com.easyshell.server.ai.repository.AiChatSessionRepository;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.hostsecurity.repository.HostSecurityScanRepository;
import com.easyshell.server.support.MigratedH2TestSupport;
import jakarta.persistence.EntityManagerFactory;
import org.hibernate.SessionFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.Mockito.*;

@DataJpaTest(showSql = false, properties = "spring.jpa.properties.hibernate.generate_statistics=true")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@ActiveProfiles("test")
class AiSessionTreeProtectionTest extends MigratedH2TestSupport {
    private static final String INVESTIGATION = "INVESTIGATION_SESSION_PROTECTED";
    private static final String GENERATION = "FINDING_GENERATION_PROTECTED";

    @Autowired JdbcTemplate db;
    @Autowired AiChatSessionRepository sessions;
    @Autowired AiChatMessageRepository messages;
    @Autowired HostSecurityScanRepository scans;
    @Autowired EntityManagerFactory factory;
    @Autowired PlatformTransactionManager transactions;
    private AiSessionAccess access;

    @BeforeEach void setUp() {
        access = new AiSessionAccess(sessions, null, null, scans);
    }

    @Test void settledScanProtectsArchivedGrandchildAcrossOwnerBoundaries() {
        tree();
        scan("leaf", null, "COMPLETED");
        assertProtected(INVESTIGATION);
    }

    @Test void activeBindingAloneProtectsDescendantEvenWhenHistoricalPointerDisagrees() {
        tree();
        scan("outside", "leaf", "RUNNING");
        assertProtected(INVESTIGATION);
    }

    @Test void onlyTheReservedInvestigationTranscriptIsProtectedBeforeScanAdmission() {
        tree();
        reserve("leaf", "outside");
        access.requireDeletableTree("root");
        reserve("outside", "leaf");
        assertProtected(INVESTIGATION);
        assertThat(db.queryForObject("SELECT COUNT(*) FROM host_security_scan", Integer.class)).isZero();
    }

    @Test void investigationTakesPrecedenceOverScriptGenerationAndPendingChildWork() {
        tree();
        unfinished("leaf");
        assertPending();
        generation("leaf");
        assertProtected(GENERATION);
        assertThat(scans.protectedSession("leaf")).isEqualTo(HostSecurityScanRepository.GENERATION_SESSION);
        reserve("outside", "leaf");
        assertThat(scans.protectedSession("leaf")).isEqualTo(HostSecurityScanRepository.INVESTIGATION_SESSION);
        assertProtected(INVESTIGATION);
    }

    @Test void rootIsIncludedInProtectionButOnlyChildrenAreCheckedForUnsettledWork() {
        tree();
        unfinished("root");
        access.requireDeletableTree("root");
        db.update("""
                INSERT INTO ai_chat_subagent_notification(notification_id,parent_session_id,child_session_id,
                        child_run_id,user_id,agent_name,description,terminal_status,result_body,state)
                VALUES('notice','middle','leaf','leaf-run',9,'worker','fixture','COMPLETED','done','PENDING')
                """);
        assertPending();
        db.update("UPDATE ai_chat_subagent_notification SET state='DISCARDED' WHERE notification_id='notice'");
        access.requireDeletableTree("root");
        scan("root", null, "FAILED");
        assertProtected(INVESTIGATION);
    }

    @Test void suspendedArchivedDescendantBlocksDeletionUntilTheHandoffSettles() {
        tree();
        db.update("""
                INSERT INTO ai_chat_continuation(id,session_id,user_id,suspended_run_id,loop_kind,wait_kind,wait_ref,
                        pending_tool_call_id,pending_tool_name,state,context_fingerprint,expires_at)
                VALUES('wait','leaf',9,'run','SUBAGENT','QUESTION','question','call','tool','READY','fp',NOW())
                """);
        assertPending();
        db.update("UPDATE ai_chat_continuation SET state='CANCELLED' WHERE id='wait'");
        access.requireDeletableTree("root");
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 1, 499, 500, 501, 1001})
    void wideTreeBoundsBothChecksAndCoversEveryLockedSessionExactlyOnce(int width) {
        var children = wideTree(width);
        var protections = new ArrayList<List<String>>();
        var unsettled = new ArrayList<List<String>>();
        var observedScans = mock(HostSecurityScanRepository.class, delegatesTo(scans));
        var observedSessions = mock(AiChatSessionRepository.class, delegatesTo(sessions));
        doAnswer(call -> {
            Collection<String> ids = call.getArgument(0);
            protections.add(List.copyOf(ids));
            return scans.protectedSessions(ids);
        }).when(observedScans).protectedSessions(anyCollection());
        doAnswer(call -> {
            Collection<String> ids = call.getArgument(0);
            unsettled.add(List.copyOf(ids));
            return sessions.findUnsettledChild(ids);
        }).when(observedSessions).findUnsettledChild(anyCollection());
        var observed = new AiSessionAccess(observedSessions, null, null, observedScans);
        var stats = factory.unwrap(SessionFactory.class).getStatistics();
        stats.clear();
        observed.requireDeletableTree("root");
        var all = new ArrayList<>(children);
        all.add("root");
        assertBatches(protections, all);
        assertBatches(unsettled, children);
        // The root was already locked. Even a wide leaf level uses bounded parent lists.
        int traversal = 1 + (width + 499) / 500;
        assertThat(stats.getPrepareStatementCount()).isEqualTo(traversal + protections.size() + unsettled.size());

        if (width > 500) {
            unfinished(unsettled.get(unsettled.size() - 1).get(0));
            assertPending();
            // Exercise precedence across distinct protection batches.
            generation(protections.get(0).get(0));
            assertProtected(GENERATION);
            reserve("outside", protections.get(protections.size() - 1).get(0));
            assertProtected(INVESTIGATION);
        }
    }

    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void reservationCommittedWhileDeletionWaitsForChildLockPreventsCleanup() throws Exception {
        var tx = new TransactionTemplate(transactions);
        tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        var writer = new AiLegacySessionWriter(sessions, messages);
        var pool = Executors.newSingleThreadExecutor();
        try {
            db.update("""
                    INSERT INTO ai_chat_session(id,user_id,title,message_count,parent_session_id)
                    VALUES('race-root',7,'root',0,NULL),('race-child',9,'child',0,'race-root')
                    """);
            var deleting = tx.execute(status -> {
                sessions.findByIdForUpdate("race-child").orElseThrow();
                var deletion = pool.submit(() -> tx.executeWithoutResult(worker -> {
                    db.execute("SET LOCK_TIMEOUT 15000");
                    writer.deleteSession("race-root", () -> access.requireDeletableTree("race-root"));
                }));
                await().pollInSameThread().atMost(10, TimeUnit.SECONDS).until(() -> db.queryForObject(
                        "SELECT COUNT(*) FROM INFORMATION_SCHEMA.SESSIONS WHERE BLOCKER_ID = SESSION_ID()",
                        Integer.class) == 1);
                reserve("outside", "race-child");
                return deletion;
            });
            assertThatThrownBy(() -> deleting.get(15, TimeUnit.SECONDS))
                    .hasCauseInstanceOf(ChatAdmissionRejection.class).hasRootCauseMessage(INVESTIGATION);
            assertThat(sessions.findAllById(List.of("race-root", "race-child"))).hasSize(2);
        } finally {
            pool.shutdownNow();
            pool.awaitTermination(15, TimeUnit.SECONDS);
            db.update("DELETE FROM ai_chat_scan_action WHERE investigation_session_id='race-child'");
            db.update("DELETE FROM ai_chat_session WHERE id IN ('race-root','race-child')");
        }
    }

    private static void assertBatches(List<List<String>> batches, List<String> expected) {
        assertThat(batches).hasSize((expected.size() + 499) / 500)
                .allSatisfy(batch -> assertThat(batch).hasSizeBetween(1, 500));
        assertThat(batches.stream().flatMap(List::stream).toList()).containsExactlyInAnyOrderElementsOf(expected);
    }

    private void assertProtected(String reason) {
        assertThatThrownBy(() -> access.requireDeletableTree("root"))
                .isInstanceOfSatisfying(ChatAdmissionRejection.class, failure -> {
                    assertThat(failure.getCode()).isEqualTo(409);
                    assertThat(failure.getMessage()).isEqualTo(reason);
                });
    }

    private void assertPending() {
        assertThatThrownBy(() -> access.requireDeletableTree("root"))
                .isInstanceOfSatisfying(BusinessException.class, failure -> {
                    assertThat(failure.getCode()).isEqualTo(409);
                    assertThat(failure.getErrorCode()).isEqualTo("CHAT_CHILD_PENDING");
                });
    }

    private void tree() {
        db.update("""
                INSERT INTO ai_chat_session(id,user_id,title,message_count,parent_session_id,archived_at) VALUES
                    ('root',7,'root',0,NULL,NULL),('middle',8,'middle',0,'root',NOW()),
                    ('leaf',9,'leaf',0,'middle',NOW()),('outside',9,'outside',0,NULL,NULL)
                """);
        sessions.findByIdForUpdate("root").orElseThrow();
    }

    private List<String> wideTree(int width) {
        db.update("INSERT INTO ai_chat_session(id,user_id,title,message_count) VALUES('root',7,'root',0)");
        if (width > 0) db.update("""
                INSERT INTO ai_chat_session(id,user_id,title,message_count,parent_session_id)
                SELECT CONCAT('child-',x),9,'child',0,'root' FROM SYSTEM_RANGE(1,?)
                """, width);
        sessions.findByIdForUpdate("root").orElseThrow();
        return IntStream.rangeClosed(1, width).mapToObj(i -> "child-" + i).toList();
    }

    private void scan(String session, String active, String status) {
        db.update("""
                INSERT INTO host_security_scan(scan_type,actor_user_id,ai_session_id,active_session_id,
                        submission_key_digest,request_digest,status,request_snapshot_json)
                VALUES('MANUAL',9,?,?,'submission','request',?,'{}')
                """, session, active, status);
    }

    private void reserve(String source, String target) {
        db.update("""
                INSERT INTO ai_chat_scan_action(action_id,actor_id,submission_digest,step_key,session_id,turn_id,
                        message_id,input_digest,targets_json,investigation_session_id)
                VALUES(?,9,?,'step',?,'turn',1,'digest','[]',?)
                """, "action-" + target, target, source, target);
    }

    private void generation(String session) {
        db.update("""
                INSERT INTO host_security_finding(id,fingerprint,agent_id,generation,severity,type,confidence,
                        title,first_seen_at,last_seen_at,created_by)
                VALUES(1,'fingerprint','host',1,'HIGH','EXPOSURE','LIKELY','fixture',NOW(),NOW(),9)
                """);
        db.update("""
                INSERT INTO host_security_script_generation(session_id,actor_id,finding_id,agent_id,generation,kind,first_run_id)
                VALUES(?,9,1,'host',1,'VERIFY','generation-run')
                """, session);
    }

    private void unfinished(String session) {
        db.update("""
                INSERT INTO ai_chat_run_snapshot(run_id,session_id,status,oldest_sequence,latest_sequence,
                        content,content_truncated,events_json,finished)
                VALUES('running',?,'RUNNING',1,0,'',FALSE,'[]',FALSE)
                """, session);
    }
}

package com.easyshell.server.hostsecurity.repository;

import com.easyshell.server.hostsecurity.entity.HostSecurityScan;
import com.easyshell.server.hostsecurity.model.HostSecurityScanStatus;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

@Repository
public interface HostSecurityScanRepository extends JpaRepository<HostSecurityScan, Long> {

    Optional<HostSecurityScan> findByActorUserIdAndSubmissionKeyDigest(Long actorUserId, String submissionKeyDigest);

    /** Serializes report version allocation for one scan; the unique key stays the final guard. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select s from HostSecurityScan s where s.id = :id")
    Optional<HostSecurityScan> lockById(@Param("id") Long id);

    /** A late outcome for an older version must not replace a supplement's state. */
    @Modifying
    @Query("update HostSecurityScan s set s.reportState = :state where s.id = :id "
            + "and not exists (select r.id from HostSecurityReport r "
            + "where r.scanId = :id and r.reportVersion > :version)")
    int updateLatestReportState(@Param("id") Long id, @Param("version") int version,
                                @Param("state") String state);

    Optional<HostSecurityScan> findByActiveSessionId(String activeSessionId);

    /** Two matches already disprove exclusive ownership, regardless of creation order. */
    @Query(value = """
            SELECT * FROM host_security_scan WHERE ai_session_id=:session OR active_session_id=:session LIMIT 2
            """, nativeQuery = true)
    List<HostSecurityScan> sessionBindings(@Param("session") String session);

    /** A resumer's persistence context can still contain the entity from before successor admission. */
    record RunBinding(Long id, Long actorUserId, String aiSessionId, String activeSessionId,
                      String aiTurnId, String aiRunId, HostSecurityScanStatus status) {}

    Optional<RunBinding> findBindingByActiveSessionId(String activeSessionId);

    List<HostSecurityScan> findAllByAiRunId(String aiRunId);

    /** Prefer a scan on conflicting records so that its stricter decision locks still apply. */
    int INVESTIGATION_SESSION = 1;
    int GENERATION_SESSION = 2;

    @Query(value = """
            SELECT CASE WHEN EXISTS (SELECT 1 FROM host_security_scan
                                     WHERE ai_session_id IN (:ids) OR active_session_id IN (:ids))
                          OR EXISTS (SELECT 1 FROM ai_chat_scan_action WHERE investigation_session_id IN (:ids))
                        THEN 1
                        WHEN EXISTS (SELECT 1 FROM host_security_script_generation WHERE session_id IN (:ids))
                        THEN 2 ELSE 0 END
            """, nativeQuery = true)
    int protectedSessions(@Param("ids") Collection<String> ids);

    default int protectedSession(String session) {
        return protectedSessions(List.of(session));
    }

    default int investigationSession(String session) {
        return protectedSession(session) == INVESTIGATION_SESSION ? 1 : 0;
    }

    /** Serialize with queue and transcript writers before inspecting any of their committed work. */
    @Query(value = "SELECT id FROM ai_chat_session WHERE id=:session AND user_id=:actor FOR UPDATE", nativeQuery = true)
    Optional<String> lockOwnedSession(@Param("session") String session, @Param("actor") Long actor);

    /** The identity ledger is locked first. Exclude a pending deletion or a collating ID alias. */
    @Query(value = """
            SELECT a.id FROM agent a JOIN host_identity i ON i.agent_id=a.id
            WHERE a.id IN (:ids) AND (a.lifecycle_state IS NULL OR a.lifecycle_state<>'DELETING')
              AND CAST(a.id AS BINARY(256))=CAST(i.agent_id AS BINARY(256))
            ORDER BY a.id FOR UPDATE
            """, nativeQuery = true)
    List<String> lockLiveTargets(@Param("ids") Collection<String> ids);

    /** The message counter can lag a user write, and a branch can have history without local messages. */
    @Query(value = """
            SELECT COUNT(*) FROM ai_chat_session s
            WHERE s.id=:session AND s.message_count=0 AND s.archived_at IS NULL AND s.parent_session_id IS NULL
              AND s.resource_agent_id IS NULL AND s.workspace_cluster_id IS NULL AND s.review_incident_ref IS NULL
              AND NOT EXISTS (SELECT 1 FROM ai_chat_session WHERE parent_session_id=s.id)
              AND NOT EXISTS (SELECT 1 FROM ai_chat_message WHERE session_id=s.id)
              AND NOT EXISTS (SELECT 1 FROM ai_chat_context_state WHERE session_id=s.id)
              AND NOT EXISTS (SELECT 1 FROM ai_chat_context_revision WHERE session_id=s.id)
              AND NOT EXISTS (SELECT 1 FROM ai_chat_submission WHERE session_id=s.id)
              AND NOT EXISTS (SELECT 1 FROM ai_chat_run_snapshot WHERE session_id=s.id)
              AND NOT EXISTS (SELECT 1 FROM ai_chat_run_attempt WHERE session_id=s.id)
              AND NOT EXISTS (SELECT 1 FROM ai_chat_actual_usage WHERE session_id=s.id)
              AND NOT EXISTS (SELECT 1 FROM ai_chat_turn WHERE session_id=s.id)
              AND NOT EXISTS (SELECT 1 FROM ai_chat_continuation WHERE session_id=s.id)
              AND NOT EXISTS (SELECT 1 FROM ai_chat_question WHERE session_id=s.id)
              AND NOT EXISTS (SELECT 1 FROM ai_chat_queued_message WHERE session_id=s.id)
              AND NOT EXISTS (SELECT 1 FROM ai_chat_attachment WHERE session_id=s.id)
              AND NOT EXISTS (SELECT 1 FROM ai_chat_source_context WHERE session_id=s.id)
              AND NOT EXISTS (SELECT 1 FROM ai_session_knowledge_pin WHERE session_id=s.id)
              AND NOT EXISTS (SELECT 1 FROM ai_session_goal WHERE session_id=s.id)
              AND NOT EXISTS (SELECT 1 FROM ai_chat_session_todo WHERE session_id=s.id)
              AND NOT EXISTS (SELECT 1 FROM ai_chat_scan_action WHERE session_id=s.id)
              AND NOT EXISTS (SELECT 1 FROM ai_ops_start WHERE session_id=s.id)
              AND NOT EXISTS (SELECT 1 FROM ai_ops_incident WHERE session_id=s.id)
            """, nativeQuery = true)
    int emptyInvestigationTranscript(@Param("session") String session);

    boolean existsByScheduledTaskIdAndStatusIn(Long scheduledTaskId,
                                               Collection<HostSecurityScanStatus> statuses);

    Optional<HostSecurityScan> findFirstByScheduledTaskIdAndStatusInOrderByIdDesc(
            Long scheduledTaskId, Collection<HostSecurityScanStatus> statuses);

    Optional<HostSecurityScan> findTopByScheduledTaskIdOrderByIdDesc(Long scheduledTaskId);

    List<HostSecurityScan> findTop50ByStatusOrderByUpdatedAtAsc(HostSecurityScanStatus status);

    @Query("select s from HostSecurityScan s where (:status is null or s.status = :status)")
    Page<HostSecurityScan> search(@Param("status") HostSecurityScanStatus status, Pageable pageable);

    Page<HostSecurityScan> findByStatusIn(Collection<HostSecurityScanStatus> statuses, Pageable pageable);

    long countByStatusIn(Collection<HostSecurityScanStatus> statuses);
}

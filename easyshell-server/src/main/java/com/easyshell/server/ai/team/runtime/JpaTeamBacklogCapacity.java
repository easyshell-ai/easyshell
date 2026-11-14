package com.easyshell.server.ai.team.runtime;

import com.easyshell.server.ai.model.entity.AiChatSession;
import com.easyshell.server.ai.team.entity.AiTeamIdentity;
import com.easyshell.server.ai.team.entity.TeamTypes.ExecutionState;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import org.hibernate.Session;
import org.hibernate.LockMode;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Connection;
import java.util.Objects;

import static com.easyshell.server.ai.team.entity.TeamTypes.*;
import static com.easyshell.server.ai.team.runtime.TeamRuntimePolicy.require;

/**
 * Explicitly wired only: no Spring registration and disabled by default.
 * All admissions must use this gate, then insert their Work in the SAME transaction.
 * Lock order: caller's session/topic/reception, then the fixed coordinator identity.
 * Caller must acquire the session write lock before topic/reception locks. The gate
 * confirms a current database write lock, not the historical order of acquisition;
 * an already flushed session UPDATE also holds that lock and has internal WRITE mode.
 * Never lock other sessions or Work rows while holding this mutex. Workers currently
 * lock session/topic/work and only read identities; identity writers must preserve this order.
 * READ_COMMITTED is required because a repeatable-read snapshot may predate the mutex.
 * Counts can conservatively include a concurrent completion; they never admit over the limit.
 */
public final class JpaTeamBacklogCapacity implements RuntimeTeamMessageAcceptedHook.BacklogAdmission {
    public record Options(boolean enabled, int perSession, int perUser, int global) {
        public Options {
            if (perSession < 1 || perSession > 1_000 || perUser < 1 || perUser > 10_000
                    || global < 1 || global > 100_000) throw new IllegalArgumentException("INVALID_BACKLOG_LIMITS");
        }
        public static Options disabled() { return new Options(false, 16, 64, 512); }
    }

    private final EntityManager em;
    private final Options options;
    private final TransactionTemplate joining;

    public JpaTeamBacklogCapacity(EntityManager em, PlatformTransactionManager manager, Options options) {
        this.em = Objects.requireNonNull(em);
        this.options = Objects.requireNonNull(options);
        joining = new TransactionTemplate(Objects.requireNonNull(manager));
        joining.setPropagationBehavior(TransactionDefinition.PROPAGATION_MANDATORY);
    }

    @Override public void requireCapacity(String sessionId, long actualUserId) {
        joining.executeWithoutResult(status -> {
            require(TransactionSynchronizationManager.isActualTransactionActive()
                    && !TransactionSynchronizationManager.isCurrentTransactionReadOnly()
                    && em.isJoinedToTransaction(), "BACKLOG_WRITE_TRANSACTION_REQUIRED");
            require(options.enabled(), "TEAM_EXECUTION_DISABLED");
            require(sessionId != null && !sessionId.isBlank() && actualUserId > 0, "INVALID_BACKLOG_SUBJECT");
            int isolation = em.unwrap(Session.class).doReturningWork(Connection::getTransactionIsolation);
            require(isolation == Connection.TRANSACTION_READ_COMMITTED, "BACKLOG_READ_COMMITTED_REQUIRED");
            var session = em.find(AiChatSession.class, sessionId);
            require(session != null && holdsSessionWriteLock(session),
                    "BACKLOG_SESSION_LOCK_REQUIRED");
            // Flush only caller-owned mutations before taking the shared global admission lock.
            em.flush();
            var mutex = em.find(AiTeamIdentity.class, ProfessionalRegistration.IDENTITY_ID, LockModeType.PESSIMISTIC_WRITE);
            require(mutex != null, "BACKLOG_COORDINATOR_UNAVAILABLE");
            em.refresh(mutex, LockModeType.PESSIMISTIC_WRITE);
            require(mutex.getKind() == IdentityKind.PROFESSIONAL && mutex.getState() == IdentityState.ACTIVE
                    && mutex.getResourceAgentId() == null
                    && ProfessionalRegistration.REGISTRATION_KEY.equals(mutex.getRegistrationKey())
                    && ProfessionalRegistration.TEMPLATE_REF.equals(mutex.getTemplateRef()), "BACKLOG_COORDINATOR_UNAVAILABLE");
            require(count(" and w.sessionId = :subject", sessionId) < options.perSession(), "BACKLOG_SESSION_FULL");
            require(count(" and w.initiatorUserId = :subject", actualUserId) < options.perUser(), "BACKLOG_USER_FULL");
            require(count("", null) < options.global(), "BACKLOG_GLOBAL_FULL");
        });
    }

    private boolean holdsSessionWriteLock(AiChatSession session) {
        // Hibernate postUpdate replaces PESSIMISTIC_WRITE with internal WRITE after
        // the transcript flush. The database UPDATE/previous SELECT FOR UPDATE lock
        // remains held until this transaction ends. JPA maps internal WRITE to
        // PESSIMISTIC_FORCE_INCREMENT, so exact JPA enum equality falsely rejects it.
        // WRITE also covers an UPDATE without a previous explicit lock: it proves
        // a current row write lock, not compliance with the caller's session-first order.
        // Do not acquire a missing session lock here: topic/reception may already be locked.
        var mode = em.unwrap(Session.class).getCurrentLockMode(session);
        return mode == LockMode.PESSIMISTIC_WRITE || mode == LockMode.PESSIMISTIC_FORCE_INCREMENT
                || mode == LockMode.WRITE;
    }

    private long count(String predicate, Object subject) {
        var query = em.createQuery("select count(w) from AiTeamWorkItem w where w.state <> :terminal" + predicate, Long.class)
                .setParameter("terminal", ExecutionState.FINISHED);
        if (subject != null) query.setParameter("subject", subject);
        return query.getSingleResult();
    }
}

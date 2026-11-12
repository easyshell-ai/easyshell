package com.easyshell.server.repository;

import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.List;

@Repository
@RequiredArgsConstructor
public class SetupStateRepository {
    private final JdbcTemplate jdbc;

    public boolean isInitialized() {
        return read(false);
    }

    /** Acquire before any user-row lock when changing the enabled-account set. */
    public boolean lock() {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Setup state lock requires a transaction");
        }
        return read(true);
    }

    private boolean read(boolean lock) {
        List<Integer> states = jdbc.query("SELECT initialized FROM lite_setup_state WHERE id = 1"
                + (lock ? " FOR UPDATE" : ""), (rs, row) -> rs.getObject(1, Integer.class));
        if (states.size() != 1 || states.get(0) == null || (states.get(0) != 0 && states.get(0) != 1)) {
            throw new IllegalStateException("Invalid setup state; operator recovery required");
        }
        return states.get(0) == 1;
    }

    public void complete() {
        if (!lock() && jdbc.update("UPDATE lite_setup_state SET initialized = 1 WHERE id = 1 AND initialized = 0") == 1) {
            return;
        }
        throw new IllegalStateException("Setup already completed");
    }

    /** Current locking read, not a potentially stale REPEATABLE READ count. */
    public List<Long> lockEnabledUserIds() {
        lock();
        return jdbc.query("SELECT id FROM sys_user WHERE status = 1 ORDER BY id FOR UPDATE",
                (rs, row) -> rs.getLong(1));
    }

    public boolean hasAnyUser() {
        return !jdbc.query("SELECT id FROM sys_user ORDER BY id FOR UPDATE",
                (rs, row) -> rs.getLong(1)).isEmpty();
    }

    /** Upgrade backfill never resets an existing generation. */
    public void initializeMissingGenerations() {
        lock();
        jdbc.update("INSERT INTO user_refresh_generation (user_id, generation) "
                + "SELECT u.id, 0 FROM sys_user u WHERE NOT EXISTS "
                + "(SELECT 1 FROM user_refresh_generation g WHERE g.user_id = u.id)");
    }
}

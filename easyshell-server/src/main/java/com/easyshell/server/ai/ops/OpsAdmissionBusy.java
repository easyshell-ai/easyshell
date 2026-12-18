package com.easyshell.server.ai.ops;

import org.springframework.dao.DataAccessException;

import java.sql.SQLException;
import java.util.function.Supplier;

/** Contention on a NOWAIT authorization read is not evidence that the authorization was withdrawn. */
public final class OpsAdmissionBusy extends RuntimeException {
    private OpsAdmissionBusy(Throwable cause) {
        super(cause);
    }

    static <T> T nowait(Supplier<T> read) {
        try {
            return read.get();
        } catch (DataAccessException failure) {
            if (failure.getCause() instanceof SQLException sql
                    && (sql.getErrorCode() == 3572 || sql.getErrorCode() == 50200)) {
                throw new OpsAdmissionBusy(failure);
            }
            throw failure;
        }
    }
}

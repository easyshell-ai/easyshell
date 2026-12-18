package com.easyshell.server.ai.ops;

/** The original chat admission could not be locked before a job send claim was recorded. */
public final class OpsAdmissionBusy extends RuntimeException {
    OpsAdmissionBusy(Throwable cause) {
        super(cause);
    }
}

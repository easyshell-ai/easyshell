package com.easyshell.server.service.provision;


/** Test seam only. Production transport requires a separately reviewed trust/install contract. */
public interface HostProvisionTransport {
    Result execute(AttemptContext context) throws Exception;
    record Result(String status, String code) {}
}

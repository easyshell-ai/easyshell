package com.easyshell.server.service.provision;

/** Narrow channel seam for bounded SSH protocol tests; no application execution framework. */
interface ProvisionSshConnection extends AutoCloseable {
    record Reply(int exit,String output){}
    void connect(int timeoutMillis) throws Exception;
    String hostKeySha256() throws Exception;
    Reply command(String command,int timeoutMillis,AttemptContext context) throws Exception;
    void upload(byte[] bytes,String destination,int timeoutMillis,AttemptContext context) throws Exception;
    @Override void close();
}

package com.easyshell.server.service.provision;

/** Public diagnostics are fixed codes, never remote output or exception messages. */
public final class ProvisionFailure extends IllegalStateException {
    private final String code;
    public ProvisionFailure(String code){super(code);this.code=code;}
    public String code(){return code;}
    public static String classify(Exception failure){
        if(failure instanceof ProvisionFailure known)return known.code();
        if(failure instanceof com.jcraft.jsch.JSchException)return "SSH_PROTOCOL_OR_AUTH_FAILED";
        if(failure instanceof java.net.SocketTimeoutException)return "SSH_TIMEOUT";
        return "PROVISION_STEP_FAILED";
    }
}

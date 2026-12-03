package com.easyshell.server.service.provision;

import java.time.Instant;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/** Immutable frozen input; no generated toString containing SSH/bootstrap secrets. */
public final class AttemptContext {
    public final String id, claim, operation, address, username, authType, encryptedSecret;
    public final String targetRevision;
    public final int port;
    public final long credentialId, actor;
    public final Instant deadline;
    public final HostProvisionSettings.Snapshot settings;
    public final BoundBootstrap bootstrap;
    public final LegacyBootstrap legacy;

    /** Bound material is held only in memory during an attempt; never logged or persisted. */
    public record BoundBootstrap(String sessionId, String agentId, long generation,
                                 String enrollmentToken, String serverUrl, boolean allowInsecureHttp) {
        @Override public String toString() {
            return "BoundBootstrap[sessionId=" + sessionId + ", agentId=" + agentId
                    + ", generation=" + generation + ", allowInsecureHttp=" + allowInsecureHttp + "]";
        }
    }
    /** One-time legacy registration token; held only in memory during the attempt. */
    public record LegacyBootstrap(String sessionId, String agentId, String registrationToken, String serverUrl) {
        @Override public String toString() {
            return "LegacyBootstrap[sessionId=" + sessionId + ", agentId=" + agentId + "]";
        }
    }
    private final java.util.function.Consumer<String> gate;
    private final java.util.function.Consumer<ManagedChange> managedGate;
    public record ManagedChange(String installId,long expectedRevision,String expectedLifecycle,String nextLifecycle,
                                String binarySha,java.util.Map<String,Object> prepared,String configSha) {
        public ManagedChange(String installId,long expectedRevision,String expectedLifecycle,String nextLifecycle,
                             String binarySha,java.util.Map<String,Object> prepared) {
            this(installId, expectedRevision, expectedLifecycle, nextLifecycle, binarySha, prepared, null);
        }
    }
    private final AtomicBoolean cancelled = new AtomicBoolean();
    private final AtomicBoolean mutated = new AtomicBoolean();
    private final AtomicReference<Runnable> closer = new AtomicReference<>();
    private String lastStage;

    public AttemptContext(String id, String claim, String operation, long credentialId, long actor,
                          String address, int port, String username, String authType, String encryptedSecret,
                          String targetRevision, Instant deadline, HostProvisionSettings.Snapshot settings,
                          java.util.function.Consumer<String> gate) {
        this(id,claim,operation,credentialId,actor,address,port,username,authType,encryptedSecret,targetRevision,deadline,settings,gate,
                change->{throw new IllegalStateException("MANAGED_COORDINATOR_REQUIRED");});
    }
    public AttemptContext(String id,String claim,String operation,long credentialId,long actor,String address,int port,String username,
                          String authType,String encryptedSecret,String targetRevision,Instant deadline,HostProvisionSettings.Snapshot settings,
                          java.util.function.Consumer<String> gate,java.util.function.Consumer<ManagedChange> managedGate){
        this(id,claim,operation,credentialId,actor,address,port,username,authType,encryptedSecret,targetRevision,deadline,settings,
                gate,managedGate,null,null);
    }
    public AttemptContext(String id,String claim,String operation,long credentialId,long actor,String address,int port,String username,
                          String authType,String encryptedSecret,String targetRevision,Instant deadline,HostProvisionSettings.Snapshot settings,
                          java.util.function.Consumer<String> gate,java.util.function.Consumer<ManagedChange> managedGate,
                          BoundBootstrap bootstrap){
        this(id,claim,operation,credentialId,actor,address,port,username,authType,encryptedSecret,targetRevision,deadline,settings,
                gate,managedGate,bootstrap,null);
    }
    public AttemptContext(String id,String claim,String operation,long credentialId,long actor,String address,int port,String username,
                          String authType,String encryptedSecret,String targetRevision,Instant deadline,HostProvisionSettings.Snapshot settings,
                          java.util.function.Consumer<String> gate,java.util.function.Consumer<ManagedChange> managedGate,
                          BoundBootstrap bootstrap,LegacyBootstrap legacy){
        this.id=id; this.claim=claim; this.operation=operation; this.credentialId=credentialId; this.actor=actor;
        this.address=address; this.port=port; this.username=username; this.authType=authType;
        this.encryptedSecret=encryptedSecret; this.targetRevision=targetRevision; this.deadline=deadline;
        this.settings=settings; this.gate=gate;
        this.managedGate=managedGate;
        this.bootstrap=bootstrap;
        this.legacy=legacy;
    }
    public synchronized void step(String stage) {
        if (cancelled.get() || Thread.currentThread().isInterrupted() || !Instant.now().isBefore(deadline))
            throw new IllegalStateException("ATTEMPT_CANCELLED_OR_EXPIRED");
        gate.accept(stage);
        lastStage=stage;
    }
    public void beforeMutation() { checkpoint(); mutated.set(true); }
    public boolean mutated() { return mutated.get(); }
    static String reconnectProof(String claim) { return digest("reinstall:" + claim); }
    static String digest(String value) {
        try {
            return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(java.nio.charset.StandardCharsets.US_ASCII)));
        } catch (java.security.NoSuchAlgorithmException missing) {
            throw new IllegalStateException("SHA-256 unavailable", missing);
        }
    }
    public void managed(ManagedChange change){checkpoint();managedGate.accept(change);}
    public synchronized void checkpoint() { step(lastStage == null ? "PREFLIGHT" : lastStage); }
    public void registerCloser(Runnable action) { closer.set(action); if (cancelled.get()) action.run(); }
    public void cancel() { cancelled.set(true); var action=closer.get(); if (action!=null) action.run(); }
    public int budget(int maximum) {
        checkpoint();
        long remaining=java.time.Duration.between(Instant.now(), deadline).toMillis();
        return (int)Math.max(1, Math.min(maximum, remaining));
    }
}

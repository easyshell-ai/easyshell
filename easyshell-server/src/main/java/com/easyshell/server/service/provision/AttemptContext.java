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

    /** Bound material is held only in memory during an attempt; never logged or persisted. */
    public record BoundBootstrap(String sessionId, String agentId, long generation,
                                 String enrollmentToken, String serverUrl, boolean allowInsecureHttp) {
        @Override public String toString() {
            return "BoundBootstrap[sessionId=" + sessionId + ", agentId=" + agentId
                    + ", generation=" + generation + ", allowInsecureHttp=" + allowInsecureHttp + "]";
        }
    }
    private final java.util.function.Consumer<String> gate;
    private final java.util.function.Consumer<ManagedChange> managedGate;
    public record ManagedChange(String installId,long expectedRevision,String expectedLifecycle,String nextLifecycle,String binarySha,java.util.Map<String,Object> prepared){}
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
                gate,managedGate,null);
    }
    public AttemptContext(String id,String claim,String operation,long credentialId,long actor,String address,int port,String username,
                          String authType,String encryptedSecret,String targetRevision,Instant deadline,HostProvisionSettings.Snapshot settings,
                          java.util.function.Consumer<String> gate,java.util.function.Consumer<ManagedChange> managedGate,
                          BoundBootstrap bootstrap){
        this.id=id; this.claim=claim; this.operation=operation; this.credentialId=credentialId; this.actor=actor;
        this.address=address; this.port=port; this.username=username; this.authType=authType;
        this.encryptedSecret=encryptedSecret; this.targetRevision=targetRevision; this.deadline=deadline;
        this.settings=settings; this.gate=gate;
        this.managedGate=managedGate;
        this.bootstrap=bootstrap;
    }
    public synchronized void step(String stage) {
        if (cancelled.get() || Thread.currentThread().isInterrupted() || !Instant.now().isBefore(deadline))
            throw new IllegalStateException("ATTEMPT_CANCELLED_OR_EXPIRED");
        gate.accept(stage);
        lastStage=stage;
    }
    public void beforeMutation() { step("INSTALLING"); mutated.set(true); }
    public boolean mutated() { return mutated.get(); }
    public void managed(ManagedChange change){step("VERIFYING");managedGate.accept(change);}
    public void registerCloser(Runnable action) { closer.set(action); if (cancelled.get()) action.run(); }
    public void cancel() { cancelled.set(true); var action=closer.get(); if (action!=null) action.run(); }
    public int budget(int maximum) {
        step(lastStage==null?"PREFLIGHT":lastStage);
        long remaining=java.time.Duration.between(Instant.now(), deadline).toMillis();
        return (int)Math.max(1, Math.min(maximum, remaining));
    }
}
